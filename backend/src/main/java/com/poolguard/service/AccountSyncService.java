package com.poolguard.service;

import com.poolguard.adapter.*;
import com.poolguard.model.*;
import com.poolguard.repository.ManagedAccountRepository;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
public class AccountSyncService {
    private final ProjectAdapterRegistry adapters;
    private final ManagedAccountRepository accounts;
    private final OperationLock lock;
    public AccountSyncService(ProjectAdapterRegistry adapters, ManagedAccountRepository accounts,OperationLock lock) {
        this.lock=lock;this.adapters = adapters; this.accounts = accounts;
    }
    public record Report(String project, int accounts, boolean success, String message) {}
    public List<Report> sync(OperationLock.Lease lease) {return sync(lease,null);}
    public List<Report> sync(OperationLock.Lease lease,String project) {
        var reports = new ArrayList<Report>();
        for (var adapter : adapters.enabledAdapters()) {
            if(project!=null && !project.equals(adapter.projectCode())) continue;
            var epochs=new java.util.HashMap<String,Long>();
            for(var a:accounts.findByProjectCode(adapter.projectCode())) epochs.put(a.getExternalAccountId(),a.getControlEpoch());
            try {
                // 完整拉取成功后才标记目录中消失的账号。
                var external = adapter.listAccounts();
                lease.assertHeld();
                var seen = new HashSet<String>();
                for (var item : external) {
                    seen.add(item.id());
                    var account = accounts.findByProjectCodeAndExternalAccountId(adapter.projectCode(), item.id())
                        .orElseGet(() -> ManagedAccount.builder().id(UUID.randomUUID()).projectCode(adapter.projectCode())
                            .externalAccountId(item.id()).status(item.schedulable() ? AccountStatus.UNTESTED : AccountStatus.DISABLED)
                            .monitoring(item.schedulable() || "new-api".equals(adapter.projectCode()) && Integer.valueOf(3).equals(item.upstreamStatus())).checkCount(0).score(0).build());
                    try(var accountLease=lock.acquireAccount(account.getId())) {
                    account=accounts.findById(account.getId()).orElse(account);
                    if(epochs.containsKey(item.id()) && epochs.get(item.id())!=account.getControlEpoch()) continue;
                    account.setEmailMasked(item.email());
                    account.setModel(item.model());
                    if (item.availableModels() != null) {
                        account.setUpstreamModels(String.join("\n", item.availableModels()));
                        account.setModelsSyncedAt(java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC));
                    }
                    account.setRemoteEnabled(item.schedulable());
                    account.setUpstreamStatus(item.upstreamStatus());
                    account.setSourcePresent(true);
                    // Preserve explicit pauses and isolation ownership. Only our own automatic
                    // upstream pause may resume when New API enables the channel again.
                    if (!account.getDisabledByGuard() && account.getGuardOperationId() == null) {
                        if (item.schedulable() && "UPSTREAM_AUTO".equals(account.getPauseCause())) {
                            if (Objects.equals(account.getLastFailureReason(),account.getPauseReason())) account.setLastFailureReason(null);
                            account.setMonitoring(true); account.setPauseCause(null); account.setPauseReason(null);
                            account.setStatus(AccountStatus.UNTESTED); account.setPassStreak(0); account.setFailStreak(0);
                            account.setControlEpoch(account.getControlEpoch()+1);
                        } else if (!item.schedulable() && (account.getMonitoring() || account.getPauseCause()==null || "UPSTREAM_AUTO".equals(account.getPauseCause()))) {
                            boolean auto="new-api".equals(adapter.projectCode()) && Integer.valueOf(3).equals(item.upstreamStatus());
                            // A previously paused account without a recorded cause is not consent to resume.
                            boolean canResume=auto && (account.getMonitoring() || "UPSTREAM_AUTO".equals(account.getPauseCause()));
                            account.setPauseCause(canResume?"UPSTREAM_AUTO":"UPSTREAM_MANUAL");
                            account.setPauseReason(canResume?"New API 自动停用，等待上游恢复后自动继续监测":"上游已停用；重新启用后请按需恢复监测");
                            account.setMonitoring(false); account.setStatus(AccountStatus.DISABLED); account.setNextCheckAt(null);
                        }
                    }
                    accounts.save(account);
                    } catch(org.springframework.web.server.ResponseStatusException busy) {if(busy.getStatusCode().value()!=409) throw busy;}
                }
                for (var account : accounts.findByProjectCode(adapter.projectCode())) {
                    if (!seen.contains(account.getExternalAccountId())) {
                        try(var accountLease=lock.acquireAccount(account.getId())) {
                            var fresh=accounts.findById(account.getId()).orElseThrow();
                            if(epochs.getOrDefault(fresh.getExternalAccountId(),-1L)==fresh.getControlEpoch()) {fresh.setSourcePresent(false);fresh.setControlEpoch(fresh.getControlEpoch()+1);accounts.save(fresh);}
                        } catch(org.springframework.web.server.ResponseStatusException busy) {if(busy.getStatusCode().value()!=409) throw busy;}
                    }
                }
                reports.add(new Report(adapter.projectCode(), external.size(), true, adapter.capability()));
            } catch (AdapterException e) { reports.add(new Report(adapter.projectCode(), 0, false, e.getMessage())); }
        }
        return reports;
    }
}
