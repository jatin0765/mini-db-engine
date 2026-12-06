package com.jatinprakash.minidb.baseline;

import com.jatinprakash.minidb.fault.FaultInjector;
import com.jatinprakash.minidb.storage.Page;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Map;

/**
 * The comparison baseline (Milestone 6): a "normal" file-writing store with none of
 * the crash-protection mechanisms - raw 4096-byte pages overwritten in place, no checksum, no log,
 * no copy-on-write, nothing that could notice or repair a half-finished update.
 *
 * It uses the same crash hooks as the real engine, so the same fault can be injected into both.
 */
public class PlainFileStore implements AutoCloseable {

    private final FileChannel channel;
    private final boolean fsync;

    public PlainFileStore(Path file, boolean fsync) throws IOException {
        this.channel = new RandomAccessFile(file.toFile(), "rw").getChannel();
        this.fsync = fsync;
    }

    /** Overwrites the given pages in place, one after the other. */
    public void writePages(Map<Integer, byte[]> pages) throws IOException {
        for (Map.Entry<Integer, byte[]> e : pages.entrySet()) {
            ByteBuffer buf = ByteBuffer.allocate(Page.PAGE_SIZE);
            buf.put(e.getValue()).clear();
            FaultInjector.writeFully(channel, buf, (long) e.getKey() * Page.PAGE_SIZE, "DATA_TORN_PAGE_WRITE");
            FaultInjector.checkpoint("APPLY_AFTER_PAGE_WRITE");
        }
        FaultInjector.checkpoint("APPLY_BEFORE_SYNC");
        if (fsync) {
            channel.force(true);
        }
    }

    /** Reads a page back. There is nothing to verify it against - whatever bytes are there are returned. */
    public byte[] readPage(int pageId) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(Page.PAGE_SIZE);
        long pos = (long) pageId * Page.PAGE_SIZE;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos + buf.position());
            if (n < 0) {
                break;
            }
        }
        return buf.array();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
