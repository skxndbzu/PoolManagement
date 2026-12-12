package com.poolguard.service;

import com.poolguard.model.*;
import com.poolguard.repository.DetectionRunRepository;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.Consumer;

@Service
public class DetectionTasks {
    private final DetectionRunRepository runs;
    private final OperationLock lock;
    private final SettingsService settings;
    private final AuditService audit;
    private final java.util.concurrent.ConcurrentHashMap<String,Long> lastProjectStart=new java.util.concurrent.ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Value("${poolguard.detection.project-min-gap-ms:250}") private long projectGapMs;
    public static final int CHECKS_PER_ACCOUNT = 4;
    // Up to four accounts, each with four in-flight questions. Account collectors never run here.
    private final ExecutorService probes=Executors.newFixedThreadPool(16,r -> {var t=new Thread(r,"poolguard-probe");t.setDaemon(true);return t;});
    public DetectionTasks(DetectionRunRepository runs,OperationLock lock,SettingsService settings,AuditService audit) {
        this.runs=runs;this.lock=lock;this.settings=settings;this.audit=audit;
    }
    public static class Stopped extends RuntimeException {
        public Stopped(String message) { super(message); }
    }
    public void stop(UUID id) {
        if(!runs.existsById(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"检测任务不存在");
        if(runs.requestStop(id)>0) audit.record("STOP_DETECTION",id.toString(),"停止后续检测，保留已完成结果；已发出的远端请求可能仍在处理");
    }
    public void checkpoint(DetectionRun run,OperationLock.Lease lease) {
        lease.assertHeld();
        if(runs.isStopRequested(run.getId())) throw new Stopped("用户已停止检测，已完成结果保留");
        if(run.getStartedAt().plusMinutes(settings.maxRunMinutes()).isBefore(OffsetDateTime.now()))
            throw new Stopped("达到批次时长预算，已停止后续检测");
    }
    public <T> T call(DetectionRun run,OperationLock.Lease lease,Supplier<T> operation) {
        checkpoint(run,lease);
        var future=probes.submit(operation::get);
        try {
            while(true) {
                try { var answer=future.get(500,TimeUnit.MILLISECONDS); checkpoint(run,lease); return answer; }
                catch(TimeoutException timeout) { checkpoint(run,lease); }
            }
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt(); throw new Stopped("执行线程已中断");
        } catch(ExecutionException e) {
            if(e.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException(e.getCause());
        } finally { if(!future.isDone()) future.cancel(true); }
    }
    public void pace(String project) {
        long at;
        synchronized(lastProjectStart) {
            at=Math.max(System.nanoTime(),lastProjectStart.getOrDefault(project,0L)+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0,projectGapMs)));
            lastProjectStart.put(project,at);
        }
        long remaining=at-System.nanoTime();
        if(remaining>0) try {java.util.concurrent.TimeUnit.NANOSECONDS.sleep(remaining);}
        catch(InterruptedException e) {Thread.currentThread().interrupt();throw new Stopped("检测请求已停止");}
    }
    /** Bounded dispatch; the caller alone persists results and updates account state. */
    public <T> void forEachConcurrent(DetectionRun run,OperationLock.Lease lease,
            List<Supplier<T>> operations,Consumer<T> completed) {
        var completion=new ExecutorCompletionService<T>(probes);
        var pending=new HashSet<Future<T>>();
        int next=0;
        try {
            while(next<operations.size() || !pending.isEmpty()) {
                checkpoint(run,lease);
                while(next<operations.size() && pending.size()<CHECKS_PER_ACCOUNT) {
                    var operation=operations.get(next++);
                    pending.add(completion.submit(() -> {checkpoint(run,lease);return operation.get();}));
                }
                var future=completion.poll(500,TimeUnit.MILLISECONDS);
                if(future==null) continue;
                pending.remove(future);
                var answer=future.get();
                checkpoint(run,lease);
                completed.accept(answer);
            }
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();throw new Stopped("执行线程已中断");
        } catch(ExecutionException e) {
            if(e.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException(e.getCause());
        } finally {
            pending.forEach(future -> future.cancel(true));
        }
    }
    @Scheduled(fixedDelay=10000)
    @EventListener(ApplicationReadyEvent.class)
    public void recoverAbandoned() {
        if(runs.findByStatus(RunStatus.RUNNING).isEmpty()) return;
        try(var lease=lock.acquireBatch()) {
            lease.assertHeld();
            for(var run:runs.findByStatus(RunStatus.RUNNING)) {
                run.setStatus(run.isStopRequested()?RunStatus.CANCELLED:RunStatus.INTERRUPTED);
                run.setFinishedAt(OffsetDateTime.now(ZoneOffset.UTC));
                run.setErrorMessage("执行进程已退出；已完成结果保留，未执行项未计为通过"); runs.save(run);
            }
        } catch(ResponseStatusException busy) {
            if(busy.getStatusCode()!=HttpStatus.CONFLICT) throw busy;
        }
    }
    @PreDestroy void shutdown() { probes.shutdownNow(); }
}
