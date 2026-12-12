package com.poolguard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.adapter.NewApiAdapter;
import com.poolguard.adapter.ProjectAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in cross-process check against the local New API test fixture. */
@EnabledIfEnvironmentVariable(named="POOLGUARD_INTEGRATION_FILE", matches=".+")
class NewApiLocalIntegrationTest {
    @Test void actualGoServerSupportsProbeAndControl() throws Exception {
        var marker = Path.of(System.getenv("POOLGUARD_INTEGRATION_FILE"));
        var mapper = new ObjectMapper();
        var config = mapper.readTree(Files.readString(marker));
        var adapter = new NewApiAdapter(mapper,config.path("url").asText(),"nap_poolguard-local-test",true,"auto");
        String id = config.path("channelId").asText();
        assertThat(adapter.listAccounts()).anyMatch(a -> a.id().equals(id));
        assertThat(adapter.refreshModels(id)).contains("gpt-4o-mini");
        var answer = adapter.ask(id,"gpt-4o-mini","2+2?");
        assertThat(answer.text()).isEqualTo("4");
        adapter.isolate(id,"java-integration-cycle",answer.controlVersion());
        assertThat(adapter.isolationState(id,"java-integration-cycle")).isEqualTo(ProjectAdapter.IsolationState.ISOLATED);
        assertThat(adapter.ask(id,"gpt-4o-mini","2+2?").text()).isEqualTo("4");
        adapter.restoreIsolation(id,"java-integration-cycle");
        assertThat(adapter.isolationState(id,"java-integration-cycle")).isEqualTo(ProjectAdapter.IsolationState.RESTORED);
        if (config.path("liveChannelId").asInt() > 0) {
            var live = new NewApiAdapter(mapper,config.path("url").asText(),"nap_poolguard-local-test",true,"openai-response");
            var result = live.ask(config.path("liveChannelId").asText(),"gpt-6-sol","What is 2+2? Reply with only the number.");
            assertThat(result.text().strip()).isEqualTo("4");
            System.out.println("Authorized live upstream probe passed (gpt-6-sol, Responses).");
        }
        Files.writeString(Path.of(marker+".done"),"passed");
    }
}
