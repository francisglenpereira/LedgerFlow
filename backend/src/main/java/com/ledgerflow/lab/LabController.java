package com.ledgerflow.lab;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/lab")
class LabController {
    private final LabService lab;

    LabController(LabService lab) {
        this.lab = lab;
    }

    @GetMapping("/scenarios")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS','AUDITOR')")
    public Map<String, Object> scenarios() {
        return lab.catalogue();
    }

    @PostMapping("/scenarios/{id}/run")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS')")
    public Map<String, Object> run(@PathVariable String id) {
        return lab.run(id);
    }

    @GetMapping("/runs")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS','AUDITOR')")
    public List<Map<String, Object>> runs() {
        return lab.runs();
    }

    @GetMapping("/runs/{id}")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS','AUDITOR')")
    public Map<String, Object> evidence(@PathVariable UUID id) {
        return lab.evidence(id);
    }
}
