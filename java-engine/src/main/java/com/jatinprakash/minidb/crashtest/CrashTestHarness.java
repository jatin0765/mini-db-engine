package com.jatinprakash.minidb.crashtest;

import com.jatinprakash.minidb.crashtest.Workload.Kind;
import com.jatinprakash.minidb.crashtest.Workload.Verdict;
import com.jatinprakash.minidb.engine.StorageEngine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Milestone 6 - the crash-simulation test suite.
 *
 * <b>Part 1 - crash-point matrix.</b> For every named point of the write path, a child JVM
 * ({@link CrashWorker}) is started with that point armed; it kills itself with SIGKILL exactly there
 * while rewriting all 4 pages (generation 1 -> 2). The harness then restarts the store (which runs
 * crash recovery) and classifies what it finds. The same is done for the unprotected PLAIN baseline and
 * for partial engines (CRC_ONLY, COW_ONLY, WAL_ONLY) to show what each mechanism contributes.
 *
 * <b>Part 2 - random kill -9 stress.</b> A child JVM commits generations as fast as it can; the harness
 * kills it with SIGKILL at a random moment, restarts, and checks (a) no page/generation mix-up and
 * (b) that every commit the child had already acknowledged is still there (durability).
 *
 * Usage: CrashTestHarness [matrix|stress|all] [stressTrials]     -> writes results/crash_test_results.md
 */
public final class CrashTestHarness {

    static final String[] MODES = {"PLAIN", "CRC_ONLY", "COW_ONLY", "WAL_ONLY", "FULL"};

    /** @param expect OLD = update must vanish, NEW = must survive, EITHER = both fine, PAGE_ATOMIC = pages must at least be intact */
    public record Point(String label, String name, int after, String expect, boolean deleteWal, String what) {}

    public static final List<Point> POINTS = List.of(
            new Point("WAL_BEFORE_APPEND", "WAL_BEFORE_APPEND", 1, "OLD", false,
                    "dies before anything of the transaction is logged"),
            new Point("WAL_TORN_RECORD", "WAL_TORN_RECORD", 2, "OLD", false,
                    "a WAL record is only half written (torn log write)"),
            new Point("WAL_BEFORE_COMMIT_RECORD", "WAL_BEFORE_COMMIT_RECORD", 1, "OLD", false,
                    "all page records logged, COMMIT record missing"),
            new Point("WAL_AFTER_COMMIT_BEFORE_SYNC", "WAL_AFTER_COMMIT_BEFORE_SYNC", 1, "EITHER", false,
                    "COMMIT record written, not yet fsync'ed"),
            new Point("WAL_AFTER_SYNC", "WAL_AFTER_SYNC", 1, "NEW", false,
                    "commit durable in the WAL, data file untouched"),
            new Point("DATA_TORN_PAGE_WRITE", "DATA_TORN_PAGE_WRITE", 2, "NEW", false,
                    "2nd page only half written in the data file (torn page)"),
            new Point("DATA_TORN_PAGE_WRITE + WAL lost", "DATA_TORN_PAGE_WRITE", 2, "PAGE_ATOMIC", true,
                    "same torn page, and the WAL file is destroyed afterwards"),
            new Point("APPLY_AFTER_PAGE_WRITE", "APPLY_AFTER_PAGE_WRITE", 2, "NEW", false,
                    "2 of 4 pages already updated, 2 still old"),
            new Point("APPLY_BEFORE_SYNC", "APPLY_BEFORE_SYNC", 1, "NEW", false,
                    "all 4 pages written, data file not yet fsync'ed"),
            new Point("APPLY_DONE_BEFORE_CHECKPOINT", "APPLY_DONE_BEFORE_CHECKPOINT", 1, "NEW", false,
                    "everything applied, WAL not yet emptied"),
            new Point("CHECKPOINT_AFTER_TRUNCATE", "CHECKPOINT_AFTER_TRUNCATE", 1, "NEW", false,
                    "dies in the middle of emptying the WAL"),
            new Point("(control: no crash)", null, 1, "NEW", false,
                    "update runs to completion - sanity check of the harness"));

    /** A crash point armed in a child process: "kill it the {@code after}-th time it reaches {@code name}". */
    public record Armed(String name, int after) {}

    /**
     * Crash DURING recovery. Phase 1 kills the writer at {@code phase1}; then one recovery run per entry of
     * {@code recoveryCrashes} is killed at that entry's point; finally the store is opened normally and checked.
     */
    public record RecoveryPoint(String label, Armed phase1, List<Armed> recoveryCrashes, String expect, String what) {}

