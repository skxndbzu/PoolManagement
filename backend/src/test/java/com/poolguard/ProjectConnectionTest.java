package com.poolguard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.model.AppSetting;
import com.poolguard.repository.AppSettingRepository;
import com.poolguard.service.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import java.nio.file.*;
import java.net.InetSocketAddress;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:connections;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@ActiveProfiles("demo")
@AutoConfigureMockMvc
class ProjectConnectionTest {
    static final Path key;
    static { try {key=Files.createTempDirectory("poolguard-connection-test").resolve("key");} catch(Exception e){throw new RuntimeException(e);} }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {r.add("poolguard.credentials.key-file",key::toString);}
    @Autowired ProjectConnectionService service;
    @Autowired AppSettingRepository settings;
    @Autowired TokenService tokens;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @Autowired OperationLock lock;
    @Test void encryptedStorageLiveReloadPermissionsAndSafeConnectionTest() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var received=new ArrayList<String>();
        server.createContext("/api/channel/",e->{
            received.add(e.getRequestHeaders().getFirst("Authorization"));
            String path=e.getRequestURI().getPath();
            byte[] response=(path.endsWith("probe")||path.endsWith("control")?"{\"success\":false}":"{\"success\":true,\"data\":{\"items\":[],\"total\":0,\"page\":1,\"page_size\":100}}").getBytes();
            e.getResponseHeaders().set("Content-Type","application/json");
            e.sendResponseHeaders(path.endsWith("probe")||path.endsWith("control")?400:200,response.length);
            e.getResponseBody().write(response);e.close();
        });server.start();
        try {
            String path="/api/project-connections/new-api",auth="Bearer "+tokens.issue("admin");
            String url="http://127.0.0.1:"+server.getAddress().getPort();
            String secret="nap_test-credential-only";
            var body=new HashMap<String,Object>(Map.of("baseUrl",url,"token",secret,"endpointType","auto","enabled",true));
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(put(path).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isUnauthorized());
            mvc.perform(post(path+"/test").contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isUnauthorized());
            mvc.perform(post(path+"/test").header("Authorization",auth).contentType("application/json").content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andExpect(jsonPath("success").value(true));
            assertThat(settings.existsById("connection.new-api")).isFalse();
            mvc.perform(put(path).header("Authorization",auth).contentType("application/json").content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andExpect(jsonPath("credentialConfigured").value(true)).andExpect(jsonPath("token").doesNotExist())
                .andExpect(jsonPath("model").doesNotExist());
            String stored=settings.findById("connection.new-api").orElseThrow().getValue();
            assertThat(stored).doesNotContain(secret).contains("v1:");
            assertThat(Files.readAllBytes(key)).hasSize(32);
            // Existing encrypted settings may still contain the removed project-wide model.
            var legacy=settings.findById("connection.new-api").orElseThrow();
            var legacyJson=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(legacy.getValue());
            legacyJson.put("model","obsolete-global-model");legacy.setValue(mapper.writeValueAsString(legacyJson));settings.save(legacy);
            mvc.perform(get(path).header("Authorization",auth)).andExpect(status().isOk()).andExpect(jsonPath("model").doesNotExist());
            assertThat(service.adapter().listAccounts()).isEmpty();
            body.put("token","");body.put("model","gpt-6.1-sol");
            mvc.perform(put(path).header("Authorization",auth).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isOk());
            service.adapter().listAccounts();
            assertThat(received).containsOnly("Bearer "+secret);
            try(var lease=lock.acquireBatch()) {
                mvc.perform(put(path).header("Authorization",auth).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isConflict());
            }
            body.put("baseUrl","https://different.example");
            mvc.perform(post(path+"/test").header("Authorization",auth).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
            body.put("baseUrl","http://10.attacker.example");
            mvc.perform(put(path).header("Authorization",auth).contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
            var row=settings.findById("connection.new-api").orElseThrow();
            row.setValue(row.getValue().replace("v1:","v2:"));settings.save(row);
            assertThatThrownBy(service::adapter).hasMessageContaining("无法解密").hasMessageNotContaining(secret);
        } finally {server.stop(0);settings.deleteById("connection.new-api");Files.deleteIfExists(key);Files.deleteIfExists(key.getParent());}
    }
}
