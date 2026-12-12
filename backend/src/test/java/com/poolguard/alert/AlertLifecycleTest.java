package com.poolguard.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import com.poolguard.service.AccountService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static com.poolguard.alert.AlertModels.*;
import static com.poolguard.alert.AlertDtos.*;

@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:quality-alerts;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@ActiveProfiles("demo") @AutoConfigureMockMvc
class AlertLifecycleTest {
    @Autowired AlertService alerts;
    @Autowired AlertDeliveryWorker worker;
    @Autowired NotificationProperties config;
    @Autowired NotificationSender sender;
    @Autowired EntityManager em;
    @Autowired AccountService accountService;
    @Autowired ManagedAccountRepository accounts;
    @Autowired DetectionRunRepository runs;
    @Autowired DetectionResultRepository results;
    @Autowired CheckPolicyRepository policies;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    ManagedAccount account;
    List<CheckPolicy> questions;

    @BeforeEach void setup() {
        alerts.locked(() -> {
            for(String table:List.of("AlertDelivery","AlertEvent","AlertState","QualitySample","AlertRule")) em.createQuery("delete from "+table).executeUpdate();
            em.clear();
            var rule=new Rule();rule.setScope("global");em.persist(rule);return null;
        });
        config.setSmtp(new NotificationProperties.Smtp()); config.setWebhook(new NotificationProperties.Webhook()); config.setWorkerEnabled(false);
        accountService.sync();
        account=accounts.findByProjectCodeAndExternalAccountId("codex-proxy-rs","demo-good").orElseThrow();
        account.setDetectionModels("model-a\nmodel-b");account.setMonitoring(true);account.setRemoteEnabled(true);account.setSourcePresent(true);accounts.save(account);
        questions=new ArrayList<>();
        policies.deleteAll();
        for(int i=0;i<2;i++) questions.add(policies.save(CheckPolicy.builder().id(UUID.randomUUID()).title("计算 17 × 24")
            .expectedAnswer("408").matchMode(MatchMode.EXACT).capabilityTag("quality").active(true).sortOrder(i).version(1)
            .createdAt(OffsetDateTime.now()).updatedAt(OffsetDateTime.now()).build()));
    }
    Rule rule(String scope,boolean enabled,boolean manual,int window,int failures,boolean email) {
        var existing=alerts.rules().stream().filter(r->r.getScope().equals(scope)).findFirst().orElse(null);
        return alerts.saveRule(scope,new RuleInput(enabled,window,failures,24,manual,60,0,2,email,false,
            email?"alerts@example.test":"",existing==null?0:existing.getRevision()));
    }
    DetectionRun round(String a,String b,String trigger,boolean controlError) {
        var run=runs.save(DetectionRun.builder().id(UUID.randomUUID()).triggerType(trigger).status(RunStatus.SUCCEEDED)
            .totalAccounts(1).passedAccounts(0).failedAccounts(0).errorAccounts(0).startedAt(OffsetDateTime.now()).build());
        for(String model:List.of("model-a","model-b")) {
            String outcome=model.equals("model-a")?a:b;
            if(outcome.equals("MISSING")) continue;
            for(var q:questions) results.save(DetectionResult.builder().id(UUID.randomUUID()).runId(run.getId()).accountId(account.getId())
                .policyId(q.getId()).model(model).question(q.getTitle()).expectedAnswer(q.getExpectedAnswer()).matchMode(q.getMatchMode())
                .outcome(outcome).passed(outcome.equals("PASS")).score(outcome.equals("PASS")?100:0)
                .answerExcerpt(outcome.equals("PASS")?"408":"409").createdAt(OffsetDateTime.now()).build());
        }
        if(controlError) results.save(DetectionResult.builder().id(UUID.randomUUID()).runId(run.getId()).accountId(account.getId())
            .passed(false).score(0).outcome("ERROR").reason("禁用接口失败").createdAt(OffsetDateTime.now()).build());
        alerts.recordRound(run,account,List.of("model-a","model-b"),questions);
        return run;
    }
    Row row(String model) { return alerts.rows().stream().filter(r->r.accountId().equals(account.getId())&&r.model().equals(model)).findFirst().orElseThrow(); }
    long count(String type) { return em.createQuery("select count(e) from "+type+" e",Long.class).getSingleResult(); }

