package com.officechat.office_chat_backend.backup;

import com.officechat.office_chat_backend.file.R2Storage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;

class BackupCheckServiceTest {

    private static final Path BIN = Path.of("C:/Program Files/PostgreSQL/18/bin");

    private static BackupCheckService service(R2Storage r2, String bucket) {
        BackupCheckService s = new BackupCheckService(r2);
        ReflectionTestUtils.setField(s, "bucket", bucket);
        ReflectionTestUtils.setField(s, "zone", "Asia/Karachi");
        ReflectionTestUtils.setField(s, "pgRestore", BIN.resolve("pg_restore.exe").toString());
        return s;
    }

    @Test
    void offWithoutABucket() {
        R2Storage r2 = Mockito.mock(R2Storage.class);
        Mockito.when(r2.enabled()).thenReturn(true);
        BackupCheckService.Status s = service(r2, "").check();
        assertFalse(s.configured());
        Mockito.verify(r2, Mockito.never()).list(any(), any());
    }

    @Test
    void noBackupsYet() {
        R2Storage r2 = Mockito.mock(R2Storage.class);
        Mockito.when(r2.enabled()).thenReturn(true);
        Mockito.when(r2.list(any(), any())).thenReturn(List.of());
        BackupCheckService.Status s = service(r2, "backups").check();
        assertTrue(s.configured());
        assertFalse(s.todayPresent());
        assertNull(s.latest());
        assertFalse(s.verification().ok());
    }

    /** Real pg_dump of the local database, then read back: a good file passes, a cut-off one fails. */
    @Test
    void realBackupPassesAndDamagedOneFails() throws Exception {
        Path secrets = Path.of("local-secrets.properties");
        Assumptions.assumeTrue(Files.exists(BIN.resolve("pg_dump.exe")) && Files.exists(secrets));
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(secrets)) { p.load(in); }

        // 1. Make a real backup (the nightly job), keeping the file it would upload.
        Path good = Files.createTempFile("good-", ".dump");
        R2Storage uploads = Mockito.mock(R2Storage.class);
        Mockito.when(uploads.enabled()).thenReturn(true);
        Mockito.doAnswer(a -> {
            Files.copy((Path) a.getArgument(2), good, StandardCopyOption.REPLACE_EXISTING);
            return null;
        }).when(uploads).putFile(eq("backups"), startsWith("daily/"), any(), any());
        DatabaseBackupJob job = new DatabaseBackupJob(uploads);
        ReflectionTestUtils.setField(job, "bucket", "backups");
        ReflectionTestUtils.setField(job, "zone", "Asia/Karachi");
        ReflectionTestUtils.setField(job, "pgDump", BIN.resolve("pg_dump.exe").toString());
        ReflectionTestUtils.setField(job, "host", "localhost");
        ReflectionTestUtils.setField(job, "port", "5432");
        ReflectionTestUtils.setField(job, "database", "office_chat");
        ReflectionTestUtils.setField(job, "user", "postgres");
        ReflectionTestUtils.setField(job, "password", p.getProperty("PGPASSWORD"));
        job.runBackup();

        String todayKey = DatabaseBackupJob.dailyKey(LocalDate.now(ZoneId.of("Asia/Karachi")));
        try {
            // 2. The check downloads the newest and reads it.
            R2Storage r2 = bucketHolding(todayKey, good);
            BackupCheckService.Status s = service(r2, "backups").check();
            assertTrue(s.todayPresent());
            assertEquals(todayKey, s.latest().key());
            assertEquals(2, s.dailyCount());
            assertTrue(s.verification().ok(), s.verification().message());
            assertTrue(s.verification().tables() >= 20, "tables: " + s.verification().tables());

            // 3. Same file cut in half: must be reported as damaged.
            Path broken = Files.createTempFile("broken-", ".dump");
            byte[] bytes = Files.readAllBytes(good);
            Files.write(broken, java.util.Arrays.copyOf(bytes, bytes.length / 2));
            try {
                BackupCheckService.Status bad = service(bucketHolding(todayKey, broken), "backups").check();
                assertFalse(bad.verification().ok(), "a cut-off backup must not pass");
            } finally {
                Files.deleteIfExists(broken);
            }
        } finally {
            Files.deleteIfExists(good);
        }
    }

    /** A bucket with today's file (served from {@code file}) and an older one. */
    private static R2Storage bucketHolding(String todayKey, Path file) throws Exception {
        R2Storage r2 = Mockito.mock(R2Storage.class);
        Mockito.when(r2.enabled()).thenReturn(true);
        long size = Files.size(file);
        Mockito.when(r2.list("backups", "daily/")).thenReturn(List.of(
                new R2Storage.ObjectInfo("daily/office-chat-2020-01-01.dump", 10, Instant.parse("2020-01-01T00:00:00Z")),
                new R2Storage.ObjectInfo(todayKey, size, Instant.now())));
        Mockito.when(r2.list("backups", "monthly/")).thenReturn(List.of());
        Mockito.doAnswer(a -> {
            Files.copy(file, (Path) a.getArgument(2), StandardCopyOption.REPLACE_EXISTING);
            return null;
        }).when(r2).download(eq("backups"), eq(todayKey), any());
        return r2;
    }
}
