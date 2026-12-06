package com.jatinprakash.minidb.verify;

import com.jatinprakash.minidb.engine.EngineConfig;
import com.jatinprakash.minidb.engine.StorageEngine;
import com.jatinprakash.minidb.engine.Transaction;
import com.jatinprakash.minidb.recovery.RecoveryManager;
import com.jatinprakash.minidb.recovery.RecoveryReport;
import com.jatinprakash.minidb.storage.CorruptedPageException;
import com.jatinprakash.minidb.storage.Page;
import com.jatinprakash.minidb.storage.PageManager;
import com.jatinprakash.minidb.storage.PageNotFoundException;
import com.jatinprakash.minidb.storage.ScanReport;
import com.jatinprakash.minidb.wal.LogRecord;
import com.jatinprakash.minidb.wal.WriteAheadLog;
import com.jatinprakash.minidb.cow.CopyOnWriteUpdater;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Self-contained test suite for every layer (no JUnit needed - only a JDK).
 * Run: scripts/run-tests.sh   (exit code 0 = all passed)
 *
 * The crash tests that really kill -9 a process live in {@code CrashTestHarness}; the tests here
 * recreate the ON-DISK STATE such a crash leaves behind (half-written page, log without commit ...)
 * and check that the engine handles it.
 */
public final class SelfTests {