    @Test void syncRestoresFullEmailAcrossAccountCatalogAndHistoricalAlertViews() {
        String fullEmail=account.getEmailMasked();
        String masked=fullEmail.substring(0,1)+"•••"+fullEmail.substring(fullEmail.indexOf('@'));
        account.setEmailMasked(masked);accounts.save(account);
        rule("global",true,false,2,2,true);
        round("FAIL","FAIL","SCHEDULED",false);round("FAIL","FAIL","SCHEDULED",false);
        assertThat(count("AlertEvent")).isPositive();assertThat(count("AlertDelivery")).isPositive();
        accountService.sync();
        assertThat(accountService.search("codex-proxy-rs",fullEmail)).anyMatch(a -> a.email().equals(fullEmail));
        assertThat(accounts.catalog()).anyMatch(a -> a.getId().equals(account.getId()) && a.getEmail().equals(fullEmail));
        assertThat(row("model-a").name()).isEqualTo(fullEmail);
        for(String type:List.of("events","deliveries")) {
            var history=mapper.valueToTree(alerts.history(type,1)).toString();
            assertThat(history).contains(fullEmail).doesNotContain(masked);
        }
        // Rendering does not rewrite previously sent messages or event evidence.
        assertThat(em.createQuery("from AlertEvent",Event.class).getResultList()).allMatch(e -> e.getObjectLabel().contains(masked));
        assertThat(em.createQuery("from AlertDelivery",Delivery.class).getResultList()).allMatch(d -> d.getBody().contains(masked));
    }

    @Test void singleFailureWindowAlertsOnFirstRoundAndRecoversOnOnePass() throws Exception {
        var input=new RuleInput(true,1,1,24,false,1,0,1,true,false,"alerts@example.test",alerts.rules().get(0).getRevision());
        mvc.perform(put("/api/alerts/rules?scope=global")
            .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin"))
            .contentType(APPLICATION_JSON).content(mapper.writeValueAsBytes(input))).andExpect(status().isOk());
        round("FAIL","PASS","SCHEDULED",false);
        assertThat(row("model-a").active()).isTrue();assertThat(count("AlertDelivery")).isEqualTo(1);
        round("ERROR","PASS","SCHEDULED",false);
        assertThat(count("AlertDelivery")).isEqualTo(1);
        round("PASS","PASS","SCHEDULED",false);
        assertThat(row("model-a").active()).isFalse();assertThat(count("AlertDelivery")).isEqualTo(2);
        round("FAIL","PASS","SCHEDULED",false);
        assertThat(row("model-a").active()).isTrue();assertThat(count("AlertDelivery")).isEqualTo(3);
    }

    @Test void notificationTimesUseBeijingAcrossMidnightRegardlessOfSourceOffset() {
        assertThat(AlertService.notificationTime(OffsetDateTime.parse("2026-11-19T15:53:58.884171Z")))
            .isEqualTo("2026-11-19 23:53:58 北京时间（UTC+08:00）");
        assertThat(AlertService.notificationTime(OffsetDateTime.parse("2026-11-19T18:10:00Z")))
            .isEqualTo("2026-11-20 02:10:00 北京时间（UTC+08:00）");
        assertThat(AlertService.notificationTime(OffsetDateTime.parse("2026-11-19T10:53:58-05:00")))
            .isEqualTo("2026-11-19 23:53:58 北京时间（UTC+08:00）");
    }

    @Test void notificationSubjectKeepsLongEmailInFull() {
        String email="a".repeat(64)+"@"+"b".repeat(63)+"."+"c".repeat(63)+".example.test";
        account.setEmailMasked(email);accounts.save(account);
        rule("global",true,false,2,2,true);
        round("FAIL","FAIL","SCHEDULED",false);round("FAIL","FAIL","SCHEDULED",false);
        assertThat(em.createQuery("from AlertDelivery",Delivery.class).getResultList()).isNotEmpty()
            .allMatch(d -> d.getSubject().endsWith(email) && d.getBody().contains(email)
                && d.getBody().contains("北京时间（UTC+08:00）")
                && d.getBody().matches("(?s).*失败时间：\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} 北京时间.*"));
    }

