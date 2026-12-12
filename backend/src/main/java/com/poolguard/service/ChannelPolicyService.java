package com.poolguard.service;

import com.poolguard.adapter.ProjectAdapterRegistry;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.*;

@Service
public class ChannelPolicyService {
    private static final String GROUP = "new-api.channel-group";
    private static final String ENABLED = "new-api.channel-enabled";
    private final AppSettingRepository settings;
    private final ManagedAccountRepository accounts;
    private final ChannelSyncLogRepository logs;
    private final CheckPolicyRepository questions;
    private final ProjectAdapterRegistry adapters;
    private final OperationLock lock;
    private final TransactionTemplate transactions;
    private final AuditService audit;

    public ChannelPolicyService(AppSettingRepository settings, ManagedAccountRepository accounts,
            ChannelSyncLogRepository logs, CheckPolicyRepository questions, ProjectAdapterRegistry adapters,
            OperationLock lock, PlatformTransactionManager manager, AuditService audit) {
        this.settings = settings;
        this.accounts = accounts;
        this.logs = logs;
        this.questions = questions;
        this.adapters = adapters;
        this.lock = lock;
        this.transactions = new TransactionTemplate(manager);
        this.audit = audit;
    }

    public record Config(Boolean enabled, String group) {
        public String target() { return enabled == null ? null : enabled ? group : ""; }
    }
    public record Decision(String type, String reason) {
        public boolean included() { return type.equals("included"); }
    }
    public record Impact(int total, int included, int added, int removed) {}
    public enum ChannelMode { GROUP, FIRST, FIXED }
    public record ChannelRequest(@jakarta.validation.constraints.NotNull ChannelMode mode, String model) {}

    public Config current() {
        String group = settings.findById(GROUP).map(AppSetting::getValue).orElse("a");
        Boolean enabled = settings.findById(ENABLED).map(row -> Boolean.valueOf(row.getValue())).orElse(null);
        return new Config(enabled, group);
    }