    private interface Body {
        void run() throws Exception;
    }

    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        System.exit(runAll() == 0 ? 0 : 1);
    }

    /** Runs every test; returns the number of failures (0 = all passed). */
    public static int runAll() throws Exception {
        passed = 0;
        failed = 0;
        // ---- Milestone 1: basic storage
        test("M1 page write/read round trip", SelfTests::pageRoundTrip);
        test("M1 reading a page that was never written -> PageNotFoundException", SelfTests::missingPage);
        test("M1 oversize data rejected", SelfTests::oversizeRejected);

        // ---- Milestone 2: CRC32
        test("M2 flipped bit is detected on read", SelfTests::bitFlipDetected);
        test("M2 short/torn page reported as corruption (no BufferUnderflowException)", SelfTests::shortPageDetected);
        test("M2 misdirected page (right data, wrong place) is detected", SelfTests::misdirectedPageDetected);
        test("M2 corrupt newest copy falls back to older intact copy and counts it", SelfTests::fallbackCounted);

        // ---- Milestone 3: WAL
        test("M3 WAL append / read back", SelfTests::walRoundTrip);
        test("M3 WAL torn tail is ignored", SelfTests::walTornTail);
        test("M3 WAL record with bad CRC stops the scan", SelfTests::walBadCrc);
        test("M3 WAL reset keeps LSNs increasing", SelfTests::walResetKeepsLsn);
        test("M3 records of an older log generation are ignored", SelfTests::walOldGenerationIgnored);
        test("M3 checkpoint bumps the log generation", SelfTests::walGenerationBumps);
        test("M3 damaged WAL header is refused, not silently reinterpreted", SelfTests::walHeaderDamageRefused);

        // ---- Milestone 4: recovery
        test("M4 committed WAL records are redone", SelfTests::recoveryRedo);
        test("M4 transaction without COMMIT is discarded", SelfTests::recoveryDiscardsIncomplete);
        test("M4 torn page slot is repaired from the WAL", SelfTests::recoveryRepairsTornPage);
        test("M4 recovery is idempotent (second run does nothing)", SelfTests::recoveryIdempotent);
        test("M4 stale WAL record does not overwrite newer page", SelfTests::recoverySkipsStale);
        test("M4 half-written WAL record at the tail is dropped and log stays usable", SelfTests::recoveryTornTailUsable);

        // ---- Milestone 5: copy-on-write
        test("M5 updates alternate between the two slots", SelfTests::cowAlternates);
        test("M5 torn new copy leaves the old version readable", SelfTests::cowTornKeepsOld);
        test("M5 next update repairs a torn slot", SelfTests::cowRepairsTornSlot);

        // ---- engine / transactions
        test("ENGINE write, close, reopen", SelfTests::engineReopen);
        test("ENGINE multi-page transaction commits atomically", SelfTests::txMultiPage);
        test("ENGINE aborted transaction leaves no trace", SelfTests::txAbort);
        test("ENGINE same page twice in one tx: last write wins", SelfTests::txSamePageTwice);
        test("ENGINE checkpoint empties the WAL", SelfTests::checkpointEmptiesWal);
        test("ENGINE second open of the same database is refused (single writer)", SelfTests::lockRefusesSecondOpen);
        test("ENGINE simulated crash (no checkpoint) then reopen keeps data", SelfTests::simulatedCrashKeepsData);
        test("ENGINE CRC_ONLY mode detects but cannot repair a torn page", SelfTests::crcOnlyDetectsOnly);
        test("ENGINE directory fsync helper is safe to call", SelfTests::dirSyncSafe);
        test("ENGINE WAL snapshot shows the records of committed transactions", SelfTests::walSnapshotWorks);

        System.out.println();
        System.out.println("Result: " + passed + " passed, " + failed + " failed");
        return failed;
    }

    // =====================================================================================
    // Milestone 1
    // =====================================================================================

    private static void pageRoundTrip() throws Exception {
        withDir(dir -> {
            try (PageManager pm = new PageManager(dir.resolve("d"))) {
                for (int i = 0; i < 5; i++) {
                    pm.writePage(new Page(i, 7L + i, text("page " + i)));
                }
                for (int i = 0; i < 5; i++) {
                    Page p = pm.readPage(i);
                    check(p.getVersion() == 7L + i, "version");
                    check(str(p.getData()).equals("page " + i), "content");
                }
            }
            try (PageManager pm = new PageManager(dir.resolve("d"))) { // survives reopen
                check(str(pm.readPage(3).getData()).equals("page 3"), "content after reopen");
            }
        });
    }

    private static void missingPage() throws Exception {
        withDir(dir -> {
            try (PageManager pm = new PageManager(dir.resolve("d"))) {
                expect(PageNotFoundException.class, () -> pm.readPage(0));
                pm.writePage(new Page(2, text("x")));
                expect(PageNotFoundException.class, () -> pm.readPage(1));
            }
        });
    }

    private static void oversizeRejected() throws Exception {
        try {
            new Page(0, new byte[Page.PAGE_SIZE + 1]);
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    // =====================================================================================
    // Milestone 2
    // =====================================================================================

    private static void bitFlipDetected() throws Exception {
        withDir(dir -> {
            Path file = dir.resolve("d");
            try (PageManager pm = new PageManager(file)) {
                pm.writePage(new Page(1, text("important")));
                flipByte(file, PageManager.slotOffset(1, 0) + Page.HEADER_SIZE + 3);
                CorruptedPageException e = expect(CorruptedPageException.class, () -> pm.readPage(1));
                check(e.getPageId() == 1, "page id in exception");
                check(e.getExpectedChecksum() != e.getActualChecksum(), "checksums differ");
            }
        });
    }

    private static void shortPageDetected() throws Exception {
        withDir(dir -> {
            Path file = dir.resolve("d");
            try (PageManager pm = new PageManager(file)) {
                pm.writePage(new Page(0, text("complete")));
            }
            // simulate a crash that left only part of the (single) slot on disk
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
                raf.setLength(Page.TOTAL_PAGE_SIZE / 2);
            }
            try (PageManager pm = new PageManager(file)) {                       // must not throw on open
                expect(CorruptedPageException.class, () -> pm.readPage(0));       // ... and not BufferUnderflow
            }
        });
    }

    private static void misdirectedPageDetected() throws Exception {
        withDir(dir -> {
            Path file = dir.resolve("d");
            byte[] slot1;
            try (PageManager pm = new PageManager(file)) {
                pm.writePage(new Page(1, text("belongs to page 1")));
                pm.writePage(new Page(2, text("belongs to page 2")));
            }
            // copy the intact image of page 1 over page 2's slot
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
                byte[] img = new byte[Page.TOTAL_PAGE_SIZE];
                raf.seek(PageManager.slotOffset(1, 0));
                raf.readFully(img);
                raf.seek(PageManager.slotOffset(2, 0));
                raf.write(img);
            }
            try (PageManager pm = new PageManager(file)) {
                check(str(pm.readPage(1).getData()).equals("belongs to page 1"), "page 1 fine");
                CorruptedPageException e = expect(CorruptedPageException.class, () -> pm.readPage(2));
                check(e.getMessage().contains("misdirected"), "message mentions misdirected write: " + e.getMessage());
            }
        });
    }

    private static void fallbackCounted() throws Exception {
        withDir(dir -> {
            Path file = dir.resolve("d");
            try (PageManager pm = new PageManager(file)) {
                CopyOnWriteUpdater cow = new CopyOnWriteUpdater(pm);
                cow.update(0, 1, text("old"));
                cow.update(0, 2, text("new"));
                check(pm.currentSlot(0) == 1, "new copy in slot 1");
                flipByte(file, PageManager.slotOffset(0, 1) + Page.HEADER_SIZE);       // rot in the newest copy
                Page p = pm.readPage(0);
                check(str(p.getData()).equals("old"), "older intact copy served");
                check(pm.fallbackReads() == 1 && pm.crcFailures() == 1, "fallback + crc failure counted");
            }
        });
    }

    // =====================================================================================
    // Milestone 3
    // =====================================================================================

    private static void walRoundTrip() throws Exception {
        withDir(dir -> {
            try (WriteAheadLog wal = new WriteAheadLog(dir.resolve("w"))) {
                long l1 = wal.append(LogRecord.Type.BEGIN, 1, -1, null);
                long l2 = wal.append(LogRecord.Type.PAGE_WRITE, 1, 5, text("hello"));
                long l3 = wal.append(LogRecord.Type.COMMIT, 1, -1, null);
                wal.sync();
                check(l1 < l2 && l2 < l3, "LSNs increase");
                WriteAheadLog.WalScan scan = wal.readAll();
                check(scan.records().size() == 3, "3 records");
                check(scan.tornBytes() == 0, "no torn bytes");
                LogRecord r = scan.records().get(1);
                check(r.type() == LogRecord.Type.PAGE_WRITE && r.pageId() == 5 && str(r.data()).equals("hello"), "payload");
            }
        });
    }

    private static void walTornTail() throws Exception {
        withDir(dir -> {
            Path f = dir.resolve("w");
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                wal.append(LogRecord.Type.BEGIN, 1, -1, null);
                wal.append(LogRecord.Type.PAGE_WRITE, 1, 0, text("first"));
                wal.sync();
            }
            long goodSize = Files.size(f);
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                wal.append(LogRecord.Type.PAGE_WRITE, 1, 1, new byte[3000]);
            }
            try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "rw")) {
                raf.setLength(goodSize + 1500);                       // cut the last record in half
            }
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                WriteAheadLog.WalScan scan = wal.readAll();
                check(scan.records().size() == 2, "only the 2 intact records survive, got " + scan.records().size());
                check(scan.validEnd() == goodSize, "valid end at last intact record");
                check(scan.tornBytes() == 1500, "torn bytes reported: " + scan.tornBytes());
            }
        });
    }

    private static void walBadCrc() throws Exception {
        withDir(dir -> {
            Path f = dir.resolve("w");
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                wal.append(LogRecord.Type.BEGIN, 1, -1, null);
                wal.append(LogRecord.Type.PAGE_WRITE, 1, 0, text("second record"));
                wal.append(LogRecord.Type.COMMIT, 1, -1, null);
                wal.sync();
            }
            long firstLen = 8 + 33;   // frame of the BEGIN record: 8-byte frame header + 33-byte payload header
            flipByte(f, WriteAheadLog.HEADER_SIZE + firstLen + 8 + 33 + 2);      // inside record 2's data
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                WriteAheadLog.WalScan scan = wal.readAll();
                check(scan.records().size() == 1, "scan stops at the corrupt record, got " + scan.records().size());
            }
        });
    }

    private static void walResetKeepsLsn() throws Exception {
        withDir(dir -> {
            try (WriteAheadLog wal = new WriteAheadLog(dir.resolve("w"))) {
                long a = wal.append(LogRecord.Type.BEGIN, 1, -1, null);
                wal.reset();
                check(wal.readAll().records().isEmpty(), "log empty after reset");
                check(wal.size() == WriteAheadLog.HEADER_SIZE, "only header left");
                long b = wal.append(LogRecord.Type.BEGIN, 2, -1, null);
                check(b > a, "LSN continues after reset");
            }
        });
    }

    private static void walOldGenerationIgnored() throws Exception {
        withDir(dir -> {
            Path f = dir.resolve("w");
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                wal.append(LogRecord.Type.BEGIN, 1, -1, null);
                wal.append(LogRecord.Type.PAGE_WRITE, 1, 0, text("old life"));
                wal.append(LogRecord.Type.COMMIT, 1, -1, null);
                wal.sync();
            }
            // Simulate a file system that did NOT persist the truncation of the checkpoint: the header
            // already says "generation 2" but the old generation-1 records are still in the file.
            ByteBuffer h = ByteBuffer.allocate(WriteAheadLog.HEADER_SIZE);
            h.putInt(0x4D57414C).putInt(2).putLong(2L);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(h.array(), 0, WriteAheadLog.HEADER_SIZE - 4);
            h.putInt((int) crc.getValue());
            try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "rw")) {
                raf.seek(0);
                raf.write(h.array());
            }
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                check(wal.generation() == 2, "header generation read: " + wal.generation());
                check(wal.readAll().records().isEmpty(), "stale generation-1 records must not be replayed");
            }
        });
    }

    private static void walGenerationBumps() throws Exception {
        withDir(dir -> {
            Path f = dir.resolve("w");
            long g1;
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                g1 = wal.generation();
                wal.append(LogRecord.Type.BEGIN, 1, -1, null);
                wal.reset();
                check(wal.generation() == g1 + 1, "generation bumped by checkpoint");
                wal.append(LogRecord.Type.BEGIN, 2, -1, null);
                wal.sync();
            }
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                check(wal.generation() == g1 + 1, "generation persisted");
                check(wal.readAll().records().size() == 1, "only the new record");
            }
        });
    }

    private static void walHeaderDamageRefused() throws Exception {
        withDir(dir -> {
            Path f = dir.resolve("w");
            try (WriteAheadLog wal = new WriteAheadLog(f)) {
                wal.append(LogRecord.Type.BEGIN, 1, -1, null);
                wal.sync();
            }
            flipByte(f, 10);                                       // inside the generation field
            expect(IOException.class, () -> new WriteAheadLog(f).close());
        });
    }

    // =====================================================================================
    // Milestone 4
    // =====================================================================================

    /** Writes a transaction into the WAL only (as if the process died right after the commit fsync). */
    private static void logOnly(Path dir, long tx, boolean commit, Object... pageAndText) throws IOException {
        try (WriteAheadLog wal = new WriteAheadLog(dir.resolve(StorageEngine.WAL_FILE))) {
            wal.setNextLsn(1000 + tx * 10);
            wal.append(LogRecord.Type.BEGIN, tx, -1, null);
            for (int i = 0; i < pageAndText.length; i += 2) {
                wal.append(LogRecord.Type.PAGE_WRITE, tx, (Integer) pageAndText[i], text((String) pageAndText[i + 1]));
            }
            if (commit) {
                wal.append(LogRecord.Type.COMMIT, tx, -1, null);
            }
            wal.sync();
        }
    }

    private static void recoveryRedo() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("v1"));
            }
            logOnly(dir, 1, true, 0, "v2-from-wal", 1, "brand-new-page");
            try (StorageEngine e = StorageEngine.open(dir)) {
                RecoveryReport r = e.lastRecovery();
                check(r.committedTransactions() == 1 && r.pagesRedone() == 2, "redo report: " + r);
                check(str(e.readPage(0)).equals("v2-from-wal"), "page 0 redone");
                check(str(e.readPage(1)).equals("brand-new-page"), "page 1 created by redo");
            }
        });
    }

    private static void recoveryDiscardsIncomplete() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("committed"));
            }
            logOnly(dir, 2, false, 0, "never-committed", 5, "ghost");
            try (StorageEngine e = StorageEngine.open(dir)) {
                check(e.lastRecovery().incompleteTransactions() == 1, "1 incomplete tx: " + e.lastRecovery());
                check(e.lastRecovery().pagesRedone() == 0, "nothing redone");
                check(str(e.readPage(0)).equals("committed"), "old value intact");
                expect(PageNotFoundException.class, () -> e.readPage(5));
            }
        });
    }

    private static void recoveryRepairsTornPage() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("old"));               // lives in slot 0
            }
            // crash while applying "new": the WAL has the commit, slot 1 holds only half a page
            logOnly(dir, 1, true, 0, "new");
            Page half = new Page(0, 1001 + 1, text("new"));
            writeHalfPage(dir.resolve(StorageEngine.DATA_FILE), half, 1);
            try (StorageEngine e = StorageEngine.open(dir)) {
                check(e.lastRecovery().corruptSlotsAtOpen() == 1, "torn slot noticed: " + e.lastRecovery());
                check(e.lastRecovery().pagesRedone() == 1, "page redone: " + e.lastRecovery());
                check(str(e.readPage(0)).equals("new"), "new version restored");
                check(e.verifyAll().corruptSlots() == 0, "no corrupt slots left");
            }
        });
    }

    private static void recoveryIdempotent() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("v1"));
            }
            logOnly(dir, 1, true, 0, "v2");
            try (StorageEngine e = StorageEngine.open(dir)) {
                check(e.lastRecovery().pagesRedone() == 1, "first recovery redoes");
            }
            try (StorageEngine e = StorageEngine.open(dir)) {
                check(e.lastRecovery().nothingToDo(), "second recovery has nothing to do: " + e.lastRecovery());
                check(str(e.readPage(0)).equals("v2"), "value stays");
            }
        });
    }

    private static void recoverySkipsStale() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                for (int i = 0; i < 5; i++) {
                    e.writePage(0, text("current-" + i));       // versions climb
                }
                e.simulateCrash();                              // WAL keeps the old records (checkpoint every 32)
            }
            try (StorageEngine e = StorageEngine.open(dir)) {
                RecoveryReport r = e.lastRecovery();
                check(r.pagesRedone() == 0 && r.recordsSkipped() >= 1, "old records skipped: " + r);
                check(str(e.readPage(0)).equals("current-4"), "newest value wins");
            }
        });
    }

    private static void recoveryTornTailUsable() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("base"));
            }
            logOnly(dir, 1, true, 0, "committed-change");
            Path wal = dir.resolve(StorageEngine.WAL_FILE);
            long good = Files.size(wal);
            try (WriteAheadLog w = new WriteAheadLog(wal)) {           // a later tx whose record is cut in half
                w.append(LogRecord.Type.PAGE_WRITE, 9, 3, new byte[2000]);
            }
            try (RandomAccessFile raf = new RandomAccessFile(wal.toFile(), "rw")) {
                raf.setLength(good + 700);
            }
            try (StorageEngine e = StorageEngine.open(dir)) {
                check(e.lastRecovery().tornTailBytesDiscarded() == 700, "torn tail dropped: " + e.lastRecovery());
                check(str(e.readPage(0)).equals("committed-change"), "committed part recovered");
                e.writePage(4, text("works after recovery"));
            }
            try (StorageEngine e = StorageEngine.open(dir)) {
                check(str(e.readPage(4)).equals("works after recovery"), "engine fully usable afterwards");
            }
        });
    }

    // =====================================================================================
    // Milestone 5
    // =====================================================================================

    private static void cowAlternates() throws Exception {
        withDir(dir -> {
            try (PageManager pm = new PageManager(dir.resolve("d"))) {
                CopyOnWriteUpdater cow = new CopyOnWriteUpdater(pm);
                cow.update(0, 1, text("a"));
                check(pm.currentSlot(0) == 0, "first copy in slot 0");
                cow.update(0, 2, text("b"));
                check(pm.currentSlot(0) == 1, "second copy in slot 1");
                check(pm.readSlot(0, 0).state == PageManager.SlotState.VALID, "old copy untouched");
                cow.update(0, 3, text("c"));
                check(pm.currentSlot(0) == 0, "third copy back in slot 0");
                check(str(pm.readPage(0).getData()).equals("c") && pm.currentVersion(0) == 3, "latest visible");
            }
        });
    }

    private static void cowTornKeepsOld() throws Exception {
        withDir(dir -> {
            Path file = dir.resolve("d");
            try (PageManager pm = new PageManager(file)) {
                new CopyOnWriteUpdater(pm).update(0, 1, text("old-version"));
            }
            writeHalfPage(file, new Page(0, 2, text("new-version")), 1);  // crash mid-copy
            try (PageManager pm = new PageManager(file)) {
                check(pm.corruptSlotCount() == 1, "torn copy noticed");
                check(str(pm.readPage(0).getData()).equals("old-version"), "old version still fully readable");
                check(pm.unrecoverablePageCount() == 0, "page not lost");
            }
        });
    }

    private static void cowRepairsTornSlot() throws Exception {
        withDir(dir -> {
            Path file = dir.resolve("d");
            try (PageManager pm = new PageManager(file)) {
                new CopyOnWriteUpdater(pm).update(0, 1, text("old"));
            }
            writeHalfPage(file, new Page(0, 2, text("torn")), 1);
            try (PageManager pm = new PageManager(file)) {
                new CopyOnWriteUpdater(pm).update(0, 3, text("fresh"));       // overwrites the torn slot
                check(str(pm.readPage(0).getData()).equals("fresh"), "fresh version");
                check(pm.corruptSlotCount() == 0, "torn slot repaired");
            }
        });
    }

    // =====================================================================================
    // Engine / transactions
    // =====================================================================================

    private static void engineReopen() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                for (int i = 0; i < 10; i++) {
                    e.writePage(i, text("row " + i));
                }
                e.writePage(3, text("row 3 updated"));
            }
            try (StorageEngine e = StorageEngine.open(dir)) {
                check(e.pageIds().size() == 10, "10 pages");
                check(str(e.readPage(3)).equals("row 3 updated"), "update persisted");
                check(str(e.readPage(9)).equals("row 9"), "others persisted");
                check(e.lastRecovery().nothingToDo(), "clean shutdown -> nothing to recover");
            }
        });
    }

    private static void txMultiPage() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                Transaction tx = e.begin();
                tx.write(0, text("a")).write(1, text("b")).write(2, text("c"));
                tx.commit();
                check(str(e.readPage(0)).equals("a") && str(e.readPage(1)).equals("b")
                        && str(e.readPage(2)).equals("c"), "all three pages visible");
                check(e.stats().commits() == 1 && e.stats().pagesWritten() == 3, "stats");
            }
        });
    }

    private static void txAbort() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("kept"));
                Transaction tx = e.begin();
                tx.write(0, text("discarded")).write(1, text("discarded"));
                tx.abort();
                check(str(e.readPage(0)).equals("kept"), "old value kept");
                check(!e.pageExists(1), "page 1 not created");
            }
        });
    }

    private static void txSamePageTwice() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.begin().write(0, text("first")).write(0, text("second")).commit();
                check(str(e.readPage(0)).equals("second"), "last write wins");
            }
        });
    }

    private static void checkpointEmptiesWal() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("x"));
                check(e.stats().walBytes() > WriteAheadLog.HEADER_SIZE, "WAL has content before checkpoint");
                e.checkpoint();
                check(e.stats().walBytes() == WriteAheadLog.HEADER_SIZE, "WAL empty after checkpoint");
                check(e.stats().checkpoints() == 1, "counted");
            }
        });
    }

    private static void lockRefusesSecondOpen() throws Exception {
        withDir(dir -> {
            try (StorageEngine first = StorageEngine.open(dir)) {
                try {
                    StorageEngine.open(dir).close();
                    throw new AssertionError("second open should have been refused");
                } catch (IOException expected) {
                    check(expected.getMessage().contains("already open"), expected.getMessage());
                }
                first.writePage(0, text("still works"));
            }
            try (StorageEngine again = StorageEngine.open(dir)) {          // lock released after close
                check(str(again.readPage(0)).equals("still works"), "reopen after close ok");
            }
        });
    }

    private static void simulatedCrashKeepsData() throws Exception {
        withDir(dir -> {
            StorageEngine e = StorageEngine.open(dir);
            for (int i = 0; i < 20; i++) {
                e.writePage(i % 4, text("gen " + i));
            }
            e.simulateCrash();
            try (StorageEngine r = StorageEngine.open(dir)) {
                check(str(r.readPage(3)).equals("gen 19"), "latest data present");
                check(str(r.readPage(0)).equals("gen 16"), "latest data present");
            }
        });
    }

    private static void crcOnlyDetectsOnly() throws Exception {
        withDir(dir -> {
            EngineConfig cfg = EngineConfig.crcOnly();
            byte[] oldFull = new byte[Page.PAGE_SIZE];
            byte[] newFull = new byte[Page.PAGE_SIZE];
            Arrays.fill(oldFull, (byte) 'o');
            Arrays.fill(newFull, (byte) 'n');           // full pages, so the two halves really differ
            try (StorageEngine e = StorageEngine.open(dir, cfg)) {
                e.writePage(0, oldFull);
            }
            writeHalfPage(dir.resolve(StorageEngine.DATA_FILE), new Page(0, 5, newFull), 0);  // torn in-place write
            try (StorageEngine e = StorageEngine.open(dir, cfg)) {
                expect(CorruptedPageException.class, () -> e.readPage(0));      // detected...
                ScanReport rep = e.verifyAll();
                check(rep.unrecoverablePages() == 1, "... but the page is lost: " + rep);
            }
        });
    }

    private static void dirSyncSafe() throws Exception {
        withDir(dir -> {
            com.jatinprakash.minidb.storage.DirSync.sync(dir);
            com.jatinprakash.minidb.storage.DirSync.sync(dir.resolve("does-not-exist"));   // must not throw either
        });
    }

    private static void walSnapshotWorks() throws Exception {
        withDir(dir -> {
            try (StorageEngine e = StorageEngine.open(dir)) {
                e.writePage(0, text("a"));
                e.writePage(1, text("b"));
                StorageEngine.WalSnapshot snap = e.walSnapshot();
                check(snap.enabled() && snap.records().size() == 6, "2 tx x (BEGIN,PAGE_WRITE,COMMIT): " + snap.records());
                e.checkpoint();
                check(e.walSnapshot().records().isEmpty(), "empty after checkpoint");
                check(e.walSnapshot().generation() == snap.generation() + 1, "generation bumped");
            }
        });
    }

    // =====================================================================================
    // helpers
    // =====================================================================================

    private static void test(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("PASS  " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL  " + name + "\n        -> " + t);
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(4, st.length); i++) {
                System.out.println("           at " + st[i]);
            }
        }
    }

    private interface Dirs {
        void run(Path dir) throws Exception;
    }

    private static void withDir(Dirs body) throws Exception {
        Path dir = Files.createTempDirectory("minidb-test-");
        try {
            body.run(dir);
        } finally {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private interface Throwing {
        void run() throws Exception;
    }

    private static <T extends Throwable> T expect(Class<T> type, Throwing body) {
        try {
            body.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
            throw new AssertionError("expected " + type.getSimpleName() + " but got " + t, t);
        }
        throw new AssertionError("expected " + type.getSimpleName() + " but nothing was thrown");
    }

    private static byte[] text(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] data) {
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    private static void flipByte(Path file, long offset) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.seek(offset);
            int b = raf.read();
            raf.seek(offset);
            raf.writeByte(b ^ 0xFF);
        }
    }

    /** Writes only the first half of {@code page}'s on-disk image into the given slot - a torn write. */
    private static void writeHalfPage(Path dataFile, Page page, int slot) throws Exception {
        java.lang.reflect.Method m = Page.class.getDeclaredMethod("toDiskBuffer");
        m.setAccessible(true);
        ByteBuffer full = (ByteBuffer) m.invoke(page);
        byte[] half = Arrays.copyOf(full.array(), Page.TOTAL_PAGE_SIZE / 2);
        try (RandomAccessFile raf = new RandomAccessFile(dataFile.toFile(), "rw")) {
            raf.seek(PageManager.slotOffset(page.getPageId(), slot));
            raf.write(half);
        }
    }
}
