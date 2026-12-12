package com.poolguard.controller;

import com.poolguard.service.ProjectConnectionService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/project-connections/new-api")
public class ProjectConnectionController {
    private final ProjectConnectionService service;
    public ProjectConnectionController(ProjectConnectionService service) {this.service=service;}
    @GetMapping public ResponseEntity<ProjectConnectionService.View> get() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.view());
    }
    @PutMapping public ProjectConnectionService.View save(@RequestBody ProjectConnectionService.Request request) {
        return service.save(request);
    }
    @PostMapping("/test") public Map<String,Object> test(@RequestBody ProjectConnectionService.Request request) {
        return service.test(request);
    }
}
