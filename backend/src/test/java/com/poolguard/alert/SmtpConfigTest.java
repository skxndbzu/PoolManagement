package com.poolguard.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.repository.AppSettingRepository;
import com.poolguard.service.SmtpCredentialCipher;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:smtp-config;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@ActiveProfiles("demo") @AutoConfigureMockMvc
class SmtpConfigTest {
    static final Path key;
    static {try {key=Files.createTempDirectory("poolguard-smtp-test").resolve("smtp.key");}catch(Exception e){throw new RuntimeException(e);}}
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {r.add("poolguard.credentials.smtp-key-file",key::toString);}
    @Autowired SmtpConfigService service;
    @Autowired NotificationSender sender;
    @Autowired NotificationProperties defaults;
    @Autowired AppSettingRepository settings;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @BeforeEach void reset() {settings.deleteById("notification.smtp");defaults.setSmtp(new NotificationProperties.Smtp());}
    @AfterAll static void cleanup() throws Exception {Files.deleteIfExists(key);Files.deleteIfExists(key.getParent());}
    Map<String,Object> input() {
        return new HashMap<>(Map.of("enabled",true,"host","smtp.example.test","port",587,"username","sender@example.test",
            "password","test-smtp-secret","from","sender@example.test","security","STARTTLS","forceLogin",true));
    }
    @Test void apiPersistsEncryptedCredentialsKeepsBlankPasswordAndRejectsCredentialForwarding() throws Exception {
        String path="/api/settings/smtp";var body=input();
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(put(path).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isUnauthorized());
        mvc.perform(put(path).with(user("admin")).contentType("application/json").content(mapper.writeValueAsBytes(body)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.credentialConfigured").value(true)).andExpect(jsonPath("$.password").doesNotExist());
        assertThat(settings.findById("notification.smtp").orElseThrow().getValue()).doesNotContain("test-smtp-secret").contains("v1:");
        assertThat(sender.emailReady()).isTrue();
        body.put("password","");body.put("from","updated@example.test");
        mvc.perform(put(path).with(user("admin")).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isOk());
        var reloaded=new SmtpConfigService(settings,defaults,mapper,new SmtpCredentialCipher(key.toString()));
        assertThat(reloaded.effective().getPassword()).isEqualTo("test-smtp-secret");
        assertThat(reloaded.effective().getFrom()).isEqualTo("updated@example.test");
        body.put("host","different.example.test");
        mvc.perform(put(path).with(user("admin")).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        assertThat(service.view().host()).isEqualTo("smtp.example.test");
        body.put("enabled",false);body.put("clearPassword",true);
        mvc.perform(put(path).with(user("admin")).contentType("application/json").content(mapper.writeValueAsBytes(body)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.credentialConfigured").value(false));
        assertThat(sender.emailReady()).isFalse();assertThat(service.effective().getPassword()).isEmpty();
    }
    @Test void defaultPasswordIsPreservedWithoutBeingReturnedAndValidationRejectsUnsafeInput() throws Exception {
        defaults.getSmtp().setHost("smtp.example.test");defaults.getSmtp().setUsername("sender@example.test");defaults.getSmtp().setPassword("server-secret");
        mvc.perform(get("/api/settings/smtp").with(user("admin"))).andExpect(jsonPath("$.source").value("SERVER"))
            .andExpect(jsonPath("$.credentialConfigured").value(true)).andExpect(jsonPath("$.password").doesNotExist());
        var body=input();body.put("password","");
        mvc.perform(put("/api/settings/smtp").with(user("admin")).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isOk());
        assertThat(service.effective().getPassword()).isEqualTo("server-secret");
        body.put("password","new-secret");body.put("security","NONE");
        mvc.perform(put("/api/settings/smtp").with(user("admin")).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        body.put("security","SSL");body.put("host","smtp.example.test\r\ninjection");
        mvc.perform(put("/api/settings/smtp").with(user("admin")).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
    }
    @Test void savedSettingsImmediatelyDriveRealSmtpTransport() throws Exception {
        try(var smtp=new AlertLifecycleTest.FakeSmtp()) {
            service.save(new SmtpConfigService.Request(true,"127.0.0.1",smtp.port(),"","",true,"sender@example.test","NONE",false));
            var delivery=new AlertModels.Delivery();delivery.setId(UUID.randomUUID());delivery.setChannel("EMAIL");
            delivery.setRecipient("receiver@example.test");delivery.setSubject("SMTP online configuration test");delivery.setBody("local test");
            sender.send(delivery);
            assertThat(smtp.messages.poll(3,TimeUnit.SECONDS)).contains("SMTP online configuration test");
            service.save(new SmtpConfigService.Request(false,"127.0.0.1",smtp.port(),"","",false,"sender@example.test","NONE",false));
            assertThatThrownBy(()->sender.send(delivery)).hasMessageContaining("SMTP 尚未完整配置");
        }
    }
}
