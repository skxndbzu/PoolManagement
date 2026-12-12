package com.poolguard.controller;

import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
public class IntegrationStandardController {
    private final String markdown;

    public IntegrationStandardController() throws IOException {
        markdown = new ClassPathResource("docs/project-control-protocol.md").getContentAsString(StandardCharsets.UTF_8);
    }

    @GetMapping("/api/integration-standard")
    public Map<String, String> get() {
        return Map.of("filename", "poolguard-integration-standard-v1.md", "markdown", markdown);
    }
}
