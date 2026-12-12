package com.poolguard.alert;

import jakarta.validation.Valid;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static com.poolguard.alert.AlertDtos.*;

@RestController @RequestMapping("/api/alerts")
public class AlertController {
    private final AlertService service;
    public AlertController(AlertService service) { this.service=service; }
    @GetMapping public Map<String,Object> overview(@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="") String project,@RequestParam(defaultValue="") String search,@RequestParam(defaultValue="false") boolean onlyAlerts) {
        var result=service.rowsPage(page,20,project,search,onlyAlerts);
        return Map.of("rows",result.rows(),"total",result.total(),"page",page,"monitored",result.monitored(),"active",result.active(),
            "rules",service.rules(),"transport",service.transportStatus(),"warnings",service.warnings(),"operational",service.operational());
    }
    @PutMapping("/rules") public AlertModels.Rule save(@RequestParam String scope,@Valid @RequestBody RuleInput input) {
        return service.saveRule(scope,input);
    }
    @DeleteMapping("/rules") public void remove(@RequestParam String scope) { service.removeRule(scope); }
    @GetMapping("/events") public Map<String,Object> events(@RequestParam(defaultValue="1") int page) { return service.history("events",page); }
    @GetMapping("/deliveries") public Map<String,Object> deliveries(@RequestParam(defaultValue="1") int page) { return service.history("deliveries",page); }
    @PostMapping("/mute") public void mute(@RequestParam UUID accountId,@RequestParam String model,@Valid @RequestBody MuteInput input) {
        service.mute(accountId,model,input.hours());
    }
    @PostMapping("/test") public Map<String,Object> test(@Valid @RequestBody TestInput input) {
        return Map.of("id",service.testNotification(input),"message","已加入通知队列，请在发送记录查看结果");
    }
    @PostMapping("/deliveries/{id}/retry") public void retry(@PathVariable UUID id) { service.retry(id); }
    @GetMapping("/evidence") public List<AlertModels.Sample> evidence(@RequestParam UUID accountId,@RequestParam String model) {
        return service.evidence(accountId,model);
    }
}
