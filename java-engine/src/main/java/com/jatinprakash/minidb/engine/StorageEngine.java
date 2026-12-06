package com.jatinprakash.minidb.engine;

import com.jatinprakash.minidb.cow.CopyOnWriteUpdater;
import com.jatinprakash.minidb.fault.FaultInjector;
import com.jatinprakash.minidb.recovery.RecoveryManager;
import com.jatinprakash.minidb.recovery.RecoveryReport;
import com.jatinprakash.minidb.storage.DirSync;
import com.jatinprakash.minidb.storage.Page;
import com.jatinprakash.minidb.storage.PageManager;
import com.jatinprakash.minidb.storage.PageWrite;
import com.jatinprakash.minidb.storage.ScanReport;
import com.jatinprakash.minidb.wal.LogRecord;
import com.jatinprakash.minidb.wal.WriteAheadLog;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The Storage Engine API (top box of the architecture diagram).
 *
 * Commit path of the full engine:
 * <pre>
 *   1. append BEGIN, PAGE_WRITE(full page image)..., COMMIT to the WAL        (log first)
 *   2. fsync the WAL                          &lt;-- durability point: the transaction now survives a crash
 *   3. copy-on-write the pages into the data file (prepare -> fsync -> verify -> switch)
 *   4. every N commits: checkpoint = empty the WAL
 * </pre>
 * Every open() runs the Recovery Manager first, so an engine that was killed at any of these steps
 * comes back in a consistent state: each transaction is either completely there or completely absent.
 *
 * Scope: single process, single writer (enforced with a lock file), by design.
 */
public class StorageEngine implements AutoCloseable {

    public static final String DATA_FILE = "minidb.data";
    public static final String WAL_FILE = "minidb.wal";
    public static final String LOCK_FILE = "minidb.lock";

    private final Path dir;
    private final EngineConfig config;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final PageManager pages;
    private final WriteAheadLog wal;              // null when the WAL is disabled
    private final CopyOnWriteUpdater cow;
    private final RecoveryManager.PageApplier applier;
    private final RecoveryReport recoveryReport;

    private long nextTxId = 1;
    private long nextVersion;
    private int commitsSinceCheckpoint;
    private boolean closed;
    private boolean failed;

    private long commits, pagesWritten, pageReads, checkpoints;

    private StorageEngine(Path dir, EngineConfig config, FileChannel lockChannel, FileLock lock,
                          PageManager pages, WriteAheadLog wal, CopyOnWriteUpdater cow,
                          RecoveryManager.PageApplier applier, RecoveryReport report) {
        this.dir = dir;
        this.config = config;
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.pages = pages;
        this.wal = wal;
        this.cow = cow;
        this.applier = applier;
        this.recoveryReport = report;
        this.nextVersion = pages.maxVersion() + 1;
    }

    public static StorageEngine open(Path dir) throws IOException {
        return open(dir, EngineConfig.full());
    }

    /** Opens (creating if needed) the database in {@code dir} and runs crash recovery. */
    public static StorageEngine open(Path dir, EngineConfig config) throws IOException {
        Files.createDirectories(dir);

        FileChannel lockChannel = FileChannel.open(dir.resolve(LOCK_FILE),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = lockChannel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;
        }
        if (lock == null) {
            lockChannel.close();
            throw new IOException("Database in " + dir + " is already open (single-writer engine)");
        }

        PageManager pm = null;
        WriteAheadLog log = null;
        try {
            pm = new PageManager(dir.resolve(DATA_FILE));
            DirSync.sync(dir);
            final PageManager pmRef = pm;
            CopyOnWriteUpdater cow = new CopyOnWriteUpdater(pmRef);
            RecoveryManager.PageApplier applier = config.useCow
                    ? cow::applyAll
                    : writes -> applyInPlace(pmRef, writes);

            RecoveryReport report = RecoveryReport.none();
            if (config.useWal) {
                log = new WriteAheadLog(dir.resolve(WAL_FILE));
                DirSync.sync(dir);       // make the new directory entries (data file, WAL) durable
                report = new RecoveryManager(pm, log, applier).recover();
                log.setNextLsn(pm.maxVersion() + 1);
            }
            return new StorageEngine(dir, config, lockChannel, lock, pm, log, cow, applier, report);
        } catch (IOException | RuntimeException e) {
            closeQuietly(log);
            closeQuietly(pm);
            try { lock.release(); } catch (IOException ignored) { }
            closeQuietly(lockChannel);
            throw e;
        }
    }

    // ------------------------------------------------------------------ API

    public synchronized Transaction begin() {
        ensureUsable();
        return new Transaction(this);
    }

    /** Convenience: a one-page transaction. */
    public void writePage(int pageId, byte[] data) throws IOException {
        begin().write(pageId, data).commit();
    }

    /** Returns the 4096 data bytes of a page, CRC-verified against what is on disk. */
    public synchronized byte[] readPage(int pageId) throws IOException {
        ensureUsable();
        pageReads++;
        return pages.readPage(pageId).getData();
    }

    public synchronized boolean pageExists(int pageId) {
        return pages.currentSlot(pageId) >= 0;
    }

    public synchronized List<Integer> pageIds() {
        return pages.pageIds();
    }

    /** Re-reads and re-verifies the whole data file. */
    public synchronized ScanReport verifyAll() throws IOException {
        ensureUsable();
        return pages.scan();
    }

