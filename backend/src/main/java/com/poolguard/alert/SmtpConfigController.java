package com.poolguard.alert;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/settings/smtp")
public class SmtpConfigController {
    private final SmtpConfigService service;
    public SmtpConfigController(SmtpConfigService service) { this.service=service; }
    @GetMapping public SmtpConfigService.View view() { return service.view(); }
    @PutMapping public SmtpConfigService.View save(@RequestBody SmtpConfigService.Request request) { return service.save(request); }
}
