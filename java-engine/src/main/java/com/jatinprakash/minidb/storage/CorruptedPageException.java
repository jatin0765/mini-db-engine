package com.jatinprakash.minidb.storage;

import java.io.IOException;

/**
 * Thrown when a page cannot be trusted: its stored CRC32 does not match the checksum
 * recomputed from what was actually read, the page is short (torn write), or it carries the
 * wrong page id (misdirected write).
 *
 * Milestone 2 deliverable: instead of silently trusting whatever bytes come back from disk,
 * the engine actively detects that something went wrong.
 */
public class CorruptedPageException extends IOException {

    private final int pageId;
    private final long expectedChecksum;
    private final long actualChecksum;

    public CorruptedPageException(int pageId, long expectedChecksum, long actualChecksum) {
        this(pageId, expectedChecksum, actualChecksum, "checksum mismatch");
    }

    public CorruptedPageException(int pageId, long expectedChecksum, long actualChecksum, String detail) {
        super("Corruption detected on page " + pageId + " (" + detail + "): expected checksum="
                + expectedChecksum + ", actual checksum=" + actualChecksum);
        this.pageId = pageId;
        this.expectedChecksum = expectedChecksum;
        this.actualChecksum = actualChecksum;
    }

    public int getPageId() {
        return pageId;
    }

    public long getExpectedChecksum() {
        return expectedChecksum;
    }

    public long getActualChecksum() {
        return actualChecksum;
    }
}
