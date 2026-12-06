package com.jatinprakash.minidb;

import com.jatinprakash.minidb.engine.StorageEngine;
import com.jatinprakash.minidb.storage.CorruptedPageException;
import com.jatinprakash.minidb.storage.Page;
import com.jatinprakash.minidb.storage.PageManager;
import com.jatinprakash.minidb.storage.PageNotFoundException;
import com.jatinprakash.minidb.wal.LogRecord;
import com.jatinprakash.minidb.wal.WriteAheadLog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Entry point of the whole project: a menu that runs every part (run this class from IntelliJ).
 * Also usable without the menu:  java -cp out com.jatinprakash.minidb.Main [demos|tests|matrix|stress|bench|shell|server|all]
 *
 * Demo of the whole engine, one section per milestone.
 *
 *   M1  page storage            M4  crash recovery
 *   M2  CRC32 corruption check  M5  copy-on-write
 *   M3  write-ahead log         M6  crash tests + benchmark (run via scripts/)
 *
 * The REAL kill -9 crash tests live in crashtest/CrashTestHarness (scripts/run-crash-tests.sh).
 * Here the on-disk state that such a crash leaves behind is recreated directly, so every step can be
 * watched in one quiet, deterministic run.
 */
public class Main {

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            dispatch(args[0], args.length > 1 ? args[1] : null);     // non-interactive: java Main tests
            return;
        }
        menu();
    }

    private static void menu() throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        while (true) {
            System.out.println();
            System.out.println("+----------------------------------------------------------------+");
            System.out.println("|  Mini DB Engine - crash-resistant storage engine (J. Prakash)  |");
            System.out.println("+----------------------------------------------------------------+");
            System.out.println("|  DEMOS                                                         |");
            System.out.println("|   1  Milestone 1+2  page storage + CRC32 corruption detection  |");
            System.out.println("|   2  Milestone 3    write-ahead log                            |");
            System.out.println("|   3  Milestone 4    crash recovery                             |");
            System.out.println("|   4  Milestone 5    copy-on-write                              |");
            System.out.println("|   5  All demos (1-4)                                           |");
            System.out.println("|  MILESTONE 6 - TESTING AND BENCHMARKING                        |");
            System.out.println("|   6  Component tests of every layer                            |");
            System.out.println("|   7  Crash tests: kill -9 at every write-path point (matrix)   |");
            System.out.println("|   8  Crash tests: random kill -9 stress                        |");
            System.out.println("|   9  Benchmark (write/read cost, CRC32 cost, recovery time)    |");
            System.out.println("|  TRY IT YOURSELF                                               |");
            System.out.println("|  10  Interactive shell (put / get / tx / corrupt / verify)     |");
            System.out.println("|  11  Start web backend for the frontend (Live Server page)     |");
            System.out.println("|   0  Exit                                                      |");
            System.out.println("+----------------------------------------------------------------+");
            System.out.print("Choose: ");
            System.out.flush();
            String line = in.readLine();
            if (line == null) {
                return;
            }
            line = line.trim();
            if (line.equals("0") || line.equalsIgnoreCase("q")) {
                return;
            }
            try {
                dispatch(line, null, in);
            } catch (Exception e) {
                System.out.println("ERROR: " + e);
            }
        }
    }

    private static void dispatch(String choice, String extra) throws Exception {
        dispatch(choice, extra, new BufferedReader(new InputStreamReader(System.in)));
    }

    private static void dispatch(String choice, String extra, BufferedReader in) throws Exception {
        Path root = Path.of("data", "demo");
        switch (choice.toLowerCase()) {
            case "1", "m1", "m2" -> { freshDemoDir(root); milestone1And2(root.resolve("m1-m2")); }
            case "2", "m3" -> { freshDemoDir(root); milestone3(root.resolve("m3")); }
            case "3", "m4" -> { freshDemoDir(root); milestone4(root.resolve("m4")); }
            case "4", "m5" -> { freshDemoDir(root); milestone5(root.resolve("m5")); }
            case "5", "demo", "demos" -> {
                freshDemoDir(root);
                milestone1And2(root.resolve("m1-m2"));
                milestone3(root.resolve("m3"));
                milestone4(root.resolve("m4"));
                milestone5(root.resolve("m5"));
            }
            case "6", "tests", "test" -> {
                heading("Milestone 6: component tests");
                int failed = com.jatinprakash.minidb.verify.SelfTests.runAll();
                System.out.println(failed == 0 ? "ALL TESTS PASSED" : failed + " TEST(S) FAILED");
            }
            case "7", "matrix", "crash" -> {
                heading("Milestone 6: kill -9 crash-point matrix");
                com.jatinprakash.minidb.crashtest.CrashTestHarness.run("matrix", 0);
            }
            case "8", "stress" -> {
                heading("Milestone 6: random kill -9 stress");
                int trials = extra != null ? Integer.parseInt(extra) : 30;
                com.jatinprakash.minidb.crashtest.CrashTestHarness.run("stress", trials);
            }
            case "9", "bench", "benchmark" -> {
                heading("Milestone 6: benchmark");
                com.jatinprakash.minidb.bench.Benchmark.main(extra != null ? new String[]{extra} : new String[]{"3000"});
            }
            case "10", "shell" -> Shell.run(Path.of(extra != null ? extra : "data/shell"), in);
            case "11", "server", "web" -> {
                heading("Web backend for the frontend");
                com.jatinprakash.minidb.web.ApiServer.runUntilEnter(in);
            }
            case "all" -> {
                dispatch("demos", null, in);
                dispatch("tests", null, in);
                dispatch("matrix", null, in);
                dispatch("stress", null, in);
                dispatch("bench", null, in);
            }
            default -> System.out.println("Unknown choice: " + choice);
        }
    }

    private static void freshDemoDir(Path root) throws IOException {
        deleteRecursively(root);
        Files.createDirectories(root);
    }

    // ------------------------------------------------------------------ M1 + M2

    private static void milestone1And2(Path dir) throws IOException {
        heading("Milestone 1 + 2: page storage and CRC32 checksums");
        Files.createDirectories(dir);
        Path file = dir.resolve("pages.data");

        try (PageManager pm = new PageManager(file)) {
            String[] sample = {
                    "Page 0: Hello from the Mini DB Engine!",
                    "Page 1: This is the basic storage layer.",
                    "Page 2: Now protected with CRC32 checksums."
            };
            for (int i = 0; i < sample.length; i++) {
                Page page = new Page(i, 1, sample[i].getBytes(StandardCharsets.UTF_8));
                pm.writePage(page);
                System.out.println("Wrote -> " + page);
            }
            for (int i = 0; i < sample.length; i++) {
                System.out.println("Read  -> " + pm.readPage(i));
            }

            System.out.println("\nFlipping one byte inside page 1 directly on disk (simulated corruption)...");
            flipByte(file, PageManager.slotOffset(1, 0) + Page.HEADER_SIZE + 5);
            try {
                pm.readPage(1);
                System.out.println("UNEXPECTED: corruption not detected");
            } catch (CorruptedPageException e) {
                System.out.println("Detected -> " + e.getMessage());
            }
            System.out.println("Page 0 is still fine -> " + pm.readPage(0));
        }
    }

    // ------------------------------------------------------------------ M3

    private static void milestone3(Path dir) throws IOException {
        heading("Milestone 3: write-ahead log");
        Files.createDirectories(dir);
        Path walFile = dir.resolve("demo.wal");

        try (WriteAheadLog wal = new WriteAheadLog(walFile)) {
            wal.append(LogRecord.Type.BEGIN, 1, -1, null);
            wal.append(LogRecord.Type.PAGE_WRITE, 1, 7, "balance=250".getBytes(StandardCharsets.UTF_8));
            wal.append(LogRecord.Type.COMMIT, 1, -1, null);
            wal.sync();
            System.out.println("Log after one committed transaction:");
            wal.readAll().records().forEach(r -> System.out.println("   " + r));
        }

        System.out.println("\nSimulating a crash in the middle of the next log write (30 garbage bytes at the end)...");
        try (RandomAccessFile raf = new RandomAccessFile(walFile.toFile(), "rw")) {
            raf.seek(raf.length());
            raf.write(new byte[30]);
            raf.getFD().sync();
        }
        try (WriteAheadLog wal = new WriteAheadLog(walFile)) {
            WriteAheadLog.WalScan scan = wal.readAll();
            System.out.println("Scan finds " + scan.records().size() + " intact records and "
                    + scan.tornBytes() + " torn bytes at the tail, which are ignored.");
        }
    }

    // ------------------------------------------------------------------ M4

    private static void milestone4(Path dir) throws IOException {
        heading("Milestone 4: crash recovery");
        try (StorageEngine e = StorageEngine.open(dir)) {
            e.writePage(0, text("balance=100"));
            System.out.println("Committed page 0 = \"balance=100\" (then a clean shutdown).");
        }

        System.out.println("\nNow the state a crash leaves behind:");
        System.out.println("  * a transaction that reached the log's COMMIT record but died before touching the data file");
        System.out.println("  * a second transaction that died BEFORE its COMMIT record");
        try (WriteAheadLog wal = new WriteAheadLog(dir.resolve(StorageEngine.WAL_FILE))) {
            wal.setNextLsn(1000);
            wal.append(LogRecord.Type.BEGIN, 10, -1, null);
            wal.append(LogRecord.Type.PAGE_WRITE, 10, 0, text("balance=250"));
            wal.append(LogRecord.Type.PAGE_WRITE, 10, 1, text("new account"));
            wal.append(LogRecord.Type.COMMIT, 10, -1, null);
            wal.append(LogRecord.Type.BEGIN, 11, -1, null);
            wal.append(LogRecord.Type.PAGE_WRITE, 11, 2, text("half-done transfer"));
            wal.sync();
        }

        System.out.println("\nRestarting the engine (Recovery Manager runs automatically)...");
        try (StorageEngine e = StorageEngine.open(dir)) {
            System.out.println("Recovery: " + e.lastRecovery().summary());
            System.out.println("Page 0 -> " + show(e.readPage(0)) + "   (committed change replayed)");
            System.out.println("Page 1 -> " + show(e.readPage(1)) + "   (page created by replay)");
            try {
                e.readPage(2);
                System.out.println("UNEXPECTED: uncommitted page exists");
            } catch (PageNotFoundException ex) {
                System.out.println("Page 2 -> does not exist        (uncommitted transaction discarded)");
            }
        }
    }

    // ------------------------------------------------------------------ M5

    private static void milestone5(Path dir) throws IOException {
        heading("Milestone 5: copy-on-write");
        try (StorageEngine e = StorageEngine.open(dir)) {
            e.writePage(0, text("version A"));
            e.writePage(0, text("version B"));
            PageManager pm = e.pageManager();
            System.out.println("Two updates of page 0 -> current copy is in slot " + pm.currentSlot(0)
                    + " (version " + pm.currentVersion(0) + "); the previous copy is still on disk in the other slot.");
        }

        System.out.println("\nSimulating a crash half-way through writing \"version C\" into the spare slot...");
        try (RandomAccessFile raf = new RandomAccessFile(dir.resolve(StorageEngine.DATA_FILE).toFile(), "rw")) {
            byte[] halfWritten = new byte[2000];
            java.util.Arrays.fill(halfWritten, (byte) 0x7F);
            raf.seek(PageManager.slotOffset(0, 0));
            raf.write(halfWritten);
        }

        try (StorageEngine e = StorageEngine.open(dir)) {
            System.out.println("After restart: " + e.verifyAll());
            System.out.println("Page 0 -> " + show(e.readPage(0)) + "   (old version fully intact - never overwritten in place)");
            e.writePage(0, text("version C"));
            System.out.println("Next update repairs the spare slot: " + e.verifyAll());
            System.out.println("Page 0 -> " + show(e.readPage(0)));
        }
    }

    // ------------------------------------------------------------------ M6

    private static void milestone6() {
        heading("Milestone 6: testing and benchmarking");
        System.out.println("Real kill -9 crash tests, comparison against a plain file, and benchmarks:");
        System.out.println("   scripts/run-tests.sh          unit/component tests of every layer");
        System.out.println("   scripts/run-crash-tests.sh    kill -9 at every point of the write path + random-kill stress");
        System.out.println("   scripts/run-benchmark.sh      write/read cost, CRC32 cost, recovery time");
        System.out.println("Results are written to results/ (already included from the last run).");
    }

    // ------------------------------------------------------------------ helpers

    private static void heading(String title) {
        System.out.println("\n==================================================================");
        System.out.println(" " + title);
        System.out.println("==================================================================");
    }

    private static byte[] text(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String show(byte[] data) {
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return "\"" + new String(data, 0, end, StandardCharsets.UTF_8) + "\"";
    }

    private static void flipByte(Path file, long offset) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.seek(offset);
            int original = raf.read();
            raf.seek(offset);
            raf.writeByte(original ^ 0xFF);
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (Files.exists(dir)) {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
