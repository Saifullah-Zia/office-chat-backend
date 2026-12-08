package com.officechat.office_chat_backend.backup;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Admin Panel → Backups. */
@RestController
@RequiredArgsConstructor
public class BackupCheckController {

    private final BackupCheckService service;

    /** The last check's result (null body if none yet); cheap, no download. */
    @GetMapping("/api/admin/backups/status")
    @PreAuthorize("hasRole('ADMIN')")
    public BackupCheckService.Status last() {
        return service.lastResult();
    }

    /** Lists the backups and reads the newest one with pg_restore. */
    @PostMapping("/api/admin/backups/check")
    @PreAuthorize("hasRole('ADMIN')")
    public BackupCheckService.Status check() {
        return service.check();
    }
}
