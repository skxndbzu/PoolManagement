package com.poolguard.controller;
import com.poolguard.service.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;

@RestController @RequestMapping("/api/operations")
public class OperationsController {
    private final AuditService audit;private final HistoryRetention retention;private final QualityOutbox outbox;
    public OperationsController(AuditService audit,HistoryRetention retention,QualityOutbox outbox) {this.audit=audit;this.retention=retention;this.outbox=outbox;}
    @GetMapping("/audit") public Object audit(@RequestParam(defaultValue="1") int page) {return audit.history(page);}
    @GetMapping("/archives") public Object archives() {return java.util.Map.of("files",retention.files(),"pendingAlertRounds",outbox.pending());}
    @GetMapping("/archives/{name}") public ResponseEntity<org.springframework.core.io.Resource> download(@PathVariable String name) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\""+name+"\"").contentType(MediaType.APPLICATION_OCTET_STREAM).body(retention.file(name));
    }
}