    public static final List<RecoveryPoint> RECOVERY_POINTS = List.of(
            new RecoveryPoint("RECOVERY: crash after 2 of 4 pages replayed",
                    new Armed("WAL_AFTER_SYNC", 1), List.of(new Armed("APPLY_AFTER_PAGE_WRITE", 2)), "NEW",
                    "commit durable in the WAL, then recovery itself is killed half-way through the replay"),
            new RecoveryPoint("RECOVERY: torn page write during replay",
                    new Armed("WAL_AFTER_SYNC", 1), List.of(new Armed("DATA_TORN_PAGE_WRITE", 2)), "NEW",
                    "recovery is killed while re-writing the 2nd page, leaving it half written"),
            new RecoveryPoint("RECOVERY: crash before the replayed pages are fsync'ed",
                    new Armed("WAL_AFTER_SYNC", 1), List.of(new Armed("APPLY_BEFORE_SYNC", 1)), "NEW",
                    "all pages replayed, recovery killed before fsync"),
            new RecoveryPoint("RECOVERY: crash before the WAL is emptied",
                    new Armed("WAL_AFTER_SYNC", 1), List.of(new Armed("RECOVERY_BEFORE_CHECKPOINT", 1)), "NEW",
                    "replay finished, recovery killed before it emptied the log"),
            new RecoveryPoint("RECOVERY: crash while emptying the WAL",
                    new Armed("WAL_AFTER_SYNC", 1), List.of(new Armed("CHECKPOINT_AFTER_TRUNCATE", 1)), "NEW",
                    "recovery killed in the middle of truncating the log"),
            new RecoveryPoint("RECOVERY: crash right after dropping a torn log tail",
                    new Armed("WAL_TORN_RECORD", 2), List.of(new Armed("RECOVERY_AFTER_TAIL_TRUNCATE", 1)), "OLD",
                    "a half-written log record was cut off, then recovery is killed; the update must still vanish"),
            new RecoveryPoint("RECOVERY: three crashes in a row",
                    new Armed("WAL_AFTER_SYNC", 1),
                    List.of(new Armed("APPLY_AFTER_PAGE_WRITE", 1), new Armed("APPLY_AFTER_PAGE_WRITE", 1)), "NEW",
                    "the first two recovery attempts are both killed after one page; the third one finishes the job"));

    private record Cell(String text, boolean ok, boolean reached, Verdict verdict) {}

    /** Result of a worker process: exit code, everything it printed, and whether it had to be killed for taking too long. */
    public record ChildResult(int exitCode, String output, boolean timedOut) {}

    public static void main(String[] args) throws Exception {
        String what = args.length > 0 ? args[0] : "all";
        int trials = args.length > 1 ? Integer.parseInt(args[1]) : 30;
        System.exit(run(what, trials) ? 0 : 1);
    }

