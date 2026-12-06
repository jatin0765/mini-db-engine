package com.jatinprakash.minidb.recovery;

import com.jatinprakash.minidb.fault.FaultInjector;
import com.jatinprakash.minidb.storage.PageManager;
import com.jatinprakash.minidb.storage.PageWrite;
import com.jatinprakash.minidb.wal.LogRecord;
import com.jatinprakash.minidb.wal.WriteAheadLog;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Milestone 4 - Crash Recovery, run every time the engine starts.
 *
 * Because the engine follows "log first, data second" and never writes uncommitted data into the
 * data file, a redo-only algorithm is enough:
 * <ol>
 *   <li><b>Scan</b> the WAL up to the first incomplete/corrupt record; drop that torn tail.</li>
 *   <li><b>Analyse</b>: a transaction is COMMITTED if its COMMIT record is in the intact part of the log,
 *       otherwise it was cut off by the crash and is ignored (nothing of it ever reached the data file).</li>
 *   <li><b>Redo</b>: for every committed page record whose version is newer than the page currently on
 *       disk, write the logged page image again (through the same copy-on-write path). Older/equal
 *       records are skipped, which makes recovery idempotent - a crash DURING recovery is harmless,
 *       the next start simply redoes the remaining work.</li>
 *   <li><b>Checkpoint</b>: fsync the data file and empty the log.</li>
 * </ol>
 * Torn page slots found at open time are repaired implicitly: their page has a committed record in
 * the log (that is why it was being written), so step 3 rewrites them.
 */
public class RecoveryManager {

    /** How recovered pages get written back (copy-on-write or in-place, chosen by the engine). */
    @FunctionalInterface
    public interface PageApplier {
        void apply(List<PageWrite> writes) throws IOException;
    }

    private final PageManager pages;
    private final WriteAheadLog wal;
    private final PageApplier applier;

    public RecoveryManager(PageManager pages, WriteAheadLog wal, PageApplier applier) {
        this.pages = pages;
        this.wal = wal;
        this.applier = applier;
    }

    public RecoveryReport recover() throws IOException {
        long t0 = System.nanoTime();
        int corruptSlotsAtOpen = pages.corruptSlotCount();

        // 1. scan
        WriteAheadLog.WalScan scan = wal.readAll();
        long torn = scan.tornBytes();
        if (torn > 0) {
            wal.truncate(scan.validEnd());
            FaultInjector.checkpoint("RECOVERY_AFTER_TAIL_TRUNCATE");
        }

        // 2. analyse
        Set<Long> seen = new HashSet<>();
        Set<Long> committed = new HashSet<>();
        long maxLsn = 0;
        for (LogRecord r : scan.records()) {
            maxLsn = Math.max(maxLsn, r.lsn());
            if (r.type() == LogRecord.Type.COMMIT) {
                committed.add(r.txId());
            } else {
                seen.add(r.txId());
            }
        }
        int incomplete = 0;
        for (Long tx : seen) {
            if (!committed.contains(tx)) {
                incomplete++;
            }
        }

        // 3. redo: keep only the newest committed image per page, skip what is already on disk
        Map<Integer, PageWrite> latest = new LinkedHashMap<>();
        int committedPageRecords = 0;
        for (LogRecord r : scan.records()) {
            if (r.type() == LogRecord.Type.PAGE_WRITE && committed.contains(r.txId())) {
                committedPageRecords++;
                latest.put(r.pageId(), new PageWrite(r.pageId(), r.lsn(), r.data()));
            }
        }
        List<PageWrite> toApply = new java.util.ArrayList<>();
        for (PageWrite w : latest.values()) {
            if (pages.currentVersion(w.pageId()) < w.version()) {
                toApply.add(w);
            }
        }
        if (!toApply.isEmpty()) {
            applier.apply(toApply);
            pages.sync();
        }
        int redone = toApply.size();
        int skipped = committedPageRecords - redone;

        // 4. checkpoint
        wal.setNextLsn(Math.max(maxLsn, pages.maxVersion()) + 1);
        FaultInjector.checkpoint("RECOVERY_BEFORE_CHECKPOINT");
        if (scan.validEnd() > WriteAheadLog.HEADER_SIZE) {
            wal.reset();
        }

        return new RecoveryReport(scan.records().size(), committed.size(), incomplete, redone, skipped,
                torn, corruptSlotsAtOpen, pages.unrecoverablePageCount(), System.nanoTime() - t0);
    }
}