    @Test void modelRoundsDeduplicateAndControlErrorsDoNotHideQualityFailures() {
        rule("global",true,false,4,2,true);
        var first=round("FAIL","FAIL","SCHEDULED",true);
        alerts.recordRound(first,account,List.of("model-a","model-b"),questions);
        assertThat(count("QualitySample")).isEqualTo(2);
        assertThat(row("model-a").failures()).isEqualTo(1); // Two failed questions are one failed sample.
        round("ERROR","PASS","SCHEDULED",false);
        round("PASS","PASS","MANUAL",false);
        round("PASS","PASS","SCHEDULED",false);
        round("FAIL","FAIL","SCHEDULED",false);
        assertThat(row("model-a").valid()).isEqualTo(3);
        assertThat(row("model-a").errors()).isEqualTo(1);
        assertThat(row("model-a").status()).isEqualTo("INSUFFICIENT");
        round("PASS","PASS","SCHEDULED",false);
        assertThat(row("model-a").active()).isTrue();
        assertThat(row("model-b").active()).isTrue();
        assertThat(count("AlertEvent")).isEqualTo(2);
        // Different models crossing on different rounds generate independent events.
        assertThat(count("AlertDelivery")).isEqualTo(2);
        assertThat(alerts.evidence(account.getId(),"model-a").get(0).getEvidence()).isEmpty();
        assertThat(alerts.evidence(account.getId(),"model-a").stream().filter(s->s.getOutcome().equals("FAIL")).findFirst().orElseThrow().getEvidence())
            .contains("标准答案：408","实际回答：409");
    }

    @Test void batchingRecoveryErrorsStalenessAndNotificationCooldown() {
        rule("global",true,false,4,2,true);
        round("FAIL","FAIL","SCHEDULED",false);round("PASS","PASS","SCHEDULED",false);
        round("FAIL","FAIL","SCHEDULED",false);round("PASS","PASS","SCHEDULED",false);
        assertThat(count("AlertDelivery")).isEqualTo(1);
        assertThat(count("AlertEvent")).isEqualTo(2);
        // Whole-channel restoration must not erase the rolling quality window.
        account.setRemoteEnabled(true);accounts.save(account);
        round("FAIL","FAIL","SCHEDULED",false);
        assertThat(count("AlertDelivery")).isEqualTo(1);
        alerts.locked(()->{em.createQuery("update AlertState set lastEventAt=:old").setParameter("old",OffsetDateTime.now().minusHours(2)).executeUpdate();return null;});
        round("FAIL","FAIL","SCHEDULED",false);
        assertThat(count("AlertDelivery")).isEqualTo(2);
        round("ERROR","ERROR","SCHEDULED",false);
        assertThat(row("model-a").active()).isTrue();
        assertThat(count("AlertDelivery")).isEqualTo(2);
        for(int i=0;i<4;i++) round("PASS","PASS","SCHEDULED",false);
        assertThat(row("model-a").active()).isFalse();
        assertThat(em.createQuery("select count(e) from AlertEvent e where e.kind='RECOVERY'",Long.class).getSingleResult()).isEqualTo(2);
        // Expiring samples cannot fabricate a recovery.
        round("FAIL","FAIL","SCHEDULED",false);round("FAIL","FAIL","SCHEDULED",false);
        long eventCount=count("AlertEvent");
        alerts.locked(()->{em.createQuery("update QualitySample set createdAt=:old").setParameter("old",OffsetDateTime.now().minusDays(2)).executeUpdate();return null;});
        assertThat(row("model-a").valid()).isZero();
        assertThat(row("model-a").status()).isEqualTo("INSUFFICIENT");
        assertThat(row("model-a").active()).isTrue();
        assertThat(count("AlertEvent")).isEqualTo(eventCount);
    }

    @Test void inheritanceMuteFingerprintChangeAndPartialRounds() {
        rule("global",true,false,4,2,true);
        rule("project:codex-proxy-rs",false,false,4,2,true);
        assertThat(row("model-a").status()).isEqualTo("OFF");
        rule("account:"+account.getId(),true,true,2,1,true);
        assertThat(row("model-a").ruleScope()).isEqualTo("account:"+account.getId());
        alerts.mute(account.getId(),"model-a",4);
        round("FAIL","PASS","MANUAL",false);round("PASS","PASS","RETEST",false);
        assertThat(row("model-a").active()).isTrue();
        assertThat(count("AlertDelivery")).isZero();
        assertThat(em.createQuery("from AlertEvent",Event.class).getSingleResult().isMuted()).isTrue();
        round("MISSING","ERROR","SCHEDULED",false);
        assertThat(row("model-a").valid()).isEqualTo(2);
        assertThat(row("model-a").errors()).isEqualTo(1);
        var question=questions.get(0);question.setExpectedAnswer("new answer");question.setVersion(2);policies.save(question);
        assertThat(row("model-a").valid()).isZero();
        assertThat(row("model-a").active()).isTrue();
        assertThat(row("model-a").status()).isEqualTo("CONFIG_CHANGED");
        round("PASS","PASS","SCHEDULED",false);
        assertThat(row("model-a").valid()).isEqualTo(1);
        assertThat(em.createQuery("select count(e) from AlertEvent e where e.kind='RECOVERY'",Long.class).getSingleResult()).isZero();
        alerts.removeRule("account:"+account.getId()); assertThat(row("model-a").status()).isEqualTo("OFF");
        alerts.removeRule("project:codex-proxy-rs"); assertThat(row("model-a").ruleScope()).isEqualTo("global");
    }

