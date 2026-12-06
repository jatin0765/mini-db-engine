package com.jatinprakash.minidb.fault;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Milestone 6 support - deterministic crash injection.
 *
 * The engine calls {@link #checkpoint(String)} at named points of its write path
 * (before the WAL append, after the commit record, in the middle of a page write ...).
 * When the JVM is started with
 *
 *     -Dminidb.crash.point=NAME  [-Dminidb.crash.after=N]
 *
 * the process kills ITSELF with SIGKILL (kill -9) the N-th time that point is reached.
 * That is exactly what the report promises: a real kill -9 at a precise moment of a write.
 *
 * {@link #writeFully} additionally supports TORN writes: the crash point fires after only
 * half of the buffer has reached the file, which is what a power cut in the middle of a
 * page/log write leaves behind (a plain kill -9 alone can never split a single write()).
 *
 * When no property is set, every hook is a single null-check - zero overhead.
 */
public final class FaultInjector {

    public static final String PROP_POINT = "minidb.crash.point";
    public static final String PROP_AFTER = "minidb.crash.after";

    private static final String ARMED_POINT = System.getProperty(PROP_POINT);
    private static final int ARMED_AFTER = Integer.getInteger(PROP_AFTER, 1);
    private static final AtomicInteger HITS = new AtomicInteger();

    private FaultInjector() {}

    public static boolean isArmed() {
        return ARMED_POINT != null;
    }

    private static boolean shouldFire(String point) {
        return ARMED_POINT != null
                && ARMED_POINT.equals(point)
                && HITS.incrementAndGet() == ARMED_AFTER;
    }

    /** Crash here if this named point is armed (and this is the configured occurrence). */
    public static void checkpoint(String point) {
        if (shouldFire(point)) {
            crash(point);
        }
    }

    /**
     * Writes {@code buf} at {@code pos}. If {@code tornPoint} is armed, only the first half of
     * the bytes are written (and forced to disk) before the process is killed.
     */
    public static void writeFully(FileChannel ch, ByteBuffer buf, long pos, String tornPoint) throws IOException {
        if (tornPoint != null && shouldFire(tornPoint)) {
            ByteBuffer part = buf.duplicate();
            part.limit(part.position() + buf.remaining() / 2);
            long p = pos;
            while (part.hasRemaining()) {
                p += ch.write(part, p);
            }
            ch.force(true);
            crash(tornPoint);
        }
        long p = pos;
        while (buf.hasRemaining()) {
            p += ch.write(buf, p);
        }
    }

    /** Kill this very process with SIGKILL (taskkill /F on Windows). Never returns. */
    public static void crash(String point) {
        System.out.println("CRASHPOINT " + point);
        System.out.flush();
        long pid = ProcessHandle.current().pid();
        try {
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            ProcessBuilder pb = windows
                    ? new ProcessBuilder("taskkill", "/F", "/PID", Long.toString(pid))
                    : new ProcessBuilder("kill", "-9", Long.toString(pid));
            pb.redirectErrorStream(true);
            pb.start().waitFor();
        } catch (Exception ignored) {
            // fall through to halt()
        }
        Runtime.getRuntime().halt(137); // no shutdown hooks, no flushing - same as being killed
    }
}
