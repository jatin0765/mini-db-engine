package com.jatinprakash.minidb.bench;

import com.jatinprakash.minidb.baseline.PlainFileStore;
import com.jatinprakash.minidb.engine.EngineConfig;
import com.jatinprakash.minidb.engine.StorageEngine;
import com.jatinprakash.minidb.recovery.RecoveryReport;
import com.jatinprakash.minidb.storage.Page;
import com.jatinprakash.minidb.wal.LogRecord;
import com.jatinprakash.minidb.wal.WriteAheadLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Milestone 6 - benchmarking: what does crash protection cost, and how fast is recovery?
 *
 *   1. write latency / throughput   plain file  vs  +CRC  vs  +WAL  vs  +CoW  vs  full engine
 *   2. read latency / throughput    plain file  vs  CRC-verified reads
 *   3. CRC32 raw speed
 *   4. recovery time                as a function of the amount of un-checkpointed WAL
 *
 * Usage: Benchmark [writeOps]      -> prints and writes results/benchmark_results.md
 */
public final class Benchmark {

    private static final int PAGE_UNIVERSE = 256;

    private interface Store extends AutoCloseable {
        void write(int pageId, byte[] data) throws IOException;
        byte[] read(int pageId) throws IOException;
        @Override void close() throws IOException;
    }

    private static Store plain(Path dir, boolean fsync) throws IOException {
        Files.createDirectories(dir);
        PlainFileStore s = new PlainFileStore(dir.resolve("plain.data"), fsync);
        return new Store() {
            public void write(int id, byte[] d) throws IOException { s.writePages(Map.of(id, d)); }
            public byte[] read(int id) throws IOException { return s.readPage(id); }
            public void close() throws IOException { s.close(); }
        };
    }

    private static Store engine(Path dir, EngineConfig cfg) throws IOException {
        StorageEngine e = StorageEngine.open(dir, cfg);
        return new Store() {
            public void write(int id, byte[] d) throws IOException { e.writePage(id, d); }
            public byte[] read(int id) throws IOException { return e.readPage(id); }
            public void close() throws IOException { e.close(); }
        };
    }