    @Test void smtpQueueRetriesAndReclaimsInterruptedWork() throws Exception {
        try(var smtp=new FakeSmtp()) {
            config.getSmtp().setEnabled(true);config.getSmtp().setHost("127.0.0.1");config.getSmtp().setPort(smtp.port());
            config.getSmtp().setSecurity("NONE");config.getSmtp().setFrom("sender@example.test");
            rule("global",true,false,2,1,true);
            round("FAIL","FAIL","SCHEDULED",false);round("PASS","PASS","SCHEDULED",false);
            assertThat(worker.deliverOne()).isTrue();
            var task=em.createQuery("from AlertDelivery",Delivery.class).getSingleResult();
            assertThat(task.getStatus()).isEqualTo("SENT");
            String mail=smtp.messages.poll(3,TimeUnit.SECONDS);
            assertThat(mail).isNotNull().contains("Message-ID: <"+task.getId()+"@poolguard.local>");
            var decoded=new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new Properties()),
                new ByteArrayInputStream(mail.getBytes(StandardCharsets.UTF_8)));
            assertThat(decoded.getSubject()).contains("PoolGuard");
            assertThat(decoded.getContent().toString()).contains("model-a","model-b","失败率","标准答案：408");
            assertThat(worker.deliverOne()).isFalse();
            // Required STARTTLS must fail against a relay that does not offer it.
            config.getSmtp().setSecurity("STARTTLS");
            UUID testId=alerts.testNotification(new TestInput("EMAIL","receiver@example.test"));
            assertThat(worker.deliverOne()).isTrue();
            var failed=em.find(Delivery.class,testId);
            assertThat(failed.getStatus()).isEqualTo("PENDING");assertThat(failed.getAttempts()).isEqualTo(1);
            assertThat(failed.getLastError()).doesNotContain("sender@example.test","receiver@example.test");
            assertThat(worker.deliverOne()).isFalse(); // Backoff, not an immediate tight retry.
            config.getSmtp().setSecurity("NONE");
            alerts.locked(()->{var d=em.find(Delivery.class,testId);d.setStatus("SENDING");d.setNextAttemptAt(OffsetDateTime.now().minusMinutes(3));return null;});
            assertThat(worker.deliverOne()).isTrue();
            assertThat(em.find(Delivery.class,testId).getStatus()).isEqualTo("SENT");
            assertThat(em.find(Delivery.class,testId).getAttempts()).isEqualTo(2);
        }
    }

    @Test void adminOnlyValidationAndNoSecretDisclosure() throws Exception {
        mvc.perform(get("/api/alerts")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/alerts/test").contentType(APPLICATION_JSON).content("{\"channel\":\"EMAIL\",\"recipient\":\"a@example.test\"}"))
            .andExpect(status().isUnauthorized());
        var response=mvc.perform(post("/api/auth/login").contentType(APPLICATION_JSON).content("{\"username\":\"admin\",\"password\":\"pool-admin\"}")).andReturn().getResponse();
        String auth="Bearer "+mapper.readTree(response.getContentAsString()).path("token").asText();
        config.getSmtp().setPassword("do-not-expose-smtp-secret");config.getWebhook().setToken("do-not-expose-webhook-secret");
        mvc.perform(get("/api/alerts").header("Authorization",auth)).andExpect(status().isOk())
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("do-not-expose"))));
        var bad=new RuleInput(true,2,3,24,false,60,0,2,false,false,"",1);
        mvc.perform(put("/api/alerts/rules").param("scope","global").header("Authorization",auth).contentType(APPLICATION_JSON).content(mapper.writeValueAsString(bad)))
            .andExpect(status().isBadRequest());
        assertThatThrownBy(()->NotificationSender.addresses("a@example.test\r\nBcc: evil@example.test")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->alerts.saveRule("project:missing",new RuleInput(true,4,2,24,false,60,0,2,false,false,"",0))).isInstanceOf(IllegalArgumentException.class);
    }


    @Test void webhookRetriesAreBoundedAndRuleDisableCancelsPendingDelivery() throws Exception {
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var keys = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var http = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        http.createContext("/alerts", exchange -> {
            keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer test-webhook-token");
            received.add(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(503,-1);exchange.close();
        });
        http.start();
        try {
            config.getWebhook().setEnabled(true);config.getWebhook().setUrl("http://127.0.0.1:"+http.getAddress().getPort()+"/alerts");
            config.getWebhook().setToken("test-webhook-token");
            var id=alerts.testNotification(new TestInput("WEBHOOK",""));
            for(int i=0;i<5;i++) {
                assertThat(worker.deliverOne()).isTrue();
                if(i<4) alerts.locked(()->{em.find(Delivery.class,id).setNextAttemptAt(OffsetDateTime.now().minusMinutes(1));return null;});
            }
            assertThat(em.find(Delivery.class,id).getStatus()).isEqualTo("FAILED");
            assertThat(worker.deliverOne()).isFalse();
            assertThat(keys).hasSize(5).containsOnly(id.toString());
            assertThat(received).allSatisfy(body->assertThat(body).contains(id.toString()).doesNotContain("test-webhook-token"));
            alerts.retry(id);assertThat(em.find(Delivery.class,id).getStatus()).isEqualTo("PENDING");
            // Keep this failed endpoint's retry out of the next check.
            alerts.locked(()->{em.find(Delivery.class,id).setStatus("FAILED");return null;});
            rule("global",true,false,2,1,true);
            round("FAIL","FAIL","SCHEDULED",false);round("PASS","PASS","SCHEDULED",false);
            rule("global",false,false,2,1,true);
            assertThat(worker.deliverOne()).isTrue();
            assertThat(em.createQuery("select count(d) from AlertDelivery d where d.status='SKIPPED'",Long.class).getSingleResult()).isEqualTo(1);
        } finally {http.stop(0);}
    }

    @Test void removedObjectsWithoutQualityHistoryAreHidden() {
        account.setSourcePresent(false); accounts.save(account);
        assertThat(alerts.rows()).noneMatch(r -> r.accountId().equals(account.getId()));
        account.setSourcePresent(true); accounts.save(account);
        round("PASS","PASS","SCHEDULED",false);
        account.setSourcePresent(false); accounts.save(account);
        assertThat(row("model-a").status()).isEqualTo("PAUSED");
        assertThat(row("model-a").valid()).isEqualTo(1);
    }

    static class FakeSmtp implements AutoCloseable {
        final ServerSocket server=new ServerSocket(0,10,InetAddress.getLoopbackAddress());
        final BlockingQueue<String> messages=new LinkedBlockingQueue<>();
        final ExecutorService executor=Executors.newSingleThreadExecutor();
        FakeSmtp() throws IOException {executor.submit(()->{
            while(!server.isClosed()) {
                try(var socket=server.accept()) {
                    socket.setSoTimeout(5000);
                    var in=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8));
                    var out=new PrintWriter(new OutputStreamWriter(socket.getOutputStream(),StandardCharsets.UTF_8),true);
                    out.print("220 localhost test SMTP\r\n");out.flush();
                    String line;
                    while((line=in.readLine())!=null) {
                        if(line.startsWith("EHLO")||line.startsWith("HELO")) out.print("250 localhost\r\n");
                        else if(line.startsWith("MAIL")||line.startsWith("RCPT")||line.startsWith("RSET")) out.print("250 OK\r\n");
                        else if(line.equals("DATA")) {
                            out.print("354 end with dot\r\n");out.flush();var body=new StringBuilder();
                            while((line=in.readLine())!=null&&!line.equals(".")) body.append(line).append("\r\n");
                            messages.add(body.toString());out.print("250 queued\r\n");
                        } else if(line.equals("QUIT")) {out.print("221 bye\r\n");out.flush();break;}
                        else out.print("500 unsupported\r\n");
                        out.flush();
                    }
                }catch(IOException ignored) {}
            }
        });}
        int port(){return server.getLocalPort();}
        public void close() throws IOException {server.close();executor.shutdownNow();}
    }
}
