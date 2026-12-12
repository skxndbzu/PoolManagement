package com.poolguard.controller;

import com.poolguard.dto.AccountDtos;
import com.poolguard.service.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@RestController
@RequestMapping("/api/project-connections/new-api/channels")
public class ChannelPolicyController {
    private final ChannelPolicyService policy;
    private final AccountService accounts;
    private final AccountSyncService sync;
    private final OperationLock lock;
    private final SettingsService settings;

    public ChannelPolicyController(ChannelPolicyService policy, AccountService accounts, AccountSyncService sync,
                                   OperationLock lock, SettingsService settings) {
        this.policy = policy;
        this.accounts = accounts;
        this.sync = sync;
        this.lock = lock;
        this.settings = settings;
    }

    public record Row(AccountDtos.AccountResponse account, ChannelPolicyService.Decision decision) {}

    @GetMapping
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Object directory() {
        var config = policy.current();
        var questions = policy.governing();
        boolean connected = policy.connected();
        var cutoff = settings.freshSince();
        var rows = policy.directory().stream().map(a -> new Row(accounts.toResponse(a, cutoff),
            policy.decide(a, config, connected, questions))).toList();
        return Map.of("config", config, "rows", rows, "connected", connected,
            "schedulerEnabled", settings.schedulerEnabled(), "nextSync", sync.nextChannelSync(),
            "serverTime", java.time.OffsetDateTime.now(), "latest", policy.latest());
    }

    @GetMapping("/history")
    public Object history() { return policy.history(); }

    @PostMapping("/preview")
    public Object preview(@RequestBody ChannelPolicyService.Config config) { return policy.preview(config); }

    @PutMapping("/policy")
    public Object save(@RequestBody ChannelPolicyService.Config config) { return policy.save(config); }

    @PutMapping("/{id}/control")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void saveChannel(@PathVariable UUID id, @jakarta.validation.Valid @RequestBody ChannelPolicyService.ChannelRequest request) {
        policy.saveChannel(id, request);
    }

    @PostMapping("/sync")
    public Object refresh() {
        try (var batch = lock.acquireBatch(); var global = lock.acquire()) {
            return sync.sync(global, "new-api").stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("请先启用 New API 接入并配置令牌"));
        }
    }
}