    /** Empty the WAL now (all committed data is already safely in the data file). */
    public synchronized void checkpoint() throws IOException {
        ensureUsable();
        doCheckpoint();
    }

    /** Snapshot of the write-ahead log for tools/UI: generation, size and the intact records. */
    public record WalSnapshot(boolean enabled, long generation, long sizeBytes, long tornBytes,
                              List<LogRecord> records) {}

    public synchronized WalSnapshot walSnapshot() throws IOException {
        if (wal == null) {
            return new WalSnapshot(false, 0, 0, 0, List.of());
        }
        WriteAheadLog.WalScan scan = wal.readAll();
        return new WalSnapshot(true, wal.generation(), wal.size(), scan.tornBytes(), scan.records());
    }

    public RecoveryReport lastRecovery() {
        return recoveryReport;
    }

    public EngineConfig config() {
        return config;
    }

    public Path directory() {
        return dir;
    }

    /** Low-level access for tools, demos and tests. */
    public PageManager pageManager() {
        return pages;
    }

    public synchronized EngineStats stats() {
        long dataBytes = 0;
        try {
            dataBytes = pages.fileSize();
        } catch (IOException ignored) { }
        return new EngineStats(config.modeName(), commits, pagesWritten, pageReads, checkpoints,
                pages.crcFailures(), pages.fallbackReads(), wal == null ? 0 : wal.size(), dataBytes,
                pages.pageIds().size(), recoveryReport);
    }

    // ------------------------------------------------------------------ commit path

    synchronized void commit(Transaction tx) throws IOException {
        ensureUsable();
        Map<Integer, byte[]> writes = tx.writes();
        if (writes.isEmpty()) {
            return;
        }
        long txId = nextTxId++;
        try {
            List<PageWrite> toApply = new ArrayList<>(writes.size());

            if (config.useWal) {
                FaultInjector.checkpoint("WAL_BEFORE_APPEND");
                wal.append(LogRecord.Type.BEGIN, txId, -1, null);
                for (Map.Entry<Integer, byte[]> e : writes.entrySet()) {
                    long lsn = wal.append(LogRecord.Type.PAGE_WRITE, txId, e.getKey(), e.getValue());
                    toApply.add(new PageWrite(e.getKey(), lsn, e.getValue()));
                }
                FaultInjector.checkpoint("WAL_BEFORE_COMMIT_RECORD");
                wal.append(LogRecord.Type.COMMIT, txId, -1, null);
                FaultInjector.checkpoint("WAL_AFTER_COMMIT_BEFORE_SYNC");
                wal.sync();                                   // <- durability point
                FaultInjector.checkpoint("WAL_AFTER_SYNC");
            } else {
                for (Map.Entry<Integer, byte[]> e : writes.entrySet()) {
                    toApply.add(new PageWrite(e.getKey(), nextVersion++, e.getValue()));
                }
            }

            applier.apply(toApply);
            FaultInjector.checkpoint("APPLY_DONE_BEFORE_CHECKPOINT");

            commits++;
            pagesWritten += toApply.size();
            if (config.useWal && ++commitsSinceCheckpoint >= config.checkpointEveryCommits) {
                doCheckpoint();
            }
        } catch (IOException | RuntimeException e) {
            // The commit may be durable in the WAL but only partly applied. Refuse further work;
            // reopening the engine runs recovery and finishes the job.
            failed = true;
            throw e;
        }
    }

    private void doCheckpoint() throws IOException {
        if (!config.useWal) {
            return;
        }
        pages.sync();
        if (wal.size() > WriteAheadLog.HEADER_SIZE) {
            wal.reset();
            checkpoints++;
        }
        commitsSinceCheckpoint = 0;
    }

    /** Non-copy-on-write apply strategy (Milestones 1-4 behaviour): overwrite slot 0 in place. */
    private static void applyInPlace(PageManager pm, List<PageWrite> writes) throws IOException {
        for (PageWrite w : writes) {
            pm.writePageUnsynced(new Page(w.pageId(), w.version(), w.data()));
            FaultInjector.checkpoint("APPLY_AFTER_PAGE_WRITE");
        }
        FaultInjector.checkpoint("APPLY_BEFORE_SYNC");
        pm.sync();
    }

    // ------------------------------------------------------------------ lifecycle

    private void ensureUsable() {
        if (closed) {
            throw new IllegalStateException("engine is closed");
        }
        if (failed) {
            throw new IllegalStateException("a previous commit failed part-way; reopen the engine to run recovery");
        }
    }

    /** Clean shutdown: checkpoint (empty the WAL), flush, release the lock. */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        try {
            if (!failed) {
                doCheckpoint();
            }
            pages.sync();
        } finally {
            releaseResources();
        }
    }

    /**
     * For tests and benchmarks: drop all file handles WITHOUT checkpointing or flushing, so the
     * files stay exactly as they were - like the aftermath of a killed process.
     */
    public synchronized void simulateCrash() {
        if (!closed) {
            try {
                releaseResources();
            } catch (IOException ignored) { }
        }
    }

    private void releaseResources() throws IOException {
        closed = true;
        try {
            if (wal != null) wal.close();
            pages.close();
        } finally {
            try { lock.release(); } finally { lockChannel.close(); }
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try { c.close(); } catch (Exception ignored) { }
        }
    }
}