    /** @param what "matrix", "stress" or "all"; returns true if the FULL engine never lost or corrupted data */
    public static boolean run(String what, int trials) throws Exception {
        Path work = Files.createTempDirectory("minidb-crashtest-");
        StringBuilder md = new StringBuilder();
        boolean allGood = true;

        md.append("# Crash test results (Milestone 6)\n\n");
        md.append("Generated ").append(LocalDate.now()).append(" on ")
                .append(System.getProperty("os.name")).append(", Java ").append(System.getProperty("java.version"))
                .append(". Every crash below is a real `kill -9` (SIGKILL) of a separate JVM process.\n\n");

        try {
            if (what.equals("matrix") || what.equals("all")) {
                allGood &= matrix(work, md);
                allGood &= recoveryMatrix(work, md);
            }
            if (what.equals("stress") || what.equals("all")) {
                allGood &= stress(work, trials, md);
            }
        } finally {
            deleteRecursively(work);
        }

        Files.createDirectories(Path.of("results"));
        Files.writeString(Path.of("results", "crash_test_results.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.println("\nWritten: results/crash_test_results.md");
        System.out.println(allGood ? "OVERALL: PASS (full engine never lost or corrupted data)"
                : "OVERALL: FAIL (see results)");
        return allGood;
    }

    // =====================================================================================
    // Part 1: crash-point matrix
    // =====================================================================================

    private static boolean matrix(Path work, StringBuilder md) throws Exception {
        System.out.println("=== Crash-point matrix (kill -9 at each point of the write path) ===");
        Cell[][] cells = new Cell[POINTS.size()][MODES.length];
        for (int i = 0; i < POINTS.size(); i++) {
            for (int m = 0; m < MODES.length; m++) {
                cells[i][m] = runCell(MODES[m], POINTS.get(i), work);
                System.out.printf("  %-34s %-9s -> %s%n", POINTS.get(i).label(), MODES[m], cells[i][m].text());
            }
        }

        md.append("## 1. Crash-point matrix\n\n");
        md.append("Setup: 4 pages hold generation 1 (**old**). One transaction rewrites all 4 pages to generation 2 (**new**). ")
                .append("The process is killed at the given point, restarted, and the 4 pages are read back.\n\n");
        md.append("| # | Crash point | What is interrupted | Expected | ");
        for (String mode : MODES) {
            md.append(mode).append(" | ");
        }
        md.append("\n|---|---|---|---|");
        for (int m = 0; m < MODES.length; m++) {
            md.append("---|");
        }
        md.append("\n");
        int fullIdx = MODES.length - 1;
        int fullPass = 0, fullRows = 0;
        for (int i = 0; i < POINTS.size(); i++) {
            Point p = POINTS.get(i);
            md.append("| ").append(i).append(" | `").append(p.label()).append("` | ").append(p.what())
                    .append(" | ").append(p.expect().toLowerCase()).append(" | ");
            for (int m = 0; m < MODES.length; m++) {
                Cell c = cells[i][m];
                md.append(c.text()).append(" | ");
            }
            md.append("\n");
            Cell f = cells[i][fullIdx];
            fullRows++;
            if (f.reached() && f.ok()) {
                fullPass++;
            }
        }
        md.append("\nLegend: `OK(old)` / `OK(new)` = all pages consistent at that generation; ")
                .append("`MIXED` = some pages new, some old (multi-page update half applied, undetected); ")
                .append("`TORN(silent)` = a page contains half old / half new bytes and nothing noticed; ")
                .append("`DETECTED(lost)` = checksum caught the damage but the page cannot be repaired; ")
                .append("`MIXED(pages intact)` = no page is damaged, but the transaction is not atomic (only possible when the WAL itself is gone); ")
                .append("`n/a` = that crash point does not exist on this code path (the process finished normally).\n\n");
        md.append("**FULL engine: ").append(fullPass).append(" / ").append(fullRows)
                .append(" crash scenarios ended in an expected, consistent state.**\n\n");

        md.append("### Recovery reports of the FULL engine\n\n| Crash point | State after restart | Recovery Manager report |\n|---|---|---|\n");
        for (int i = 0; i < POINTS.size(); i++) {
            Cell f = cells[i][fullIdx];
            if (f.reached()) {
                md.append("| `").append(POINTS.get(i).label()).append("` | ").append(f.text()).append(" | `")
                        .append(f.verdict().recovery()).append("` |\n");
            }
        }
        md.append("\n");

        boolean ok = fullPass == fullRows;
        System.out.println("FULL engine: " + fullPass + "/" + fullRows + " scenarios OK\n");
        return ok;
    }

    private static Cell runCell(String mode, Point p, Path work) throws Exception {
        Path dir = work.resolve(mode + "_" + Math.abs(p.label().hashCode()));
        deleteRecursively(dir);
        Files.createDirectories(dir);

        Workload.commitGeneration(mode, dir, 1, 1);      // baseline state, no fault armed in this JVM

        ChildResult child = runChild(List.of("update", mode, dir.toString(), "2"), p.name(), p.after());
        if (p.name() != null && !child.output().contains("CRASHPOINT " + p.name())) {
            return new Cell("n/a", true, false, null);   // point not on this code path
        }
        if (p.name() == null && child.exitCode() != 0) {
            return new Cell("HARNESS ERROR", false, true, null);
        }
        if (p.deleteWal()) {
            Files.deleteIfExists(dir.resolve(StorageEngine.WAL_FILE));
        }
        return classify(Workload.verify(mode, dir), p.expect());
    }

    private static Cell classify(Verdict v, String expect) {
        long g = v.generation();
        switch (v.kind()) {
            case CONSISTENT: {
                String which = g == 1 ? "old" : g == 2 ? "new" : "gen" + g;
                boolean ok = switch (expect) {
                    case "OLD" -> g == 1;
                    case "NEW" -> g == 2;
                    default -> g == 1 || g == 2;
                };
                return new Cell(ok ? "OK(" + which + ")" : "WRONG(" + which + ")", ok, true, v);
            }
            case MIXED: {
                boolean ok = expect.equals("PAGE_ATOMIC");
                return new Cell(ok ? "MIXED(pages intact)" : "MIXED", ok, true, v);
            }
            case TORN_SILENT:
                return new Cell("TORN(silent)", false, true, v);
            case DETECTED:
                return new Cell("DETECTED(lost)", false, true, v);
            default:
                return new Cell("OPEN FAILED", false, true, v);
        }
    }

    // =====================================================================================
    // Part 1b: crash DURING recovery
    // =====================================================================================

    private static final String[] RECOVERY_MODES = {"WAL_ONLY", "FULL"};

    private static boolean recoveryMatrix(Path work, StringBuilder md) throws Exception {
        System.out.println("=== Crash during recovery (recovery itself is killed with kill -9) ===");
        md.append("## 1b. Crash during recovery\n\n");
        md.append("Recovery is designed to be safely interruptible. Here is the proof: a writer is killed after its commit is durable ")
                .append("(or with a torn log record), then the **recovery run itself** is killed at the given point - once, or several ")
                .append("times in a row - and finally the store is opened normally. Only modes that have a WAL take part.\n\n");
        md.append("| # | Recovery is killed ... | Expected | WAL_ONLY | FULL |\n|---|---|---|---|---|\n");
        int pass = 0;
        for (int i = 0; i < RECOVERY_POINTS.size(); i++) {
            RecoveryPoint rp = RECOVERY_POINTS.get(i);
            md.append("| ").append(i).append(" | ").append(rp.what()).append(" | ").append(rp.expect().toLowerCase()).append(" | ");
            for (String mode : RECOVERY_MODES) {
                Cell c = runRecoveryCell(mode, rp, work);
                System.out.printf("  %-58s %-9s -> %s%n", rp.label(), mode, c.text());
                md.append(c.text()).append(" | ");
                if (mode.equals("FULL") && c.reached() && c.ok()) {
                    pass++;
                }
            }
            md.append("\n");
        }
        md.append("\n**FULL engine: ").append(pass).append(" / ").append(RECOVERY_POINTS.size())
                .append(" recovery-crash scenarios ended in the expected, consistent state.**\n\n");
        System.out.println("FULL engine: " + pass + "/" + RECOVERY_POINTS.size() + " recovery-crash scenarios OK\n");
        return pass == RECOVERY_POINTS.size();
    }

    private static Cell runRecoveryCell(String mode, RecoveryPoint rp, Path work) throws Exception {
        Path dir = work.resolve("rec_" + mode + "_" + Math.abs(rp.label().hashCode()));
        deleteRecursively(dir);
        Files.createDirectories(dir);
        Workload.commitGeneration(mode, dir, 1, 1);

        ChildResult first = runChild(List.of("update", mode, dir.toString(), "2"), rp.phase1().name(), rp.phase1().after());
        if (!first.output().contains("CRASHPOINT " + rp.phase1().name())) {
            return new Cell("n/a", true, false, null);
        }
        for (Armed a : rp.recoveryCrashes()) {
            ChildResult r = runChild(List.of("recover", mode, dir.toString(), "0"), a.name(), a.after());
            if (!r.output().contains("CRASHPOINT " + a.name())) {
                return new Cell("RECOVERY NOT INTERRUPTED", false, true, null);
            }
        }
        return classify(Workload.verify(mode, dir), rp.expect());
    }

    // =====================================================================================
    // Single scenario, for the web UI ("Crash Lab")
    // =====================================================================================

    /** Outcome of one scenario. {@code generations} are the generation stored in each of the 4 pages after restart. */
    public record LabResult(String mode, String label, String what, String expect, boolean reached, String outcome,
                            boolean ok, List<Long> generations, String detail, String recovery) {}

    /** Runs one crash scenario in a temporary directory (real child JVM, real kill -9) and classifies the result. */
    public static synchronized LabResult runLab(String mode, String label) throws Exception {
        Path work = Files.createTempDirectory("minidb-lab-");
        try {
            for (Point p : POINTS) {
                if (p.label().equals(label)) {
                    Cell c = runCell(mode, p, work);
                    return toLab(mode, label, p.what(), p.expect(), c);
                }
            }
            for (RecoveryPoint rp : RECOVERY_POINTS) {
                if (rp.label().equals(label)) {
                    Cell c = runRecoveryCell(mode, rp, work);
                    return toLab(mode, label, rp.what(), rp.expect(), c);
                }
            }
            throw new IllegalArgumentException("unknown scenario: " + label);
        } finally {
            deleteRecursively(work);
        }
    }

    private static LabResult toLab(String mode, String label, String what, String expect, Cell c) {
        Verdict v = c.verdict();
        return new LabResult(mode, label, what, expect, c.reached(), c.text(), c.ok(),
                v == null ? List.of() : v.generations(), v == null ? "" : v.detail(), v == null ? "" : v.recovery());
    }

    // =====================================================================================
    // Part 2: random kill stress
    // =====================================================================================

    private static boolean stress(Path work, int trials, StringBuilder md) throws Exception {
        System.out.println("=== Random kill -9 stress (" + trials + " trials per mode) ===");
        md.append("## 2. Random kill -9 stress\n\n");
        md.append("A child process commits generations 2, 3, 4 ... (4 pages each) in a tight loop and prints `ACK g` after each commit returns. ")
                .append("The harness kills it with SIGKILL after a random 15-250 ms, restarts the store and checks: ")
                .append("(a) all pages consistent, (b) every acknowledged commit is still present (durability).\n\n");
        md.append("| Mode | Trials | Consistent | Mixed generations | Torn page (silent) | Corruption detected | Open failed | Lost acknowledged commits |\n");
        md.append("|---|---|---|---|---|---|---|---|\n");

        boolean fullClean = true;
        for (String mode : new String[]{"PLAIN", "FULL"}) {
            int consistent = 0, mixed = 0, torn = 0, detected = 0, openFailed = 0, lost = 0;
            Random rnd = new Random(42);
            for (int t = 0; t < trials; t++) {
                Path dir = work.resolve("stress_" + mode + "_" + t);
                deleteRecursively(dir);
                Files.createDirectories(dir);
                Workload.commitGeneration(mode, dir, 1, 4);

                AtomicLong lastAck = new AtomicLong(1);
                CountDownLatch ready = new CountDownLatch(1);
                Process child = startChild(List.of("loop", mode, dir.toString(), "2"), null, 1);
                Thread reader = new Thread(() -> {
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                        String line;
                        while ((line = r.readLine()) != null) {
                            if (line.equals("READY")) {
                                ready.countDown();
                            } else if (line.startsWith("ACK ")) {
                                lastAck.set(Long.parseLong(line.substring(4).trim()));
                            }
                        }
                    } catch (IOException ignored) { }
                });
                reader.setDaemon(true);
                reader.start();

                if (!ready.await(60, TimeUnit.SECONDS)) {
                    child.destroyForcibly();
                    throw new IllegalStateException("worker did not start");
                }
                Thread.sleep(15 + rnd.nextInt(236));
                child.destroyForcibly();                       // SIGKILL
                child.waitFor();
                reader.join(2000);

                Verdict v = Workload.verify(mode, dir);
                switch (v.kind()) {
                    case CONSISTENT -> {
                        consistent++;
                        if (v.generation() < lastAck.get()) {
                            lost++;
                        }
                    }
                    case MIXED -> mixed++;
                    case TORN_SILENT -> torn++;
                    case DETECTED -> detected++;
                    default -> openFailed++;
                }
            }
            System.out.printf("  %-6s trials=%d consistent=%d mixed=%d torn=%d detected=%d openFailed=%d lostAcked=%d%n",
                    mode, trials, consistent, mixed, torn, detected, openFailed, lost);
            md.append("| ").append(mode).append(" | ").append(trials).append(" | ").append(consistent).append(" | ")
                    .append(mixed).append(" | ").append(torn).append(" | ").append(detected).append(" | ")
                    .append(openFailed).append(" | ").append(lost).append(" |\n");
            if (mode.equals("FULL")) {
                fullClean = consistent == trials && lost == 0;
            }
        }
        md.append("\n**FULL engine: ").append(fullClean ? "every trial recovered to a consistent state with no acknowledged commit lost."
                : "at least one trial ended inconsistent or lost an acknowledged commit - investigate.").append("**\n\n");
        md.append("Note: a process-level `kill -9` cannot split one `write()` call, so torn pages in this table would only appear ")
                .append("through the fault-injection matrix above (Part 1), which writes half a page and then kills the process.\n\n");
        System.out.println();
        return fullClean;
    }

    // =====================================================================================
    // process helpers
    // =====================================================================================

    private static Process startChild(List<String> workerArgs, String crashPoint, int after) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        if (crashPoint != null) {
            cmd.add("-Dminidb.crash.point=" + crashPoint);
            cmd.add("-Dminidb.crash.after=" + after);
        }
        cmd.add("com.jatinprakash.minidb.crashtest.CrashWorker");
        cmd.addAll(workerArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        return pb.start();
    }

    public static ChildResult runChild(List<String> workerArgs, String crashPoint, int after) throws Exception {
        Process p = startChild(workerArgs, crashPoint, after);
        boolean done = p.waitFor(90, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            p.waitFor();
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ChildResult(done ? p.exitValue() : -1, out, !done);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (Files.exists(dir)) {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
