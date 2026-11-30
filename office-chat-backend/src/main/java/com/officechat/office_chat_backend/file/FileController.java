package com.officechat.office_chat_backend.file;


import com.officechat.office_chat_backend.file.dto.AttachmentResponse;
import com.officechat.office_chat_backend.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
        import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileController {

    private final FileService fileService;

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public AttachmentResponse upload(
            @AuthenticationPrincipal User currentUser,
            @RequestParam("file") MultipartFile file,
            @RequestParam("conversationId") Long conversationId
    ) {
        Attachment attachment = fileService.upload(file, conversationId, currentUser);
        return AttachmentResponse.from(attachment);
    }

    // Types that are safe to render in the browser. Everything else (incl. SVG and HTML, which
    // can carry script) is forced to download.
    private static final java.util.Set<String> INLINE_TYPES = java.util.Set.of(
            "image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp", "image/avif",
            "application/pdf"
    );

    @GetMapping("/{id}/download")
    public ResponseEntity<Resource> download(
            @AuthenticationPrincipal User currentUser,
            @PathVariable Long id,
            @RequestParam(required = false) Long exp,
            @RequestParam(required = false) String sig,
            // dl=1 forces a save dialog; the HTML download attribute is ignored cross-origin.
            @RequestParam(required = false, defaultValue = "false") boolean dl,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range
    ) {
        Attachment attachment = fileService.getById(id);
        Resource resource = fileService.download(id, currentUser, exp, sig);

        MediaType mediaType;
        try {
            mediaType = attachment.getMimeType() != null
                    ? MediaType.parseMediaType(attachment.getMimeType())
                    : MediaType.APPLICATION_OCTET_STREAM;
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        String baseType = mediaType.getType() + "/" + mediaType.getSubtype();
        boolean inline = !dl && (INLINE_TYPES.contains(baseType)
                || baseType.startsWith("audio/") || baseType.startsWith("video/"));

        org.springframework.http.ContentDisposition disposition =
                (inline ? org.springframework.http.ContentDisposition.inline()
                        : org.springframework.http.ContentDisposition.attachment())
                        .filename(attachment.getFileName(), java.nio.charset.StandardCharsets.UTF_8)
                        .build();

        // R2 files: answer a single byte range (video seeking) by fetching just that part. Files on disk, and
        // anything else, go through Spring, which cuts ranges out of the whole file itself.
        Resource body = resource;
        org.springframework.http.HttpStatus status = org.springframework.http.HttpStatus.OK;
        String contentRange = null;
        long partLength = -1;
        if (range != null && resource instanceof RangedResource ranged) {
            long length;
            try {
                length = ranged.contentLength();
            } catch (java.io.IOException e) {
                throw new com.officechat.office_chat_backend.common.ApiException(org.springframework.http.HttpStatus.BAD_GATEWAY, "Could not read the file. Please try again.");
            }
            java.util.List<org.springframework.http.HttpRange> ranges;
            try {
                ranges = org.springframework.http.HttpRange.parseRanges(range);
                if (ranges.size() == 1 && ranges.get(0).getRangeStart(length) >= length) {
                    throw new IllegalArgumentException("Range starts past the end");
                }
            } catch (IllegalArgumentException e) {
                return ResponseEntity.status(org.springframework.http.HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + length).build();
            }
            if (ranges.size() == 1) {
                long start = ranges.get(0).getRangeStart(length);
                long end = ranges.get(0).getRangeEnd(length);
                try {
                    body = new org.springframework.core.io.InputStreamResource(ranged.openRange(start, end));
                } catch (java.io.IOException e) {
                    throw new com.officechat.office_chat_backend.common.ApiException(org.springframework.http.HttpStatus.BAD_GATEWAY, "Could not read the file. Please try again.");
                }
                status = org.springframework.http.HttpStatus.PARTIAL_CONTENT;
                contentRange = "bytes " + start + "-" + end + "/" + length;
                partLength = end - start + 1;
            }
        }

        var response = ResponseEntity.status(status)
                .contentType(inline ? mediaType : MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                // A file never changes once uploaded: the browser may keep it for the link's week.
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=604800, immutable")
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header("X-Content-Type-Options", "nosniff");
        // Sandbox anything opened directly in a tab. (Chrome's PDF viewer refuses to run sandboxed.)
        if (!"application/pdf".equals(baseType)) {
            response = response.header("Content-Security-Policy", "default-src 'none'; img-src 'self'; media-src 'self'; style-src 'unsafe-inline'; sandbox");
        }
        if (contentRange != null) {
            response = response.header(HttpHeaders.CONTENT_RANGE, contentRange).contentLength(partLength);
        }
        return response.body(body);
    }
}