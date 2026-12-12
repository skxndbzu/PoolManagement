package com.poolguard.controller;

import com.poolguard.dto.AccountDtos;
import com.poolguard.dto.RunDtos;
import com.poolguard.service.AccountService;
import com.poolguard.service.DetectionService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/accounts")
public class AccountController {
    private final AccountService accountService;
    private final DetectionService detectionService;

    public AccountController(AccountService accountService, DetectionService detectionService) {
        this.accountService = accountService;
        this.detectionService = detectionService;
    }

    @GetMapping
    public Map<String, Object> list(
        @RequestParam(required = false) String project,
        @RequestParam(required = false) String search
    ) {
        List<AccountDtos.AccountResponse> accounts = accountService.search(project, search);
        return Map.of("items", accounts, "total", accounts.size(), "summary", accountService.summary());
    }

    @PostMapping("/{id}/actions")
    public Object action(@PathVariable UUID id, @Valid @RequestBody AccountDtos.AccountActionRequest request) {
        if ("retest".equals(request.action())) return detectionService.startOne(id, request.model(),Boolean.TRUE.equals(request.applyControl()));
        return accountService.action(id, request);
    }
    @GetMapping("/page") public Object page(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,
            @RequestParam(defaultValue="") String project,@RequestParam(defaultValue="") String search,@RequestParam(defaultValue="all") String status,@RequestParam(defaultValue="status") String sort) {
        return accountService.page(page,pageSize,project,search,status,sort);
    }
    @GetMapping("/catalog") public Object catalog() {return accountService.catalog();}
    @GetMapping("/plan") public Object plan() {return accountService.plan();}

    @PutMapping("/{id}/models")
    public AccountDtos.AccountResponse models(@PathVariable UUID id, @Valid @RequestBody AccountDtos.DetectionModelsRequest request) {
        return accountService.updateModels(id, request);
    }

    @PutMapping("/{id}/access-type")
    public AccountDtos.AccountResponse accessType(@PathVariable UUID id, @Valid @RequestBody AccountDtos.AccessTypeRequest request) {
        return accountService.updateAccessType(id, request);
    }

    @PostMapping("/{id}/models/sync")
    public AccountDtos.AccountResponse syncModels(@PathVariable UUID id) {
        return accountService.syncModels(id);
    }

    @PostMapping("/sync")
    public Object sync() { return accountService.sync(); }

    @PostMapping("/check")
    public RunDtos.RunResponse check() {
        return detectionService.startNow("MANUAL");
    }
}
