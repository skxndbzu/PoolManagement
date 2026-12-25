package com.poolguard.finance;

import com.poolguard.service.AuditService;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/finance")
public class FinanceController {
    private final FinanceService finance;
    private final AuditService audit;

    public FinanceController(FinanceService finance, AuditService audit) {
        this.finance = finance;
        this.audit = audit;
    }

    @GetMapping
    public Map<String, Object> dashboard(@RequestParam(required = false) LocalDate day,
                                         @RequestParam(defaultValue = "true") boolean openOnly,
                                         @RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "all") String issues,
                                         @RequestParam(defaultValue = "1") int detailPage,
                                         @RequestParam(defaultValue = "false") boolean onlyUnmatched) {
        return finance.dashboard(day, openOnly, page, issues, detailPage, onlyUnmatched);
    }

    @PostMapping("/sync")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Boolean> sync() {
        return Map.of("started", finance.start(true));
    }

    private record LiandongConnection(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String merchantToken) {
        @Override public String toString() { return "LiandongConnection[credential omitted]"; }
    }

    @PutMapping("/liandong/connection")
    public Map<String, Boolean> connectLiandong(@RequestBody LiandongConnection input, HttpServletRequest request) {
        if (!request.isSecure())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请通过 HTTPS 打开塔台后绑定链动");
        finance.connectLiandong(input.merchantToken());
        audit.record("CONNECT_LIANDONG_ORDERS", "liandong", "已验证商家订单读取");
        return Map.of("connected", true);
    }

    @PostMapping("/sales/import")
    public Map<String, Integer> importSales(@RequestBody List<FinanceService.SaleRow> rows) {
        var result = finance.importSales(rows);
        audit.record("IMPORT_FINANCE_SALES", "new-api", "导入 " + result.get("orders") + " 笔订单");
        return result;
    }

    @PostMapping("/liandong/browser-statement")
    public Map<String,Integer> browserStatement(@RequestBody FinanceService.BrowserStatement statement) {
        int count=finance.importBrowserStatement(statement);
        audit.record("SYNC_LIANDONG_BROWSER","liandong",statement.day()+" 同步订单 "+count+" 笔");
        return Map.of("orders",count);
    }

    @PutMapping("/rates")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveRate(@RequestBody FinanceService.DailyRate rate) {
        finance.saveRate(rate);
        audit.record("SET_FINANCE_RATE", Long.toString(rate.channelId()), rate.model() + " " + rate.effectiveDate()
            + " 采购价 " + rate.costPerMillionTokens());
    }

    @PutMapping("/liandong/fee")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveLiandongFee(@RequestBody FinanceService.LiandongFee fee) {
        finance.saveLiandongFee(fee);
        audit.record("SET_LIANDONG_FEE", "liandong", fee.effectiveDate() + " 起手续费率 " + fee.percent() + "%");
    }

    @PutMapping("/channel-policy")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveChannelPolicy(@RequestBody FinanceService.ChannelPolicy policy) {
        finance.saveChannelPolicy(policy);
        audit.record("SET_FINANCE_CHANNEL_POLICY", Long.toString(policy.channelId()), policy.effectiveDate()
            + (policy.free() ? " 上游免费" : " 实付 1 元到账 " + policy.unitsPerYuan() + " 刀"));
    }

    @PutMapping("/balance-alert")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveBalanceAlert(@RequestBody FinanceService.BalanceAlert alert) {
        finance.saveBalanceAlert(alert);
        audit.record("SET_FINANCE_BALANCE_ALERT",Long.toString(alert.channelId()),
            (alert.enabled()?"启用":"停用")+"余额告警，阈值 "+alert.threshold());
    }

    @PutMapping("/balance-alert-settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveBalanceAlertSettings(@RequestBody FinanceService.BalanceAlertSettings settings) {
        finance.saveBalanceAlertSettings(settings);
        audit.record("SET_FINANCE_BALANCE_ALERT_SETTINGS","global",
            settings.startTime()+"–"+settings.endTime()+"，重复间隔 "+settings.repeatMinutes()+" 分钟");
    }

    @PostMapping("/issues/acknowledge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void acknowledge(@RequestBody Map<String, String> body) {
        String key = body.get("key");
        if (key == null || key.isBlank() || key.length() > 150) throw new IllegalArgumentException("异常标识无效");
        finance.acknowledge(key);
        audit.record("ACKNOWLEDGE_FINANCE_ISSUE", "new-api", "已确认异常");
    }
}
