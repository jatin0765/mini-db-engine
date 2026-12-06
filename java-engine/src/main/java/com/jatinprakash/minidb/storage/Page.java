package com.jatinprakash.minidb.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * One fixed-size page of the storage engine.
 *
 * Milestone 1: page id + raw data bytes.
 * Milestone 2: CRC32 checksum stored with every page and re-verified on every read.
 * Milestone 5: a per-page {@code version} (= LSN of the commit that wrote it), so that the
 *              newest complete copy of a page can be identified after a crash.
 *
 * On-disk image of one physical slot (TOTAL_PAGE_SIZE = 4112 bytes):
 * <pre>
 *   [ 4B CRC32 ][ 4B pageId ][ 8B version ][ 4096B data ]
 * </pre>
 * The CRC covers pageId + version + data, so a page that is intact but was written to the
 * WRONG place (misdirected write) or a stale/garbled header is also caught.
 */
public class Page {

    public static final int PAGE_SIZE = 4096;                            // usable data bytes per page
    public static final int HEADER_SIZE = 16;                            // crc(4) + pageId(4) + version(8)
    public static final int TOTAL_PAGE_SIZE = HEADER_SIZE + PAGE_SIZE;   // bytes per physical slot on disk

    private final int pageId;
    private final long version;
    private final byte[] data;

    public Page(int pageId, byte[] data) {
        this(pageId, 0L, data);
    }

    public Page(int pageId, long version, byte[] data) {
        if (data.length > PAGE_SIZE) {
            throw new IllegalArgumentException("Page data exceeds PAGE_SIZE (" + PAGE_SIZE + " bytes)");
        }
        this.pageId = pageId;
        this.version = version;
        // always store a full PAGE_SIZE buffer, padded with zeros
        this.data = Arrays.copyOf(data, PAGE_SIZE);
    }

    public int getPageId() {
        return pageId;
    }

    public long getVersion() {
        return version;
    }

    /** Returns a copy, so callers can never mutate a page that has already been checksummed. */
    public byte[] getData() {
        return data.clone();
    }

    /** CRC32 over pageId + version + data. Used when writing (to store) and reading (to verify). */
    public long computeChecksum() {
        CRC32 crc = new CRC32();
        ByteBuffer hdr = ByteBuffer.allocate(12);
        hdr.putInt(pageId).putLong(version);
        crc.update(hdr.array(), 0, 12);
        crc.update(data, 0, data.length);
        return crc.getValue();
    }

    /** Full on-disk image of this page: header + data. */
    ByteBuffer toDiskBuffer() {
        ByteBuffer buf = ByteBuffer.allocate(TOTAL_PAGE_SIZE);
        buf.putInt((int) computeChecksum());
        buf.putInt(pageId);
        buf.putLong(version);
        buf.put(data);
        buf.flip();
        return buf;
    }

    @Override
    public String toString() {
        int previewLen = Math.min(40, data.length);
        String preview = new String(data, 0, previewLen).replace("\0", "").trim();
        return "Page{id=" + pageId + ", v=" + version + ", checksum=" + computeChecksum()
                + ", preview=\"" + preview + "\"}";
    }
}