    private Config validate(Config input) {
        if (input == null || input.enabled() == null || input.group() == null)
            throw new IllegalArgumentException("请设置管控开关和目标分组");
        String name = input.group().strip();
        if (name.isEmpty() || name.length() > 255 || name.contains(",") || name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("请输入一个有效的 New API 分组名");
        return new Config(input.enabled(), name);
    }

    public List<ManagedAccount> directory() {
        return accounts.findByProjectCode("new-api").stream().filter(ManagedAccount::getSourcePresent)
            .sorted(Comparator.comparingInt((ManagedAccount a) -> a.getExternalAccountId().length())
                .thenComparing(ManagedAccount::getExternalAccountId)).toList();
    }

    public boolean connected() {
        return adapters.enabledAdapters().stream().anyMatch(a -> a.projectCode().equals("new-api"));
    }

    public List<CheckPolicy> governing() {
        return questions.findByActiveTrueOrderBySortOrderAsc().stream().filter(q -> !q.isObserveOnly()).toList();
    }

    public Decision decide(ManagedAccount a, Config config, boolean connected, List<CheckPolicy> governing) {
        if (!connected) return new Decision("attention", "项目未接入");
        String target = config.target();
        if (Boolean.FALSE.equals(config.enabled())) return new Decision("skipped", "规则已关闭");
        if (a.getDisabledByGuard() && a.getGuardOperationId() == null) return new Decision("attention", "缺少隔离回执");
        boolean recovery = a.getGuardOperationId() != null;
        if (!a.getRemoteEnabled() && !recovery) return new Decision("skipped", "渠道已停用");
        String manual = a.getManualControlModel();
        if (target != null && !a.matchesChannelPolicy(target)) {
            if (recovery) return new Decision("attention", "已退出分组，需核对隔离");
            if (a.groupsFromUpstream().isEmpty()) return new Decision("attention", "缺少分组");
            return new Decision("skipped", "分组不匹配");
        }
        if (!a.getMonitoring() && !a.mayResumeFromDirectory(target)) {
            if ("CONFLICT".equals(a.getPauseCause())) return new Decision("attention", "管控冲突待确认");
            return new Decision("skipped", "MANUAL".equals(a.getPauseCause()) ? "人工暂停" : "监测已暂停");
        }
        var models = a.modelsToDetect(target);
        if (models.isEmpty()) {
            return new Decision("attention", manual != null && !manual.isEmpty() ? "指定模型已移除" : "缺少模型");
        }
        if (a.isObserveOnly()) return new Decision("skipped", "仅观察");
        if (models.stream().anyMatch(m -> PolicySelection.forModel(governing, "new-api", m).isEmpty()))
            return new Decision("attention", "无适用正式题目");
        if (recovery) return new Decision("included", manual == null ? "隔离复检" : "手动指定 · 隔离复检");
        if (manual != null) return new Decision("included", "手动指定");
        return new Decision("included", target == null ? "手动配置" : "命中 " + target + " 分组");
    }

    @Transactional(readOnly = true)
    public Impact preview(Config input) {
        Config next = validate(input);
        Config before = current();
        var rows = directory();
        var checks = governing();
        boolean connected = connected();
        int included = 0, added = 0, removed = 0;
        for (var a : rows) {
            boolean old = decide(a, before, connected, checks).included();
            boolean active = decide(a, next, connected, checks).included();
            if (active) included++;
            if (active && !old) added++;
            if (!active && old) removed++;
        }
        return new Impact(rows.size(), included, added, removed);
    }

    public Config save(Config input) {
        var next = validate(input);
        try (var batch = lock.acquireBatch(); var global = lock.acquire()) {
            transactions.executeWithoutResult(tx -> {
                var now = OffsetDateTime.now();
                settings.save(new AppSetting(GROUP, next.group(), now));
                settings.save(new AppSetting(ENABLED, next.enabled().toString(), now));
                for (var a : directory()) {
                    apply(a, next.target(), a.modelsToDetect());
                }
                audit.record("CHANNEL_POLICY", "new-api", "目标分组 " + next.group() + "，启用 " + next.enabled());
                global.assertHeld();
                batch.assertHeld();
            });
        }
        return next;
    }

    public void saveChannel(UUID id, ChannelRequest request) {
        try (var batch = lock.acquireBatch(); var global = lock.acquire()) {
            transactions.executeWithoutResult(tx -> {
                var account = accounts.findById(id)
                    .filter(a -> "new-api".equals(a.getProjectCode()) && a.getSourcePresent())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "New API 渠道不在目录中"));
                var upstream = account.modelsFromUpstream();
                String model = switch (request.mode()) {
                    case GROUP -> null;
                    case FIRST -> "";
                    case FIXED -> request.model();
                };
                if (request.mode() == ChannelMode.FIXED && (model == null || !upstream.contains(model)))
                    throw new IllegalArgumentException("请选择渠道当前提供的模型");
                if (request.mode() == ChannelMode.FIRST && upstream.isEmpty())
                    throw new IllegalArgumentException("渠道暂无模型，请同步目录后重试");
                if (Objects.equals(model, account.getManualControlModel())) return;

                var oldModels = account.modelsToDetect();
                account.setManualControlModel(model);
                apply(account, current().target(), oldModels, true);
                audit.record("CHANNEL_CONTROL_MODE", id.toString(), switch (request.mode()) {
                    case GROUP -> "恢复跟随项目分组";
                    case FIRST -> "手动纳入，使用首个模型";
                    case FIXED -> "手动纳入，固定模型 " + model;
                });
                global.assertHeld();
                batch.assertHeld();
            });
        }
    }

    public static void apply(ManagedAccount account, String target, List<String> oldModels) {
        apply(account, target, oldModels, false);
    }

    private static void apply(ManagedAccount account, String target, List<String> oldModels, boolean changedOverride) {
        boolean resume = account.mayResumeFromDirectory(target);
        boolean changedGroup = account.getManualControlModel() == null && !Objects.equals(account.getChannelTarget(), target);
        account.setChannelTarget(target);
        if (resume) {
            account.setMonitoring(true);
            account.setPauseCause(null);
            if (Objects.equals(account.getLastFailureReason(), account.getPauseReason())) account.setLastFailureReason(null);
            account.setPauseReason(null);
        }
        if (!resume && !changedGroup && !changedOverride && oldModels.equals(account.modelsToDetect())) return;
        account.setPassStreak(0);
        account.setFailStreak(0);
        account.setEvaluationFingerprint(null);
        account.setControlEpoch(account.getControlEpoch() + 1);
        account.setLastValidCheckAt(null);
        account.setLastQualityAt(null);
        account.setNextCheckAt(null);
        if (account.getRemoteEnabled() && account.getMonitoring() && account.getGuardOperationId() == null) {
            account.setStatus(AccountStatus.UNTESTED);
            account.setLastFailureReason(null);
            account.setLastOutcome(null);
            account.setConsecutiveErrors(0);
        }
    }

    public Optional<ChannelSyncLog> latest() { return logs.findFirstByOrderBySyncedAtDesc(); }
    public List<ChannelSyncLog> history() { return logs.findTop20ByOrderBySyncedAtDesc(); }

    @Transactional
    public void log(boolean success, String summary, List<String> changes) {
        var now = OffsetDateTime.now();
        logs.save(new ChannelSyncLog(UUID.randomUUID(), now, success, summary, String.join("\n", changes)));
        logs.deleteBySyncedAtBefore(now.minusDays(30));
    }
}
