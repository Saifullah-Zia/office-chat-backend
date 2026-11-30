package com.officechat.office_chat_backend.file;

import java.io.IOException;
import java.io.InputStream;

/** A stored file that can hand out one part of itself, so video seeking doesn't fetch the whole file. */
public interface RangedResource {

    long contentLength() throws IOException;

    /** Bytes start..end, both inclusive. */
    InputStream openRange(long start, long end) throws IOException;
}
