package com.poolguard.alert;

import com.poolguard.repository.ManagedAccountRepository;
import jakarta.persistence.EntityManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.*;
import static com.poolguard.alert.AlertModels.*;

@Component
public class AlertDeliveryWorker {
    private final AlertService alerts;
    private final EntityManager em;
    private final NotificationSender sender;
    private final NotificationProperties config;
    private final ManagedAccountRepository accounts;
    public AlertDeliveryWorker(AlertService alerts,EntityManager em,NotificationSender sender,NotificationProperties config,
            ManagedAccountRepository accounts) {
        this.alerts=alerts; this.em=em; this.sender=sender; this.config=config; this.accounts=accounts;
    }
    @Scheduled(fixedDelayString="${poolguard.notifications.poll-ms:10000}")
    public void tick() {
        if(!config.isWorkerEnabled()) return;
        for(int i=0;i<5;i++) if(!deliverOne()) break;
    }
    public boolean deliverOne() {
        var task=alerts.locked(() -> {
            var at=OffsetDateTime.now(ZoneOffset.UTC);
            var due=em.createQuery("from AlertDelivery d where (d.status='PENDING' or d.status='SENDING') and d.nextAttemptAt<=:at order by d.createdAt,d.id",Delivery.class)
                .setParameter("at",at).setMaxResults(1).getResultList();
            if(due.isEmpty()) return null;
            var d=due.get(0);
            if(d.getAttempts()>=5) { d.setStatus("FAILED"); d.setLastError("发送任务中断，已达到最大尝试次数"); return d; }
            if(d.getAccountId()!=null) {
                var account=accounts.findById(d.getAccountId()).orElse(null);
                var rule=account==null?null:alerts.effective(account);
                if(rule==null || !rule.isEnabled() || ("EMAIL".equals(d.getChannel())&&!rule.isEmailEnabled())
                        || ("WEBHOOK".equals(d.getChannel())&&!rule.isWebhookEnabled())) {
                    d.setStatus("SKIPPED"); d.setLastError("通知规则已关闭"); return d;
                }
            }
            d.setStatus("SENDING"); d.setAttempts(d.getAttempts()+1);
            d.setNextAttemptAt(at.plusMinutes(2)); // Reclaim after an interrupted sender process.
            return d;
        });
        if(task==null) return false;
        if(!task.getStatus().equals("SENDING")) return true;
        String failure=null;
        try { sender.send(task); }
        catch(Exception e) {
            // Provider exception messages may contain credentials, recipients or URLs.
            failure=task.getChannel().equals("EMAIL")?"SMTP 发送失败，请检查连接、TLS、邮箱账号及授权码":"Webhook 发送失败，请检查地址、认证和接收服务";
            if(e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
        final String error=failure;
        alerts.locked(() -> {
            var d=em.find(Delivery.class,task.getId());
            if(!d.getStatus().equals("SENDING") || d.getAttempts()!=task.getAttempts()) return null;
            var at=OffsetDateTime.now(ZoneOffset.UTC);
            if(error==null) { d.setStatus("SENT"); d.setSentAt(at); d.setLastError(null); }
            else {
                d.setLastError(error); d.setStatus(d.getAttempts()>=5?"FAILED":"PENDING");
                d.setNextAttemptAt(at.plusMinutes(1L << (d.getAttempts()-1)));
            }
            return null;
        });
        return true;
    }
}
