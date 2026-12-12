package com.poolguard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.adapter.*;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import com.poolguard.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import java.time.*;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:dynamic-threshold;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "poolguard.detection.disable-failures=2"})
@ActiveProfiles("demo")
@AutoConfigureMockMvc
class DynamicDisableThresholdTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AccountService service;
    @Autowired DetectionService detection;
    @Autowired ManagedAccountRepository accounts;
    @Autowired DetectionRunRepository runs;
    @Autowired AppSettingRepository settingRows;
    @Autowired OperationLock lock;
    @MockitoSpyBean(name="demoCodexProxy") ProjectAdapter adapter;

    @Test void savedThresholdControlsSubsequentRoundsWithoutRestartAndKeepsErrorProtection() throws Exception {
        var login=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"admin\",\"password\":\"pool-admin\"}")).andExpect(status().isOk()).andReturn();
        String auth="Bearer "+mapper.readTree(login.getResponse().getContentAsString()).path("token").asText();
        mvc.perform(get("/api/settings").header("Authorization",auth))
            .andExpect(status().isOk()).andExpect(jsonPath("$.disableFailures").value(2));
        for (int invalid : new int[]{0,21}) {
            mvc.perform(patch("/api/settings").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
                .content(body(invalid))).andExpect(status().isBadRequest());
        }
        mvc.perform(patch("/api/settings").contentType(MediaType.APPLICATION_JSON).content(body(1)))
            .andExpect(status().isUnauthorized());
        save(auth,3);
        // 旧页面保存其他设置时不携带新字段，不能把用户的禁用阈值覆盖回默认值。
        mvc.perform(patch("/api/settings").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
            .content("{\"scheduleValue\":5,\"scheduleUnit\":\"minutes\",\"restorePasses\":1}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.disableFailures").value(3));

        service.sync();
        UUID target=account().getId();
        for (var account : accounts.findAll()) {
            account.setMonitoring(account.getId().equals(target));
            if (account.getId().equals(target)) account.setDetectionModels("model-a\nmodel-b");
            accounts.save(account);
        }
        doReturn(new ProjectAdapter.Answer("wrong",1)).when(adapter).ask(eq("demo-good"),anyString(),anyString());
        assertThat(check().getFailedAccounts()).isEqualTo(1);
        assertThat(account().getFailStreak()).isEqualTo(1); // 两个模型答错只累计一轮。
        assertThat(account().getDisabledByGuard()).isFalse();
        assertThat(check().getFailedAccounts()).isEqualTo(1);
        assertThat(account().getFailStreak()).isEqualTo(2);
        assertThat(account().getDisabledByGuard()).isFalse();

        save(auth,1);
        assertThat(account().getFailStreak()).isEqualTo(2);
        assertThat(account().getDisabledByGuard()).isFalse(); // 保存设置不直接操作账号。
        assertThat(check().getFailedAccounts()).isEqualTo(1);
        assertThat(account().getDisabledByGuard()).isTrue();
        verify(adapter).setSchedulable("demo-good",false);

        doReturn(new ProjectAdapter.Answer("408",1)).when(adapter).ask(eq("demo-good"),anyString(),anyString());
        assertThat(check().getPassedAccounts()).isEqualTo(1);
        assertThat(account().getDisabledByGuard()).isFalse();
        assertThat(account().getFailStreak()).isZero();

        doReturn(new ProjectAdapter.Answer("wrong",1)).when(adapter).ask(eq("demo-good"),anyString(),anyString());
        doThrow(new AdapterException("HTTP 502")).when(adapter).ask(eq("demo-good"),eq("model-b"),anyString());
        assertThat(check().getErrorAccounts()).isEqualTo(1);
        assertThat(account().getDisabledByGuard()).isFalse();
        assertThat(account().getFailStreak()).isZero();
        doReturn(new ProjectAdapter.Answer("wrong",1)).when(adapter).ask(eq("demo-good"),eq("model-b"),anyString());
        assertThat(check().getFailedAccounts()).isEqualTo(1);
        assertThat(account().getFailStreak()).isEqualTo(1);
        assertThat(account().getDisabledByGuard()).isTrue();
        verify(adapter,times(2)).setSchedulable("demo-good",false);
    }

    private String body(int threshold) {
        return "{\"scheduleValue\":5,\"scheduleUnit\":\"minutes\",\"restorePasses\":1,\"disableFailures\":"+threshold+"}";
    }
    private void save(String auth,int threshold) throws Exception {
        mvc.perform(patch("/api/settings").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
            .content(body(threshold))).andExpect(status().isOk()).andExpect(jsonPath("$.disableFailures").value(threshold));
        mvc.perform(get("/api/settings").header("Authorization",auth))
            .andExpect(status().isOk()).andExpect(jsonPath("$.disableFailures").value(threshold));
        assertThat(settingRows.findById("disable_failures").orElseThrow().getValue()).isEqualTo(String.valueOf(threshold));
    }
    private ManagedAccount account() {
        return accounts.findByProjectCodeAndExternalAccountId("codex-proxy-rs","demo-good").orElseThrow();
    }
    private DetectionRun check() {
        settingRows.save(new AppSetting("next_run_at",OffsetDateTime.now().minusMinutes(1).toString(),OffsetDateTime.now()));
        var run=detection.startNow("SCHEDULED");
        await().atMost(Duration.ofSeconds(10)).until(() -> runs.findById(run.id()).orElseThrow().getStatus()!=RunStatus.RUNNING);
        await().atMost(Duration.ofSeconds(10)).ignoreException(org.springframework.web.server.ResponseStatusException.class)
            .until(() -> { try(var lease=lock.acquireBatch()) { lease.assertHeld(); return true; } });
        return runs.findById(run.id()).orElseThrow();
    }
}
