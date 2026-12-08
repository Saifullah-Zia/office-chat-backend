package com.officechat.office_chat_backend.backup;

import com.officechat.office_chat_backend.common.ApiException;
import com.officechat.office_chat_backend.file.R2Storage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Admin Panel → Backups → "Check latest backup".
 *
 * Proves the newest backup is usable, not just present: downloads it from R2 and reads it with
 * pg_restore --list (the same tool a real restore uses). A file that is cut off or corrupt fails
 * that read. The live database is never touched.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BackupCheckService {

    /** A check downloads the whole file; don't let repeated clicks do that more than once a minute. */
    private static final Duration MIN_GAP = Duration.ofMinutes(1);

    private final R2Storage r2;

    @Value("${app.backup.bucket:}")
    private String bucket;
    @Value("${app.backup.zone:Asia/Karachi}")
    private String zone;
    @Value("${app.backup.pg-restore:pg_restore}")
    private String pgRestore;

    private volatile Status last;

    public record Backup(String key, long sizeBytes, Instant savedAt) {}

    /** Result of reading the newest backup with pg_restore. */
    public record Verification(boolean ok, int tables, int tablesWithData, String message) {}

    public record Status(
            boolean configured,
            String bucket,
            boolean todayPresent,
            Backup latest,
            int dailyCount,
            int monthlyCount,
            List<Backup> recent,
            Verification verification,
            Instant checkedAt
    ) {}

    /** The last result without checking again (null if never checked since the server started). */
    public Status lastResult() {
        return last;
    }

    public synchronized Status check() {
        if (!r2.enabled() || bucket == null || bucket.isBlank()) {
            return new Status(false, null, false, null, 0, 0, List.of(), null, Instant.now());
        }
        if (last != null && last.configured() && last.checkedAt().plus(MIN_GAP).isAfter(Instant.now())) {
            return last; // just checked
        }
        String b = bucket.trim();
        List<Backup> daily;
        List<Backup> monthly;
        try {
            daily = newestFirst(r2.list(b, "daily/"));
            monthly = newestFirst(r2.list(b, "monthly/"));
        } catch (RuntimeException e) {
            log.warn("Backup check: listing bucket {} failed: {}", b, e.getMessage());
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Couldn't read the backups bucket: " + e.getMessage());
        }

        String todayKey = DatabaseBackupJob.dailyKey(LocalDate.now(ZoneId.of(zone)));
        boolean todayPresent = daily.stream().anyMatch(x -> x.key().equals(todayKey));
        Backup latest = daily.isEmpty() ? null : daily.get(0);
        Verification verification = latest == null
                ? new Verification(false, 0, 0, "There are no backups yet.")
                : verify(b, latest);

        Status s = new Status(true, b, todayPresent, latest, daily.size(), monthly.size(),
                daily.subList(0, Math.min(10, daily.size())), verification, Instant.now());
        last = s;
        return s;
    }

    private static List<Backup> newestFirst(List<R2Storage.ObjectInfo> objects) {
        return objects.stream()
                .filter(o -> o.key().endsWith(".dump"))
                .map(o -> new Backup(o.key(), o.size(), o.lastModified()))
                .sorted(Comparator.comparing(Backup::key).reversed()) // keys carry the date
                .toList();
    }

    private Verification verify(String b, Backup backup) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("backup-check-", ".dump");
            r2.download(b, backup.key(), tmp);
            return readArchive(tmp);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.error("BACKUP CHECK FAILED for {}: {}", backup.key(), e.getMessage());
            return new Verification(false, 0, 0, "Couldn't check it: " + e.getMessage());
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            }
        }
    }

    /** Lists the archive's contents; counts tables and table data sections. */
    Verification readArchive(Path archive) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(List.of(pgRestore, "--list", archive.toString()));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(5, TimeUnit.MINUTES)) {
            p.destroyForcibly();
            return new Verification(false, 0, 0, "pg_restore took too long to read it");
        }
        int tables = 0;
        int data = 0;
        for (String line : out.split("\\R")) {
            if (line.startsWith(";")) continue; // header comments
            if (line.contains(" TABLE DATA ")) data++;
            else if (line.contains(" TABLE ")) tables++;
        }
        if (p.exitValue() != 0) {
            String why = out.strip();
            if (why.length() > 300) why = why.substring(0, 300) + "…";
            log.error("BACKUP CHECK FAILED: pg_restore couldn't read the latest backup: {}", why);
            return new Verification(false, tables, data, "The file is damaged or incomplete: " + why);
        }
        if (tables == 0) {
            log.error("BACKUP CHECK FAILED: the latest backup has no tables");
            return new Verification(false, 0, data, "The file has no tables in it.");
        }
        return new Verification(true, tables, data,
                "Readable: " + tables + " tables, " + data + " with data. A restore would work.");
    }
}
