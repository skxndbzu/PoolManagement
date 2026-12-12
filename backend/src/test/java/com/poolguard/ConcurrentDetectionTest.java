package com.poolguard;

import com.poolguard.adapter.*;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import com.poolguard.service.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:concurrent-checks;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "poolguard.detection.project-min-gap-ms=0"})
@ActiveProfiles("demo")
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class ConcurrentDetectionTest {
    @Autowired AccountService service;
    @Autowired DetectionService detection;
    @Autowired ManagedAccountRepository accounts;
    @Autowired DetectionRunRepository runs;
    @Autowired DetectionResultRepository results;
    @Autowired CheckPolicyRepository policies;
    @Autowired AppSettingRepository settings;
    @Autowired OperationLock lock;
    @MockitoSpyBean(name="demoCodexProxy") ProjectAdapter adapter;

    @BeforeEach void setup() {
        service.sync();
        for(var account:accounts.findAll()) {
            account.setMonitoring(account.getProjectCode().equals("codex-proxy-rs") && account.getExternalAccountId().equals("demo-good"));
            account.setDetectionModels("model-a\nmodel-b\nmodel-c\nmodel-d");
            accounts.save(account);
        }
    }

    @Test void singleAccountStartsFourModelsAndNeverExceedsFourQuestions() throws Exception {
        policies.save(CheckPolicy.builder().id(UUID.randomUUID()).title("第二题").expectedAnswer("408")
            .capabilityTag("parallel").sortOrder(2).active(true).version(1).createdAt(OffsetDateTime.now()).updatedAt(OffsetDateTime.now()).build());
        var entered=new CountDownLatch(4);var release=new CountDownLatch(1);
        var active=new AtomicInteger();var peak=new AtomicInteger();var calls=new AtomicInteger();
        var firstModels=ConcurrentHashMap.<String>newKeySet();
        doAnswer(call -> {
            int count=calls.incrementAndGet();int current=active.incrementAndGet();peak.accumulateAndGet(current,Math::max);
            if(count<=4) firstModels.add(call.getArgument(1));
            entered.countDown();
            try {if(!release.await(10,TimeUnit.SECONDS)) throw new AssertionError("not released");return new ProjectAdapter.Answer("408",1,"1");}
            finally {active.decrementAndGet();}
        }).when(adapter).ask(eq("demo-good"),anyString(),anyString());
        var run=detection.startOne(account("demo-good").getId());
        try {
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(calls.get()).isEqualTo(4);
            assertThat(firstModels).containsExactlyInAnyOrder("model-a","model-b","model-c","model-d");
            assertThat(results.findByRunIdOrderByCreatedAtAsc(run.id())).isEmpty();
        } finally {release.countDown();}
        var done=finish(run.id());
        assertThat(done.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(done.getCompletedChecks()).isEqualTo(8);
        assertThat(peak.get()).isEqualTo(4);
        assertThat(results.findByRunIdOrderByCreatedAtAsc(run.id())).hasSize(8);
    }

    @Test void scheduledAccountsAndTheirFourModelsRunTogether() throws Exception {
        var second=account("demo-recover");second.setMonitoring(true);accounts.save(second);
        var entered=new CountDownLatch(8);var release=new CountDownLatch(1);
        var seen=ConcurrentHashMap.<String>newKeySet();
        doAnswer(call -> {
            seen.add(call.getArgument(0)+"/"+call.getArgument(1));entered.countDown();
            if(!release.await(10,TimeUnit.SECONDS)) throw new AssertionError("not released");
            return new ProjectAdapter.Answer("408",1,"1");
        }).when(adapter).ask(anyString(),anyString(),anyString());
        settings.save(new AppSetting("next_run_at",OffsetDateTime.now().minusMinutes(1).toString(),OffsetDateTime.now()));
        var run=detection.startNow("SCHEDULED");
        try {
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();assertThat(seen).hasSize(8);
            assertThatThrownBy(() -> detection.startNow("MANUAL")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            verify(adapter,never()).isolate(anyString(),anyString(),any());
        } finally {release.countDown();}
        var done=finish(run.id());assertThat(done.getPassedAccounts()).isEqualTo(2);assertThat(done.getCompletedChecks()).isEqualTo(8);
    }

    @Test void stopCancelsAllFourInFlightAndDoesNotDispatchFifth() throws Exception {
        var target=account("demo-good");target.setDetectionModels("model-a\nmodel-b\nmodel-c\nmodel-d\nmodel-e");accounts.save(target);
        var entered=new CountDownLatch(4);var interrupted=new CountDownLatch(4);var calls=new AtomicInteger();
        doAnswer(call -> {
            calls.incrementAndGet();entered.countDown();
            try {new CountDownLatch(1).await(10,TimeUnit.SECONDS);}
            catch(InterruptedException e) {interrupted.countDown();throw new AdapterException("cancelled");}
            return new ProjectAdapter.Answer("wrong",1,"1");
        }).when(adapter).ask(anyString(),anyString(),anyString());
        var run=detection.startOne(target.getId(),null,true);
        try {assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();}
        finally {detection.stop(run.id());}
        assertThat(finish(run.id()).getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(interrupted.await(5,TimeUnit.SECONDS)).isTrue();assertThat(calls.get()).isEqualTo(4);
        assertThat(results.findByRunIdOrderByCreatedAtAsc(run.id())).isEmpty();
        assertThat(account("demo-good").getCheckCount()).isZero();
        verify(adapter,never()).isolate(anyString(),anyString(),any());
    }

    @Test void mixedResultsWaitForLastModelAndErrorPreventsIsolation() throws Exception {
        var last=new CountDownLatch(1);var release=new CountDownLatch(1);
        doAnswer(call -> {
            String model=call.getArgument(1);
            if(model.equals("model-d")) {last.countDown();if(!release.await(10,TimeUnit.SECONDS)) throw new AssertionError("not released");throw new AdapterException("HTTP 502");}
            return new ProjectAdapter.Answer(model.equals("model-a")?"wrong":"408",1,"1");
        }).when(adapter).ask(anyString(),anyString(),anyString());
        var run=detection.startOne(account("demo-good").getId(),null,true);
        try {
            assertThat(last.await(5,TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(5)).until(() -> results.findByRunIdOrderByCreatedAtAsc(run.id()).size()==3);
            assertThat(runs.findById(run.id()).orElseThrow().getStatus()).isEqualTo(RunStatus.RUNNING);
            verify(adapter,never()).isolate(anyString(),anyString(),any());
        } finally {release.countDown();}
        var done=finish(run.id());assertThat(done.getErrorAccounts()).isEqualTo(1);assertThat(done.getCompletedChecks()).isEqualTo(4);
        assertThat(account("demo-good").getRemoteEnabled()).isTrue();
        verify(adapter,never()).isolate(anyString(),anyString(),any());
    }

    private ManagedAccount account(String id) {return accounts.findByProjectCodeAndExternalAccountId("codex-proxy-rs",id).orElseThrow();}
    private DetectionRun finish(UUID id) {
        await().atMost(Duration.ofSeconds(10)).until(() -> runs.findById(id).orElseThrow().getStatus()!=RunStatus.RUNNING);
        await().atMost(Duration.ofSeconds(5)).ignoreException(org.springframework.web.server.ResponseStatusException.class)
            .until(() -> {try(var lease=lock.acquireBatch()) {return true;}});
        return runs.findById(id).orElseThrow();
    }
}
