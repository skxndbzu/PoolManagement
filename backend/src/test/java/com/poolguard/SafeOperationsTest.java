package com.poolguard;

import com.poolguard.adapter.*;
import com.poolguard.alert.*;
import com.poolguard.dto.*;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import com.poolguard.service.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import jakarta.persistence.EntityManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:safe-operations;MODE=PostgreSQL;DB_CLOSE_DELAY=-1","poolguard.detection.disable-failures=3"})
@ActiveProfiles("demo") @AutoConfigureMockMvc
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SafeOperationsTest {
    @Autowired DetectionService detection;
    @Autowired DetectionTasks tasks;
    @Autowired AccountService service;
    @Autowired PolicyService policies;
    @Autowired SettingsService settings;
    @Autowired ManagedAccountRepository accounts;
    @Autowired DetectionRunRepository runs;
    @Autowired DetectionResultRepository results;
    @Autowired AppSettingRepository rows;
    @Autowired OperationLock lock;
    @Autowired QualityOutbox outbox;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager manager;
    @Autowired MockMvc mvc;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path archivePath;
    @MockitoSpyBean(name="demoCodexProxy") ProjectAdapter adapter;
    @MockitoSpyBean(name="demoSub2api") ProjectAdapter unrelated;
    @MockitoSpyBean AlertService alerts;

    @BeforeEach void setup() {
        service.sync();
        for(var a:accounts.findAll()) {a.setMonitoring(a.getId().equals(account().getId()));a.setDetectionModels("model-a\nmodel-b");accounts.save(a);}
        put("parallelism","1");
    }
    @Test void noopAndMetadataSavesPreserveEvidenceAndUnresolvedAlert() {
        var r=alerts.rules().get(0);
        alerts.saveRule("global",new AlertDtos.RuleInput(true,2,2,24,false,60,0,1,false,false,"",r.getRevision()));
        wrong();check();check();outbox.drain();
        assertThat(account().getFailStreak()).isEqualTo(2);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(alertRow().active()).isTrue());
        String revision=policies.revision();var original=policies.list().get(0);
        savePolicies(false);assertThat(policies.revision()).isEqualTo(revision);
        service.updateModels(account().getId(),new AccountDtos.DetectionModelsRequest(List.of("model-b","model-a")));
        assertThat(account().getFailStreak()).isEqualTo(2);
        savePolicies(true);assertThat(policies.list().get(0).version()).isGreaterThan(original.version());
        assertThat(alertRow().valid()).isEqualTo(2);assertThat(alertRow().active()).isTrue();
        check();assertThat(account().getDisabledByGuard()).isTrue();
    }
    @Test void exploratoryAndPartialDiagnosisNeverChangeControlCounters() {
        wrong();check();var before=account();
        var a=account();a.setUpstreamModels("exploratory");accounts.save(a);
        finish(detection.startOne(a.getId(),"exploratory").id());
        assertThat(account().getFailStreak()).isEqualTo(before.getFailStreak());
        assertThat(account().getDisabledByGuard()).isFalse();
        good();finish(detection.startOne(a.getId(),"model-a").id());
        assertThat(account().getFailStreak()).isEqualTo(1);
        wrong();check();assertThat(account().getFailStreak()).isEqualTo(2);
        assertThatThrownBy(()->detection.startOne(a.getId(),"model-a",true)).hasMessageContaining("全部配置模型");
        verify(adapter,never()).setSchedulable("demo-good",false);
    }
    @Test void stopIsAuthenticatedIdempotentAndCancelsInFlightProbeWithoutLateControl() throws Exception {
        var entered=new CountDownLatch(1);var interrupted=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();try {new CountDownLatch(1).await(10,TimeUnit.SECONDS);}catch(InterruptedException e){interrupted.countDown();throw new AdapterException("cancelled");}return new ProjectAdapter.Answer("wrong",1);})
            .when(adapter).ask(eq("demo-good"),anyString(),anyString());
        var run=detection.startNow("MANUAL");assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
        mvc.perform(post("/api/detection-runs/"+run.id()+"/stop")).andExpect(status().isUnauthorized());
        assertThat(runs.isStopRequested(run.id())).isFalse();
        mvc.perform(post("/api/detection-runs/"+run.id()+"/stop").with(user("reviewer"))).andExpect(status().isOk());
        var done=finish(run.id());assertThat(done.getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(done.getCompletedChecks()).isZero();assertThat(interrupted.await(2,TimeUnit.SECONDS)).isTrue();
        mvc.perform(post("/api/detection-runs/"+run.id()+"/stop").with(user("reviewer"))).andExpect(status().isOk());
        assertThat(account().getFailStreak()).isZero();verify(adapter,never()).setSchedulable(anyString(),anyBoolean());
        good();assertThat(check().getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }
    @Test void cancellationPreservesCompletedResultsAndNeverStartsLaterQuestions() throws Exception {
        var entered=new CountDownLatch(1);
        doReturn(new ProjectAdapter.Answer("408",1)).when(adapter).ask(eq("demo-good"),eq("model-a"),anyString());
        doAnswer(call->{entered.countDown();Thread.sleep(10000);return new ProjectAdapter.Answer("wrong",1);}).when(adapter).ask(eq("demo-good"),eq("model-b"),anyString());
        var run=detection.startNow("MANUAL");assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> results.findByRunIdOrderByCreatedAtAsc(run.id()).size()==1);
        detection.stop(run.id());
        var done=finish(run.id());assertThat(done.getCompletedChecks()).isEqualTo(1);
        assertThat(results.findByRunIdOrderByCreatedAtAsc(run.id())).hasSize(1);
        assertThat(account().getCheckCount()).isZero();assertThat(account().getFailStreak()).isZero();
    }
    @Test void manualPauseDuringProbeWinsWithoutWaitingForBatchLock() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();release.await(5,TimeUnit.SECONDS);return new ProjectAdapter.Answer("wrong",1);}).when(adapter).ask(eq("demo-good"),anyString(),anyString());
        var run=detection.startNow("MANUAL");assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
        service.action(account().getId(),new AccountDtos.AccountActionRequest("pause"));release.countDown();
        finish(run.id());assertThat(account().getMonitoring()).isFalse();assertThat(account().getRemoteEnabled()).isTrue();
        verify(adapter,never()).setSchedulable(anyString(),anyBoolean());
        service.action(account().getId(),new AccountDtos.AccountActionRequest("resume"));assertThat(account().getMonitoring()).isTrue();
    }
    @Test void alertFailureDoesNotAbortDetectionAndOutboxCanReplay() {
        var second=accounts.findByProjectCodeAndExternalAccountId("codex-proxy-rs","demo-bad").orElseThrow();second.setMonitoring(true);accounts.save(second);
        doReturn(new ProjectAdapter.Answer("408",1)).when(adapter).ask(anyString(),anyString(),anyString());
        doThrow(new IllegalStateException("injected alert failure")).when(alerts).recordRound(any(),any(),anyList(),anyList());
        var run=check();assertThat(run.getPassedAccounts()).isEqualTo(2);assertThat(run.getCompletedChecks()).isEqualTo(4);assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outbox.pending()).isEqualTo(2);
        doCallRealMethod().when(alerts).recordRound(any(),any(),anyList(),anyList());
        new TransactionTemplate(manager).executeWithoutResult(tx -> em.createQuery("update QualityOutboxTask set nextAttemptAt=:at").setParameter("at",OffsetDateTime.now().minusDays(1)).executeUpdate());
        outbox.drain();await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(outbox.pending()).isZero());
        assertThat(alertRow().valid()).isEqualTo(1);outbox.drain();assertThat(alertRow().valid()).isEqualTo(1);
    }
    @Test void errorsShowCurrentProblemAndPauseFailureEvidenceRatherThanEraseIt() {
        good();check();var valid=account().getLastValidCheckAt();
        wrong();check();assertThat(account().getStatus()).isEqualTo(AccountStatus.WATCHING);
        doThrow(new AdapterException("HTTP 502")).when(adapter).ask(eq("demo-good"),eq("model-b"),anyString());
        check();assertThat(account().getStatus()).isEqualTo(AccountStatus.ERROR);assertThat(account().getFailStreak()).isEqualTo(1);
        assertThat(account().getLastValidCheckAt()).isAfterOrEqualTo(valid);wrong();check();assertThat(account().getFailStreak()).isEqualTo(2);
        doThrow(new AdapterException("HTTP 502")).when(adapter).ask(eq("demo-good"),anyString(),anyString());
        check();check();check();assertThat(alerts.operational()).isNotEmpty();alerts.monitorAvailability();
        assertThat(em.createQuery("select count(e) from AlertEvent e where e.kind='DOWN'",Long.class).getSingleResult()).isEqualTo(1);
    }
    @Test void abandonedRunsRecoverWithoutStartingAnotherDetectionButActiveLeaseIsRespected() {
        var orphan=runs.save(DetectionRun.builder().id(UUID.randomUUID()).triggerType("MANUAL").status(RunStatus.RUNNING)
            .totalAccounts(1).passedAccounts(0).failedAccounts(0).startedAt(OffsetDateTime.now().minusHours(1)).build());
        try(var lease=lock.acquireBatch()) {tasks.recoverAbandoned();assertThat(runs.findById(orphan.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.RUNNING);}
        tasks.recoverAbandoned();assertThat(runs.findById(orphan.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.INTERRUPTED);
    }
    @Test void catalogConflictScopeTrialAndScheduleSemanticsAreExplicit() {
        String old=policies.revision();var p=policies.list().get(0);
        policies.update(p.id(),new PolicyDtos.PolicyRequest(p.title(),p.answer(),"updated",1,true,p.matchMode(),"codex-proxy-rs","model-a",true,0.0));
        assertThatThrownBy(()->policies.replace(List.of(),old)).hasMessageContaining("其他窗口");
        wrong();var run=check();assertThat(run.getPlannedChecks()).isEqualTo(1);assertThat(account().getDisabledByGuard()).isFalse();
        var next=OffsetDateTime.now().plusHours(1);put("next_run_at",next.toString());settings.update(new SettingsDtos.SettingsRequest(5,"minutes",2,4));
        assertThat(settings.nextRunAt()).isEqualTo(next);
        settings.update(new SettingsDtos.SettingsRequest(2,"hours",2,4));assertThat(alerts.warnings()).anyMatch(w->w.contains("无法"));
    }
    @Test void singleAccountDiagnosisDoesNotDependOnUnrelatedProjectDirectory() {
        doThrow(new AdapterException("unrelated unavailable")).when(unrelated).listAccounts();good();
        var run=finish(detection.startOne(account().getId(),"model-a").id());assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        verify(unrelated,times(1)).listAccounts(); // Setup only.
    }
    @Test void apiUsesServerPaginationAndRecordsOperator() throws Exception {
        mvc.perform(get("/api/accounts/page").param("pageSize","2").with(user("admin"))).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(post("/api/accounts/"+account().getId()+"/actions").with(user("operator-a")).contentType("application/json").content("{\"action\":\"observe\",\"reason\":\"new policy trial\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.observeOnly").value(true));
        mvc.perform(get("/api/operations/audit").with(user("admin"))).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].actor").value("operator-a"));
    }
    @Test void retentionArchivesBeforeDeletingAndLeavesDatabaseUntouchedOnStorageFailure() throws Exception {
        put("retention_days","1");good();var run=check();outbox.drain();
        var old=OffsetDateTime.now().minusDays(10);run.setStartedAt(old);run.setFinishedAt(old.plusMinutes(1));runs.save(run);
        var invalid=archivePath.resolve("not-a-directory");java.nio.file.Files.writeString(invalid,"occupied");
        var broken=new HistoryRetention(settings,mapper,manager,lock,invalid.toString());
        org.springframework.test.util.ReflectionTestUtils.setField(broken,"em",em);
        assertThatThrownBy(broken::archive).isInstanceOf(IllegalStateException.class);
        assertThat(runs.existsById(run.getId())).isTrue();assertThat(results.findByRunIdOrderByCreatedAtAsc(run.getId())).hasSize(2);
        var archive=new HistoryRetention(settings,mapper,manager,lock,archivePath.resolve("valid").toString());
        org.springframework.test.util.ReflectionTestUtils.setField(archive,"em",em);archive.archive();
        assertThat(archive.files()).hasSize(1);assertThat(runs.existsById(run.getId())).isFalse();
        try(var gzip=new java.util.zip.GZIPInputStream(archive.file(archive.files().get(0)).getInputStream())) {
            var payload=mapper.readTree(gzip);assertThat(payload.path("runs").get(0).path("id").asText()).isEqualTo(run.getId().toString());
            assertThat(payload.path("results").size()).isEqualTo(2);
        }
    }
    @Test void removingPolicyDuringProbePreservesSnapshotAndHistoricalReferences() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();release.await(5,TimeUnit.SECONDS);return new ProjectAdapter.Answer("408",1);})
            .when(adapter).ask(eq("demo-good"),anyString(),anyString());
        var policy=policies.list().get(0);var run=detection.startDiagnostic();
        assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
        policies.delete(policy.id());assertThat(policies.list()).noneMatch(p -> p.id().equals(policy.id()));
        release.countDown();assertThat(finish(run.id()).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(results.findByRunIdOrderByCreatedAtAsc(run.id())).hasSize(2).allMatch(r -> r.getPolicyId().equals(policy.id()));
        new TransactionTemplate(manager).execute(status->{
            assertThat(((Number)em.createNativeQuery("select count(*) from check_policies where retired=true").getSingleResult()).intValue()).isEqualTo(1);return null;
        });
    }
    @Test void upgradeKeepsExactlyMatchingLegacyCountersSamplesAndIncidents() {
        var rule=alerts.rules().get(0);
        alerts.saveRule("global",new AlertDtos.RuleInput(true,2,2,24,false,60,0,1,false,false,"",rule.getRevision()));
        wrong();check();check();outbox.drain();assertThat(alertRow().active()).isTrue();
        new TransactionTemplate(manager).execute(status->{
            var snapshot=em.createQuery("from CheckPolicy where active=true order by sortOrder",CheckPolicy.class).getResultList();
            var a=em.find(ManagedAccount.class,account().getId());
            a.setEvaluationFingerprint(PolicySelection.legacyFingerprint(String.join("\n",a.modelsToDetect()),snapshot,false));
            for(var model:a.modelsToDetect()) {
                String legacy=PolicySelection.legacyFingerprint(model,snapshot,true);
                em.createQuery("update QualitySample set fingerprint=:f where accountId=:a and model=:m")
                    .setParameter("f",legacy).setParameter("a",a.getId()).setParameter("m",model).executeUpdate();
                var state=em.find(AlertModels.State.class,UUID.nameUUIDFromBytes((a.getId()+"\n"+model).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                state.setFingerprint(legacy);state.setRuleSignature("global:"+alerts.rules().get(0).getRevision());
            }
            return null;
        });
        alerts.upgradeLegacyEvidence();assertThat(account().getFailStreak()).isEqualTo(2);
        assertThat(alertRow().valid()).isEqualTo(2);assertThat(alertRow().active()).isTrue();
        check();assertThat(account().getDisabledByGuard()).isTrue();
    }
    private void savePolicies(boolean metadata) {policies.replace(policies.list().stream().map(p -> new PolicyDtos.PolicySave(p.id(),new PolicyDtos.PolicyRequest(p.title(),p.answer(),metadata?"new label":p.model(),p.sortOrder(),p.active(),p.matchMode()))).toList());}
    private AlertDtos.Row alertRow() {return alerts.rows().stream().filter(r -> r.accountId().equals(account().getId()) && r.model().equals("model-a")).findFirst().orElseThrow();}
    private ManagedAccount account() {return accounts.findByProjectCodeAndExternalAccountId("codex-proxy-rs","demo-good").orElseThrow();}
    private void put(String key,String value) {rows.save(new AppSetting(key,value,OffsetDateTime.now()));}
    private void good() {doReturn(new ProjectAdapter.Answer("408",1)).when(adapter).ask(eq("demo-good"),anyString(),anyString());}
    private void wrong() {doReturn(new ProjectAdapter.Answer("wrong",1)).when(adapter).ask(eq("demo-good"),anyString(),anyString());}
    private DetectionRun check() {put("next_run_at",OffsetDateTime.now().minusMinutes(1).toString());return finish(detection.startNow("SCHEDULED").id());}
    private DetectionRun finish(UUID id) {
        await().atMost(Duration.ofSeconds(12)).until(()->runs.findById(id).orElseThrow().getStatus()!=RunStatus.RUNNING);
        await().atMost(Duration.ofSeconds(5)).ignoreException(org.springframework.web.server.ResponseStatusException.class).until(()->{try(var lease=lock.acquireBatch()){return true;}});
        return runs.findById(id).orElseThrow();
    }
}
