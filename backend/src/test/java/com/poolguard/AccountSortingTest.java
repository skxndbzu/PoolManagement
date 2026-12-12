package com.poolguard;

import com.poolguard.model.AccountStatus;
import com.poolguard.model.ManagedAccount;
import com.poolguard.repository.ManagedAccountRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:account-sorting;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@ActiveProfiles("demo")
@AutoConfigureMockMvc
@Transactional
class AccountSortingTest {
    @Autowired ManagedAccountRepository accounts;
    @Autowired MockMvc mvc;
    @Autowired com.poolguard.repository.DetectionRunRepository runs;

    @Test void overviewUsesEntireDirectoryAndKeepsScheduledRunsSeparate() throws Exception {
        for (int i = 0; i < 23; i++) add("channel-" + i, true, true, false);
        add("paused", true, false, false);
        var paused = accounts.findByProjectCodeAndExternalAccountId("new-api", "paused").orElseThrow();
        paused.setLastFailureReason("暂停原因");
        add("removed", false, false, false);
        accounts.findByProjectCodeAndExternalAccountId("new-api", "removed").orElseThrow().setSourcePresent(false);
        var now = java.time.OffsetDateTime.now();
        for (int i = 0; i <= 20; i++) {
            runs.save(com.poolguard.model.DetectionRun.builder().id(java.util.UUID.randomUUID())
                .triggerType(i == 20 ? "SCHEDULED" : "RETEST").startedAt(now.minusMinutes(i))
                .status(com.poolguard.model.RunStatus.SUCCEEDED).totalAccounts(1).passedAccounts(1).failedAccounts(0).build());
        }
        mvc.perform(get("/api/overview").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.projects[?(@.project == 'new-api')].total").value(24))
            .andExpect(jsonPath("$.projects[?(@.project == 'new-api')].paused").value(1))
            .andExpect(jsonPath("$.projects[?(@.project == 'new-api')].attention").value(24))
            .andExpect(jsonPath("$.priority[0].externalId").value("paused"))
            .andExpect(jsonPath("$.scheduled[0].triggerType").value("SCHEDULED"))
            .andExpect(jsonPath("$.latestRun.triggerType").value("RETEST"));
        mvc.perform(get("/api/accounts/page").with(user("admin")).param("project","new-api")
                .param("status","attention").param("pageSize","2"))
            .andExpect(jsonPath("$.total").value(24));
    }

    @Test void defaultSortOrdersOperatingStatesAcrossPagesAndAfterFiltering() throws Exception {
        add("a-stopped",false,false,false);
        add("b-isolated",false,true,true);
        add("c-paused",true,false,false);
        add("e-enabled",true,true,false);
        add("d-observing",true,true,false);
        mvc.perform(get("/api/accounts/page").with(user("admin"))
                .param("project","new-api").param("pageSize","2"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(5))
            .andExpect(jsonPath("$.items[0].externalId").value("e-enabled"))
            .andExpect(jsonPath("$.items[1].externalId").value("d-observing"));
        mvc.perform(get("/api/accounts/page").with(user("admin"))
                .param("project","new-api").param("pageSize","2").param("page","2"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].externalId").value("c-paused"))
            .andExpect(jsonPath("$.items[1].externalId").value("b-isolated"));
        mvc.perform(get("/api/accounts/page").with(user("admin"))
                .param("project","new-api").param("pageSize","2").param("page","3"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].externalId").value("a-stopped"));
        mvc.perform(get("/api/accounts/page").with(user("admin"))
                .param("project","new-api").param("status","paused").param("sort","status"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items[0].externalId").value("c-paused"))
            .andExpect(jsonPath("$.items[1].externalId").value("a-stopped"));
        mvc.perform(get("/api/accounts/page").with(user("admin"))
                .param("project","new-api").param("sort","name"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].externalId").value("a-stopped"));
    }

    @Test void isolationAndManualStopStayInSeparateVisibleStateGroups() throws Exception {
        add("a-manual-paused",false,false,false);
        add("b-manual-monitored",false,true,false);
        add("c-isolated-paused",false,false,true);
        add("d-isolated-monitored",false,true,true);
        mvc.perform(get("/api/accounts/page").with(user("admin"))
                .param("project","new-api").param("sort","status"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].externalId").value("d-isolated-monitored"))
            .andExpect(jsonPath("$.items[1].externalId").value("c-isolated-paused"))
            .andExpect(jsonPath("$.items[2].externalId").value("b-manual-monitored"))
            .andExpect(jsonPath("$.items[3].externalId").value("a-manual-paused"));
    }

    @Test void accessTypePersistsIsSearchableAndDoesNotChangeOperatingState() throws Exception {
        add("tag-channel",false,false,false);
        var account=accounts.findByProjectCodeAndExternalAccountId("new-api","tag-channel").orElseThrow();
        String url="/api/accounts/"+account.getId()+"/access-type";
        mvc.perform(put(url).contentType("application/json").content("{\"accessType\":\"gemini\"}"))
            .andExpect(status().isUnauthorized());
        mvc.perform(put(url).with(user("admin")).contentType("application/json").content("{\"accessType\":\"gemini\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.accessType").value("gemini"))
            .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.monitoring").value(false));
        mvc.perform(get("/api/accounts/page").with(user("admin")).param("search","gemini"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].accessType").value("gemini"));
        mvc.perform(put(url).with(user("admin")).contentType("application/json").content("{\"accessType\":\"invalid\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(put(url).with(user("admin")).contentType("application/json").content("{\"accessType\":\"\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.accessType").doesNotExist());
        mvc.perform(get("/api/accounts/page").with(user("admin")).param("search","gemini"))
            .andExpect(jsonPath("$.total").value(0));
    }

    private void add(String name,boolean enabled,boolean monitoring,boolean isolated) {
        accounts.save(ManagedAccount.builder().id(java.util.UUID.randomUUID())
            .externalAccountId(name).emailMasked(name).projectCode("new-api").model("test")
            .status(enabled?AccountStatus.UNTESTED:AccountStatus.DISABLED)
            .remoteEnabled(enabled).monitoring(monitoring).disabledByGuard(isolated)
            .observeOnly(name.equals("d-observing")).build());
    }
}
