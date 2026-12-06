package com.jatinprakash.minidb.wal;

import java.nio.ByteBuffer;
import java.util.zip.CRC32;

/**
 * One record of the Write-Ahead Log (Milestone 3).
 *
 * On-disk frame:
 * <pre>
 *   [ 4B payloadLen ][ 4B CRC32(payload) ][ payload ]
 *   payload = [ 8B generation ][ 8B lsn ][ 1B type ][ 8B txId ][ 4B pageId ][ 4B dataLen ][ dataLen B data ]
 * </pre>
 * PAGE_WRITE records carry the FULL new image of the page (redo-only log: no undo is ever needed
 * because nothing touches the data file before the transaction's COMMIT record is durable).
 * The per-record CRC lets recovery recognise a record that was only half written when the crash hit.
 * The generation ties the record to one "life" of the log file: after a checkpoint the log gets a new
 * generation, so a leftover record of an older life can never be mistaken for a current one.
 */
public final class LogRecord {

    public enum Type {
        BEGIN(1), PAGE_WRITE(2), COMMIT(3);

        final byte code;

        Type(int code) {
            this.code = (byte) code;
        }

        static Type fromCode(byte c) {
            for (Type t : values()) {
                if (t.code == c) {
                    return t;
                }
            }
            return null;
        }
    }

    static final int FIXED_PAYLOAD = 8 + 8 + 1 + 8 + 4 + 4;

    private final long generation;
    private final long lsn;
    private final Type type;
    private final long txId;
    private final int pageId;
    private final byte[] data;

    public LogRecord(long generation, long lsn, Type type, long txId, int pageId, byte[] data) {
        this.generation = generation;
        this.lsn = lsn;
        this.type = type;
        this.txId = txId;
        this.pageId = pageId;
        this.data = data == null ? new byte[0] : data;
    }

    public long generation() { return generation; }
    public long lsn() { return lsn; }
    public Type type() { return type; }
    public long txId() { return txId; }
    public int pageId() { return pageId; }
    public byte[] data() { return data; }

    /** Complete frame, ready to be appended to the log file. */
    public byte[] serialize() {
        int payloadLen = FIXED_PAYLOAD + data.length;
        ByteBuffer b = ByteBuffer.allocate(8 + payloadLen);
        b.putInt(payloadLen);
        b.putInt(0); // CRC placeholder
        b.putLong(generation).putLong(lsn).put(type.code).putLong(txId).putInt(pageId).putInt(data.length).put(data);
        CRC32 crc = new CRC32();
        crc.update(b.array(), 8, payloadLen);
        b.putInt(4, (int) crc.getValue());
        return b.array();
    }

    /** Parses a payload whose CRC has already been verified; returns null if it is malformed. */
    static LogRecord parse(byte[] payload) {
        ByteBuffer b = ByteBuffer.wrap(payload);
        long generation = b.getLong();
        long lsn = b.getLong();
        Type type = Type.fromCode(b.get());
        long txId = b.getLong();
        int pageId = b.getInt();
        int dataLen = b.getInt();
        if (type == null || dataLen < 0 || dataLen != payload.length - FIXED_PAYLOAD) {
            return null;
        }
        byte[] data = new byte[dataLen];
        b.get(data);
        return new LogRecord(generation, lsn, type, txId, pageId, data);
    }

    @Override
    public String toString() {
        return "LogRecord{lsn=" + lsn + ", " + type + ", tx=" + txId
                + (type == Type.PAGE_WRITE ? ", page=" + pageId + ", " + data.length + "B" : "") + "}";
    }
}
