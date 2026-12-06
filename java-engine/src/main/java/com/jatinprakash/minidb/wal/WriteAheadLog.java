package com.jatinprakash.minidb.wal;

import com.jatinprakash.minidb.fault.FaultInjector;
import com.jatinprakash.minidb.storage.Page;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Milestone 3 - Write-Ahead Log: an append-only file of {@link LogRecord}s.
 *
 * Rule enforced by the engine on top of this class: a change is appended here and the log is
 * fsync'ed BEFORE the data file is touched ("log before write").
 *
 * File = 20-byte header [magic "MWAL" | format | generation | CRC32] followed by records.
 * The generation is bumped at every checkpoint; only records carrying the header's generation count,
 * so bytes left over from an older life of the file are never replayed (defence in depth on top of truncation).
 * A crash can leave a half-written record at the end ("torn tail"); {@link #readAll()} stops at the
 * first record that is incomplete or fails its CRC and reports where the valid part ends.
 */
public class WriteAheadLog implements AutoCloseable {

    static final int MAGIC = 0x4D57414C; // "MWAL"
    static final int FORMAT_VERSION = 2;
    public static final int HEADER_SIZE = 20;
    private static final int MAX_PAYLOAD = LogRecord.FIXED_PAYLOAD + Page.PAGE_SIZE;

    /** What a full scan of the log found. */
    public record WalScan(List<LogRecord> records, long validEnd, long fileSize) {
        public long tornBytes() {
            return fileSize - validEnd;
        }
    }

    private final FileChannel channel;
    private long writePos;
    private long nextLsn = 1;
    private long generation = 1;

    public WriteAheadLog(Path file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw");
        this.channel = raf.getChannel();
        try {
            long size = channel.size();
            if (size < HEADER_SIZE) {
                // brand new file, or a crash while the header was being (re)written: log is empty
                channel.truncate(0);
                generation = 1;
                writeHeader();
            } else {
                ByteBuffer h = ByteBuffer.allocate(HEADER_SIZE);
                readFully(h, 0);
                h.flip();
                int magic = h.getInt();
                int format = h.getInt();
                long gen = h.getLong();
                int storedCrc = h.getInt();
                CRC32 crc = new CRC32();
                crc.update(h.array(), 0, HEADER_SIZE - 4);
                if (magic != MAGIC) {
                    throw new IOException("Not a MiniDB write-ahead log: " + file);
                }
                if (format != FORMAT_VERSION || (int) crc.getValue() != storedCrc) {
                    throw new IOException("Write-ahead log header is damaged or has an unknown format: " + file);
                }
                generation = gen;
            }
            this.writePos = channel.size();
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    private void writeHeader() throws IOException {
        ByteBuffer h = ByteBuffer.allocate(HEADER_SIZE);
        h.putInt(MAGIC).putInt(FORMAT_VERSION).putLong(generation);
        CRC32 crc = new CRC32();
        crc.update(h.array(), 0, HEADER_SIZE - 4);
        h.putInt((int) crc.getValue()).flip();
        FaultInjector.writeFully(channel, h, 0, null);
        channel.force(false);
    }

    /** Appends one record (NOT yet durable - call {@link #sync()}). Returns the LSN assigned to it. */
    public synchronized long append(LogRecord.Type type, long txId, int pageId, byte[] data) throws IOException {
        LogRecord rec = new LogRecord(generation, nextLsn++, type, txId, pageId, data);
        ByteBuffer buf = ByteBuffer.wrap(rec.serialize());
        int len = buf.remaining();
        FaultInjector.writeFully(channel, buf, writePos, "WAL_TORN_RECORD");
        writePos += len;
        return rec.lsn();
    }

    /** Force the log to stable storage. After this returns, everything appended so far survives a crash. */
    public synchronized void sync() throws IOException {
        channel.force(false);
    }

    /** Reads every intact record from the start; stops at the first incomplete / corrupt one. */
    public synchronized WalScan readAll() throws IOException {
        long size = channel.size();
        List<LogRecord> out = new ArrayList<>();
        long pos = HEADER_SIZE;
        ByteBuffer head = ByteBuffer.allocate(8);
        while (pos + 8 <= size) {
            head.clear();
            if (!readFully(head, pos)) {
                break;
            }
            head.flip();
            int payloadLen = head.getInt();
            int storedCrc = head.getInt();
            if (payloadLen < LogRecord.FIXED_PAYLOAD || payloadLen > MAX_PAYLOAD) {
                break;                                   // garbage length
            }
            if (pos + 8 + payloadLen > size) {
                break;                                   // record cut off by the crash
            }
            ByteBuffer payload = ByteBuffer.allocate(payloadLen);
            if (!readFully(payload, pos + 8)) {
                break;
            }
            CRC32 crc = new CRC32();
            crc.update(payload.array(), 0, payloadLen);
            if ((int) crc.getValue() != storedCrc) {
                break;                                   // torn / corrupted record
            }
            LogRecord rec = LogRecord.parse(payload.array());
            if (rec == null || rec.generation() != generation) {
                break;                                   // malformed, or left over from an older life of the file
            }
            out.add(rec);
            pos += 8 + payloadLen;
        }
        return new WalScan(out, pos, size);
    }

    /** Cut the log back to {@code newSize} bytes (used to drop a torn tail before appending again). */
    public synchronized void truncate(long newSize) throws IOException {
        channel.truncate(newSize);
        channel.force(false);
        writePos = newSize;
    }

    /**
     * Checkpoint: everything logged so far is safely in the data file, so the log can start over.
     * LSNs keep increasing (they double as page versions), only the file content is discarded.
     */
    public synchronized void reset() throws IOException {
        generation++;
        channel.truncate(0);
        channel.force(false);
        FaultInjector.checkpoint("CHECKPOINT_AFTER_TRUNCATE");
        writeHeader();
        writePos = HEADER_SIZE;
    }

    /** Generation of the current life of the log file (bumped by every checkpoint). */
    public synchronized long generation() {
        return generation;
    }

    public synchronized void setNextLsn(long lsn) {
        nextLsn = Math.max(nextLsn, lsn);
    }

    public synchronized long nextLsn() {
        return nextLsn;
    }

    /** Current size of the log file in bytes. */
    public synchronized long size() {
        return writePos;
    }

    private boolean readFully(ByteBuffer buf, long pos) throws IOException {
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos + buf.position());
            if (n < 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public synchronized void close() throws IOException {
        channel.close();
    }
}
