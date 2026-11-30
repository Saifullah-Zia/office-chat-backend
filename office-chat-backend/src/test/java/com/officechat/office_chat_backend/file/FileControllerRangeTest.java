package com.officechat.office_chat_backend.file;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class FileControllerRangeTest {

    private static final byte[] VIDEO = new byte[1000];
    static { for (int i = 0; i < VIDEO.length; i++) VIDEO[i] = (byte) i; }

    /** Like an R2 file: records which part was fetched. */
    static class FakeRemote extends AbstractResource implements RangedResource {
        long[] fetched;
        @Override public String getDescription() { return "fake"; }
        @Override public boolean exists() { return true; }
        @Override public long contentLength() { return VIDEO.length; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(VIDEO); }
        @Override public InputStream openRange(long start, long end) {
            fetched = new long[]{start, end};
            return new ByteArrayInputStream(Arrays.copyOfRange(VIDEO, (int) start, (int) end + 1));
        }
    }

    private final FileService files = Mockito.mock(FileService.class);
    private final FileController controller = new FileController(files);
    private final FakeRemote remote = new FakeRemote();

    FileControllerRangeTest() {
        Attachment a = new Attachment();
        a.setFileName("clip.mp4");
        a.setMimeType("video/mp4");
        Mockito.when(files.getById(7L)).thenReturn(a);
        Mockito.when(files.download(Mockito.eq(7L), Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(remote);
    }

    @Test
    void seekFetchesOnlyThatPart() throws Exception {
        ResponseEntity<Resource> r = controller.download(null, 7L, 1L, "s", false, "bytes=500-599");
        assertEquals(206, r.getStatusCode().value());
        assertEquals("bytes 500-599/1000", r.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals(100, r.getHeaders().getContentLength());
        assertArrayEquals(new long[]{500, 599}, remote.fetched);
        byte[] got = r.getBody().getInputStream().readAllBytes();
        assertArrayEquals(Arrays.copyOfRange(VIDEO, 500, 600), got);
        assertEquals("video/mp4", r.getHeaders().getContentType().toString());
    }

    @Test
    void openEndedRangeRunsToTheEnd() {
        ResponseEntity<Resource> r = controller.download(null, 7L, 1L, "s", false, "bytes=900-");
        assertEquals("bytes 900-999/1000", r.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals(100, r.getHeaders().getContentLength());
    }

    @Test
    void rangePastTheEndIsRefused() {
        ResponseEntity<Resource> r = controller.download(null, 7L, 1L, "s", false, "bytes=5000-6000");
        assertEquals(416, r.getStatusCode().value());
        assertEquals("bytes */1000", r.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
    }

    @Test
    void noRangeSendsTheWholeFile() {
        ResponseEntity<Resource> r = controller.download(null, 7L, 1L, "s", false, null);
        assertEquals(200, r.getStatusCode().value());
        assertSame(remote, r.getBody());
        assertNull(remote.fetched);
    }
}
