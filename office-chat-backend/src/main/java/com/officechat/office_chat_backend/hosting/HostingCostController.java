package com.officechat.office_chat_backend.hosting;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin Panel → Hosting cost. */
@RestController
@RequiredArgsConstructor
public class HostingCostController {

    private final HostingCostService service;

    @GetMapping("/api/admin/hosting-cost")
    @PreAuthorize("hasRole('ADMIN')")
    public HostingCostService.Report get(@RequestParam(defaultValue = "false") boolean refresh) {
        return service.report(refresh);
    }
}