    public static void main(String[] args) throws Exception {
        int writeOps = args.length > 0 ? Integer.parseInt(args[0]) : 3000;
        Path work = Path.of("data", "bench-work");
        deleteRecursively(work);
        Files.createDirectories(work);

        StringBuilder md = new StringBuilder();
        md.append("# Benchmark results (Milestone 6)\n\n");
        md.append("Generated ").append(LocalDate.now()).append(". Machine: ").append(System.getProperty("os.name"))
                .append(", ").append(Runtime.getRuntime().availableProcessors()).append(" CPUs, Java ")
                .append(System.getProperty("java.version")).append(", work dir on file system `")
                .append(fsType(work)).append("`. Absolute numbers depend heavily on the disk (especially fsync); ")
                .append("compare the rows with each other, and re-run `scripts/run-benchmark.sh` on your own machine.\n\n");

        try {
            writeAndRead(work, writeOps, md);
            crcSpeed(md);
            recovery(work, md);
        } finally {
            deleteRecursively(work);
        }

        Files.createDirectories(Path.of("results"));
        Files.writeString(Path.of("results", "benchmark_results.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.println("\nWritten: results/benchmark_results.md");
    }

    // =====================================================================================
    // 1 + 2: write and read
    // =====================================================================================

    private static void writeAndRead(Path work, int ops, StringBuilder md) throws Exception {
        System.out.println("=== Write / read performance (" + ops + " single-page writes, 256-page database) ===");
        Map<String, java.util.concurrent.Callable<Store>> stores = new LinkedHashMap<>();
        stores.put("Plain file, no fsync", () -> plain(work.resolve("w1"), false));
        stores.put("Plain file + fsync", () -> plain(work.resolve("w2"), true));
        stores.put("CRC32 only (in-place, fsync)", () -> engine(work.resolve("w3"), EngineConfig.crcOnly()));
        stores.put("CRC32 + Copy-on-Write", () -> engine(work.resolve("w4"), EngineConfig.cowOnly()));
        stores.put("CRC32 + WAL (in-place)", () -> engine(work.resolve("w5"), EngineConfig.walOnly()));
        stores.put("FULL: WAL + Recovery + CoW + CRC32", () -> engine(work.resolve("w6"), EngineConfig.full()));

        byte[][] payloads = new byte[16][];
        Random rnd = new Random(7);
        for (int i = 0; i < payloads.length; i++) {
            payloads[i] = new byte[Page.PAGE_SIZE];
            rnd.nextBytes(payloads[i]);
        }

        md.append("## 1. Write performance\n\n");
        md.append("Each operation rewrites one random page of a 256-page database and waits until it is committed ")
                .append("(fsync where the mode has one).\n\n");
        md.append("| Mode | writes/s | avg latency | p50 | p99 |\n|---|---|---|---|---|\n");
        StringBuilder readRows = new StringBuilder();

        for (Map.Entry<String, java.util.concurrent.Callable<Store>> e : stores.entrySet()) {
            try (Store s = e.getValue().call()) {
                for (int p = 0; p < PAGE_UNIVERSE; p++) {          // populate
                    s.write(p, payloads[p % payloads.length]);
                }
                Random r = new Random(1);
                for (int i = 0; i < Math.min(300, ops); i++) {       // warm-up
                    s.write(r.nextInt(PAGE_UNIVERSE), payloads[i % payloads.length]);
                }
                long[] lat = new long[ops];
                long start = System.nanoTime();
                for (int i = 0; i < ops; i++) {
                    int page = r.nextInt(PAGE_UNIVERSE);
                    byte[] data = payloads[i % payloads.length];
                    long t0 = System.nanoTime();
                    s.write(page, data);
                    lat[i] = System.nanoTime() - t0;
                }
                long total = System.nanoTime() - start;
                Arrays.sort(lat);
                double opsPerSec = ops / (total / 1e9);
                md.append(String.format("| %s | %,.0f | %s | %s | %s |%n", e.getKey(), opsPerSec,
                        us(total / (double) ops), us(lat[ops / 2]), us(lat[(int) (ops * 0.99)])));
                System.out.printf("  write %-38s %,10.0f ops/s  avg %s  p99 %s%n", e.getKey(), opsPerSec,
                        us(total / (double) ops), us(lat[(int) (ops * 0.99)]));

                // reads (with warm-up so the first row is not penalised by JIT compilation)
                int reads = ops * 5;
                for (int i = 0; i < 3000; i++) {
                    s.read(r.nextInt(PAGE_UNIVERSE));
                }
                long rs = System.nanoTime();
                long sink = 0;
                for (int i = 0; i < reads; i++) {
                    sink += s.read(r.nextInt(PAGE_UNIVERSE))[0];
                }
                long rt = System.nanoTime() - rs;
                if (sink == 42) System.out.print("");
                readRows.append(String.format("| %s | %,.0f | %s |%n", e.getKey(), reads / (rt / 1e9), us(rt / (double) reads)));
                System.out.printf("  read  %-38s %,10.0f ops/s%n", e.getKey(), reads / (rt / 1e9));
            }
        }

        md.append("\n## 2. Read performance\n\n");
        md.append("Random single-page reads. The engine modes recompute and verify the CRC32 of every page read from disk; ")
                .append("the plain file returns whatever bytes are there.\n\n");
        md.append("| Mode | reads/s | avg latency |\n|---|---|---|\n").append(readRows).append("\n");
    }

    // =====================================================================================
    // 3: CRC32 speed
    // =====================================================================================

    private static void crcSpeed(StringBuilder md) {
        byte[][] pages = new byte[64][Page.PAGE_SIZE];       // 256 KB working set, different data each time
        Random rnd = new Random(3);
        for (byte[] p : pages) {
            rnd.nextBytes(p);
        }
        CRC32 crc = new CRC32();
        long sink = 0;
        for (int i = 0; i < 200_000; i++) {           // warm-up
            crc.reset();
            crc.update(pages[i & 63], 0, Page.PAGE_SIZE);
            sink += crc.getValue();
        }
        int n = 1_000_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            crc.reset();
            crc.update(pages[i & 63], 0, Page.PAGE_SIZE);
            sink += crc.getValue();
        }
        long t = System.nanoTime() - t0;
        if (sink == 42) System.out.print("");
        double nsPerPage = t / (double) n;
        double gbPerSec = (Page.PAGE_SIZE / nsPerPage);       // bytes per ns == GB/s
        System.out.printf("=== CRC32 ===%n  %.0f ns per 4KB page  (%.1f GB/s)%n", nsPerPage, gbPerSec);
        md.append("## 3. Checksum cost\n\n");
        md.append(String.format("CRC32 of one 4096-byte page takes about **%.2f us** (%.1f GB/s, using the JDK's hardware-accelerated CRC32) ",
                nsPerPage / 1000.0, gbPerSec));
        md.append("- negligible next to a disk write, so the checksums cost almost nothing.\n\n");
    }

    // =====================================================================================
    // 4: recovery time
    // =====================================================================================

    private static void recovery(Path work, StringBuilder md) throws Exception {
        System.out.println("=== Recovery time ===");
        md.append("## 4. Recovery time\n\n");
        md.append("Time the engine needs at start-up after a crash, depending on how much un-checkpointed log it has to process.\n\n");
        md.append("**A. Everything already applied** (crash after the data file was updated but before the WAL was emptied): ")
                .append("recovery scans the log and skips records whose pages are already up to date.\n\n");
        md.append("| Committed transactions in WAL | WAL size | Recovery time | Pages redone |\n|---|---|---|---|\n");

        for (int k : new int[]{100, 1000, 5000}) {
            Path dir = work.resolve("recA-" + k);
            EngineConfig cfg = EngineConfig.full().withCheckpointEvery(Integer.MAX_VALUE);
            long walBytes;
            StorageEngine e = StorageEngine.open(dir, cfg);
            Random r = new Random(k);
            byte[] data = new byte[Page.PAGE_SIZE];
            for (int i = 0; i < k; i++) {
                r.nextBytes(data);
                e.writePage(r.nextInt(PAGE_UNIVERSE), data);
            }
            walBytes = e.stats().walBytes();
            e.simulateCrash();

            long t0 = System.nanoTime();
            try (StorageEngine re = StorageEngine.open(dir, cfg)) {
                long total = System.nanoTime() - t0;
                RecoveryReport rep = re.lastRecovery();
                md.append(String.format("| %,d | %.1f MB | %.1f ms | %d |%n", k, walBytes / 1048576.0, total / 1e6, rep.pagesRedone()));
                System.out.printf("  A k=%-5d wal=%.1fMB recovery=%.1fms redone=%d%n", k, walBytes / 1048576.0, total / 1e6, rep.pagesRedone());
            }
        }

        md.append("\n**B. Nothing applied - worst case** (crash right after the WAL fsync of K transactions, each writing a different page): ")
                .append("recovery must redo every page from the log.\n\n");
        md.append("| Committed transactions in WAL | WAL size | Recovery time | Pages redone |\n|---|---|---|---|\n");
        for (int k : new int[]{100, 1000, 5000}) {
            Path dir = work.resolve("recB-" + k);
            Files.createDirectories(dir);
            byte[] data = new byte[Page.PAGE_SIZE];
            new Random(k).nextBytes(data);
            long walBytes;
            try (WriteAheadLog wal = new WriteAheadLog(dir.resolve(StorageEngine.WAL_FILE))) {
                for (int i = 0; i < k; i++) {
                    wal.append(LogRecord.Type.BEGIN, i + 1, -1, null);
                    wal.append(LogRecord.Type.PAGE_WRITE, i + 1, i, data);
                    wal.append(LogRecord.Type.COMMIT, i + 1, -1, null);
                }
                wal.sync();
                walBytes = wal.size();
            }
            long t0 = System.nanoTime();
            try (StorageEngine re = StorageEngine.open(dir)) {
                long total = System.nanoTime() - t0;
                RecoveryReport rep = re.lastRecovery();
                md.append(String.format("| %,d | %.1f MB | %.1f ms | %d |%n", k, walBytes / 1048576.0, total / 1e6, rep.pagesRedone()));
                System.out.printf("  B k=%-5d wal=%.1fMB recovery=%.1fms redone=%d%n", k, walBytes / 1048576.0, total / 1e6, rep.pagesRedone());
            }
        }
        md.append("\nWith the default checkpoint interval (every 32 commits) the WAL never holds more than a few dozen transactions, ")
                .append("so recovery after a real crash is a matter of milliseconds.\n\n");
    }

    // =====================================================================================

    private static String us(double nanos) {
        double micros = nanos / 1000.0;
        return micros >= 1000 ? String.format("%.2f ms", micros / 1000.0) : String.format("%.1f us", micros);
    }

    private static String fsType(Path p) {
        try {
            return Files.getFileStore(p).type();
        } catch (IOException e) {
            return "unknown";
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
