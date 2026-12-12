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

    @PostMapping("/issues/acknowledge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void acknowledge(@RequestBody Map<String, String> body) {
        String key = body.get("key");
        if (key == null || key.isBlank() || key.length() > 150) throw new IllegalArgumentException("异常标识无效");
        finance.acknowledge(key);
        audit.record("ACKNOWLEDGE_FINANCE_ISSUE", "new-api", "已确认异常");
    }
}
