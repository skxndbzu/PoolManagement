package com.poolguard.service;

import com.poolguard.adapter.*;
import com.poolguard.model.*;
import com.poolguard.repository.ManagedAccountRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.*;

@Service
public class AccountSyncService {
    private final ProjectAdapterRegistry adapters;
    private final ManagedAccountRepository accounts;
    private final ChannelPolicyService policy;
    private final TransactionTemplate transactions;

    public AccountSyncService(ProjectAdapterRegistry adapters, ManagedAccountRepository accounts,
                              ChannelPolicyService policy, PlatformTransactionManager manager) {
        this.adapters = adapters;
        this.accounts = accounts;
        this.policy = policy;
        this.transactions = new TransactionTemplate(manager);
    }

    public record Report(String project, int accounts, boolean success, String message) {}

    public OffsetDateTime nextChannelSync() {
        return policy.latest().map(entry -> entry.getSyncedAt().plusMinutes(5)).orElseGet(OffsetDateTime::now);
    }

    public List<Report> sync(OperationLock.Lease lease) { return sync(lease, null); }

    // Callers hold both the batch and directory leases. Fetch all pages before opening
    // the transaction so readers see either the old scope or the complete new one.
    public List<Report> sync(OperationLock.Lease lease, String project) {
        var reports = new ArrayList<Report>();
        for (var adapter : adapters.enabledAdapters()) {
            String code = adapter.projectCode();
            if (project != null && !project.equals(code)) continue;
            try {
                var external = adapter.listAccounts();
                lease.assertHeld();
                transactions.executeWithoutResult(tx -> {
                    updateDirectory(adapter, external);
                    lease.assertHeld();
                });
                reports.add(new Report(code, external.size(), true, adapter.capability()));
            } catch (AdapterException e) {
                if ("new-api".equals(code)) policy.log(false, e.getMessage(), List.of());
                reports.add(new Report(code, 0, false, e.getMessage()));
            }
        }
        return reports;
    }

    private void updateDirectory(ProjectAdapter adapter, List<ProjectAdapter.ExternalAccount> external) {
        String code = adapter.projectCode();
        var previous = new HashMap<String, ManagedAccount>();
        for (var account : accounts.findByProjectCode(code)) previous.put(account.getExternalAccountId(), account);
        boolean newApi = "new-api".equals(code);
        String target = newApi ? policy.current().target() : null;
        var changes = new ArrayList<String>();
        for (var item : external) {
            var account = previous.remove(item.id());
            if (account == null) {
                account = ManagedAccount.builder().id(UUID.randomUUID()).projectCode(code)
                    .externalAccountId(item.id()).status(item.schedulable() ? AccountStatus.UNTESTED : AccountStatus.DISABLED)
                    .monitoring(item.schedulable() || newApi && Integer.valueOf(3).equals(item.upstreamStatus()))
                    .checkCount(0).score(0).sourcePresent(false).build();
            }
            var oldModels = newApi ? account.modelsToDetect() : List.<String>of();
            if (newApi) recordChanges(changes, account, item);
            account.setEmailMasked(item.email());
            account.setModel(item.model());
            if (item.availableModels() != null) {
                account.setUpstreamModels(String.join("\n", item.availableModels()));
                account.setModelsSyncedAt(java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC));
            }
            account.setRemoteEnabled(item.schedulable());
            account.setUpstreamStatus(item.upstreamStatus());
            account.setSourcePresent(true);
            if (!account.getDisabledByGuard() && account.getGuardOperationId() == null) {
                if (item.schedulable() && ("UPSTREAM_AUTO".equals(account.getPauseCause())
                        || "new-api".equals(adapter.projectCode()) && "CONFLICT".equals(account.getPauseCause()))) {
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
            if (newApi) {
                account.setUpstreamGroups(item.groups());
                ChannelPolicyService.apply(account, target, oldModels);
            }
            accounts.save(account);
        }
        for (var removed : previous.values()) {
            if (!removed.getSourcePresent()) continue;
            removed.setSourcePresent(false);
            removed.setControlEpoch(removed.getControlEpoch() + 1);
            removed.setEvaluationFingerprint(null);
            accounts.save(removed);
            changes.add("#" + removed.getExternalAccountId() + " 已移出目录");
        }
        if (newApi) policy.log(true, "共 " + external.size() + " 条渠道，" + changes.size() + " 条变化", changes);
    }

    private void recordChanges(List<String> changes, ManagedAccount account, ProjectAdapter.ExternalAccount item) {
        String prefix = "#" + item.id() + " ";
        if (!account.getSourcePresent()) {
            changes.add(prefix + "新增渠道");
            return;
        }
        var details = new ArrayList<String>();
        if (!Objects.equals(account.getUpstreamStatus(), item.upstreamStatus()))
            details.add(item.schedulable() ? "已启用" : "已停用");
        if (!Objects.equals(account.getUpstreamGroups(), item.groups()))
            details.add("分组更新为 " + Objects.toString(item.groups(), "无"));
        String old = account.modelsFromUpstream().stream().findFirst().orElse("无");
        String next = item.availableModels() == null ? old : item.availableModels().stream().findFirst().orElse("无");
        if (!old.equals(next)) details.add("首模型 " + old + " → " + next);
        if (!details.isEmpty()) changes.add(prefix + String.join("，", details));
    }
}
