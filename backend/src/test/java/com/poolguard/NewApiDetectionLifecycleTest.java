package com.poolguard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.adapter.*;
import com.poolguard.dto.AccountDtos;
import com.poolguard.dto.SettingsDtos;
import com.poolguard.model.RunStatus;
import com.poolguard.repository.*;
import com.poolguard.service.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:new-api-lifecycle;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@ActiveProfiles("demo")
@Import(NewApiDetectionLifecycleTest.Config.class)
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class NewApiDetectionLifecycleTest {
    @Autowired MockNewApi remote;
    @Autowired NewApiAdapter adapter;
    @Autowired AccountService service;
    @Autowired DetectionService detection;
    @Autowired SettingsService settings;
    @Autowired ManagedAccountRepository accounts;
    @Autowired DetectionRunRepository runs;
    @Autowired OperationLock lock;

    @Test void channelFailureIsolationFullModelRecoveryAndErrors() {
        settings.update(new SettingsDtos.SettingsRequest(5,"minutes",1,1));
        service.sync();
        var channel = accounts.findByProjectCodeAndExternalAccountId("new-api","7").orElseThrow();
        assertThat(channel.getEmailMasked()).isEqualTo("文字渠道 A");
        assertThat(channel.modelsToDetect()).isEmpty();
        assertThat(channel.modelsFromUpstream()).containsExactly("model-a","model-b");
        var second=accounts.findByProjectCodeAndExternalAccountId("new-api","8").orElseThrow();
        assertThat(second.modelsFromUpstream()).containsExactly("model-c");
        assertThat(second.modelsToDetect()).isEmpty();
        for (var item : accounts.findAll()) { item.setMonitoring(item.getId().equals(channel.getId())); accounts.save(item); }
        // No implicit model means no probe or isolation inspection, even when monitoring is enabled.
        check();
        assertThat(remote.probedModels).isEmpty();assertThat(remote.controlActions).isEmpty();
        assertThatThrownBy(() -> detection.startOne(second.getId())).hasMessageContaining("配置检测模型");
        assertThat(adapter.refreshModels("7")).containsExactlyInAnyOrder("model-a","model-b");
        service.updateModels(channel.getId(),new AccountDtos.DetectionModelsRequest(List.of("model-a","model-b")));
        service.updateModels(second.getId(),new AccountDtos.DetectionModelsRequest(List.of("model-c")));
        service.sync();
        assertThat(accounts.findById(channel.getId()).orElseThrow().modelsToDetect()).containsExactly("model-a","model-b");
        assertThat(accounts.findById(second.getId()).orElseThrow().modelsToDetect()).containsExactly("model-c");
        remote.wrong = true;
        check();
        channel = accounts.findById(channel.getId()).orElseThrow();
        assertThat(channel.getDisabledByGuard()).isTrue();
        assertThat(remote.enabled).isFalse();
        assertThat(remote.probedModels).containsExactlyInAnyOrder("model-a","model-b");
        assertThat(remote.controlActions).containsExactly("disable");
        // The first model passing cannot recover a channel whose second model fails.
        remote.probedModels.clear(); remote.wrong = false; remote.failSecond = true;
        check();
        assertThat(remote.probedModels).containsExactlyInAnyOrder("model-a","model-b");
        assertThat(remote.enabled).isFalse();
        remote.failSecond = false; remote.httpError = true;
        check();
        assertThat(remote.enabled).isFalse();
        remote.httpError = false;
        check();
        assertThat(remote.enabled).isTrue();
        assertThat(accounts.findById(channel.getId()).orElseThrow().getDisabledByGuard()).isFalse();
        assertThat(remote.controlActions).contains("restore");
        // A channel probe error on a healthy channel does not disable it.
        remote.httpError = true; check(); assertThat(remote.enabled).isTrue(); remote.httpError = false;
        remote.badIdentity = true;
        assertThatThrownBy(() -> adapter.ask("7","model-a","question")).isInstanceOf(AdapterException.class);
        remote.badIdentity = false;
        remote.incomplete = true;
        assertThatThrownBy(() -> adapter.ask("7","model-a","question")).isInstanceOf(AdapterException.class);
        remote.incomplete = false;
        adapter.setSchedulable("7",false); assertThat(remote.enabled).isFalse();
        adapter.setSchedulable("7",true); assertThat(remote.enabled).isTrue();
        remote.probedModels.clear();
        var diagnostic=detection.startOne(second.getId(),"model-c");
        await().atMost(Duration.ofSeconds(10)).until(() -> runs.findById(diagnostic.id()).orElseThrow().getStatus()!=RunStatus.RUNNING);
        assertThat(remote.probedModels).containsExactly("model-c");
        assertThat(remote.authorization).containsOnly("Bearer mock-admin-pat");
        assertThat(remote.prompts).allMatch(p -> !p.isBlank());
    }
    @Test void nativeRecoveryResumesButManualPauseAndReceiptConflictPersist() {
        service.sync();
        var id=accounts.findByProjectCodeAndExternalAccountId("new-api","7").orElseThrow().getId();
        remote.enabled=false;service.sync();
        assertThat(accounts.findById(id).orElseThrow().getPauseCause()).isEqualTo("UPSTREAM_AUTO");
        remote.enabled=true;service.sync();
        assertThat(accounts.findById(id).orElseThrow().getMonitoring()).isTrue();
        service.action(id,new AccountDtos.AccountActionRequest("pause"));
        remote.enabled=false;service.sync();remote.enabled=true;service.sync();
        assertThat(accounts.findById(id).orElseThrow().getPauseCause()).isEqualTo("MANUAL");
        assertThat(accounts.findById(id).orElseThrow().getMonitoring()).isFalse();
        service.action(id,new AccountDtos.AccountActionRequest("resume"));
        service.updateModels(id,new AccountDtos.DetectionModelsRequest(List.of("model-a")));
        var account=accounts.findById(id).orElseThrow();
        account.setGuardOperationId("old-receipt");account.setDisabledByGuard(true);accounts.save(account);
        remote.conflict=true;check();
        account=accounts.findById(id).orElseThrow();
        assertThat(account.getPauseCause()).isEqualTo("CONFLICT");
        assertThat(account.getPauseReason()).contains("new-api").doesNotContain("CPR");
        assertThat(account.getMonitoring()).isFalse();
        remote.enabled=false;service.sync();remote.enabled=true;service.sync();
        assertThat(accounts.findById(id).orElseThrow().getPauseCause()).isEqualTo("CONFLICT");
        service.action(id,new AccountDtos.AccountActionRequest("resume"));
        assertThat(accounts.findById(id).orElseThrow().getLastFailureReason()).isNull();
    }
    private void check() {
        var id = detection.startNow("MANUAL").id();
        await().atMost(Duration.ofSeconds(10)).until(() -> runs.findById(id).orElseThrow().getStatus() != RunStatus.RUNNING);
        await().atMost(Duration.ofSeconds(10)).ignoreException(org.springframework.web.server.ResponseStatusException.class)
            .until(() -> { try(var lease = lock.acquire()) { lease.assertHeld(); return true; } });
    }
    @TestConfiguration static class Config {
        @Bean MockNewApi mockNewApi() throws Exception { return new MockNewApi(); }
        @Bean NewApiAdapter newApiAdapter(ObjectMapper mapper,MockNewApi remote) {
            return new NewApiAdapter(mapper,"http://127.0.0.1:"+remote.server.getAddress().getPort(),"mock-admin-pat",true,"auto");
        }
    }
    static class MockNewApi implements AutoCloseable {
        final HttpServer server;
        volatile boolean enabled=true,wrong,failSecond,httpError,badIdentity,incomplete,conflict;
        long version;
        String operation;
        final List<String> probedModels = new CopyOnWriteArrayList<>(), controlActions = new CopyOnWriteArrayList<>(), authorization = new CopyOnWriteArrayList<>(), prompts = new CopyOnWriteArrayList<>();
        MockNewApi() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            var mapper = new ObjectMapper();
            server.createContext("/api/channel/",exchange -> {
                authorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
                String path = exchange.getRequestURI().getPath();
                var body = "POST".equals(exchange.getRequestMethod()) ? mapper.readTree(exchange.getRequestBody()) : null;
                Object data; int status = 200;
                var item = Map.of("id",7,"name","文字渠道 A","status",enabled?1:3,"models","model-a,model-b");
                if (path.endsWith("/probe")) {
                    String requested = body.path("model").asText(); probedModels.add(requested); prompts.add(body.path("prompt").asText());
                    status = httpError ? 502 : 200;
                    data = Map.of("channelId",badIdentity?999:body.path("channelId").asInt(),"model",requested,"text",wrong || failSecond && requested.equals("model-b") ? "wrong" : "408","completed",!incomplete,"controlVersion",Long.toString(version));
                } else if (path.endsWith("/control")) {
                    String action = body.path("action").asText(), op = body.path("operationId").asText(); controlActions.add(action);
                    if (action.equals("disable")) {
                        if (!enabled || !Long.toString(version).equals(body.path("expectedControlVersion").asText())) status=409;
                        else { operation=op; enabled=false; version++; }
                    } else if (action.equals("restore")) {
                        if (!op.equals(operation)) status=409; else { enabled=true; version++; }
                    }
                    data = Map.of("channelId",7,"operationId",op,"enabled",enabled,"controlVersion",Long.toString(version),"state",conflict?"conflict":op.equals(operation) ? enabled?"restored":"isolated" : enabled?"none":"conflict");
                } else if (path.endsWith("/status")) { enabled=body.path("status").asInt()==1; version++; operation=null; data=true;
                } else if (path.endsWith("/7")) data = Map.of("id",7,"models","model-a,model-b","status",enabled?1:2);
                else data = Map.of("items",List.of(item,Map.of("id",8,"name","文字渠道 B","status",1,"models","model-c")),"total",2,"page",1,"page_size",100);
                byte[] bytes = mapper.writeValueAsString(Map.of("success",status==200,"data",data)).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json"); exchange.sendResponseHeaders(status,bytes.length);
                exchange.getResponseBody().write(bytes); exchange.close();
            });
            server.start();
        }
        public void close() { server.stop(0); }
    }
}
