# Evaluation: protected engine vs plain file (Milestone 6)

Everything here is produced by the code in this repository; the raw output is in `results/`
(`crash_test_results.md`, `benchmark_results.md`, `selftest_output.txt`) and can be regenerated with `scripts/run-all.sh`.
Test machine of the numbers below: Linux, 1 CPU, Java 21, ext4. The same experiments can be run live in the frontend (Crash Lab tab). The Browser-engine frontend additionally runs the same crash matrix instantly, with no setup. Re-run the benchmark on your own machine - absolute
numbers (especially fsync) depend on the disk.

## 1. Consistency after a crash

### 1.1 kill -9 at every point of the write path

Setup: 4 pages hold generation 1 (old). A transaction rewrites all four to generation 2 (new). A separate JVM is killed with
SIGKILL at the named point, then the store is restarted (recovery runs) and the pages are read back.

| Crash point | PLAIN file | CRC only | CoW only | WAL only | **FULL** |
|---|---|---|---|---|---|
| before anything is logged | n/a | n/a | n/a | old | **old** |
| WAL record half written | n/a | n/a | n/a | old | **old** |
| page records logged, no COMMIT | n/a | n/a | n/a | old | **old** |
| COMMIT written, not yet fsync'ed | n/a | n/a | n/a | new | **new** |
| commit durable in WAL, data untouched | n/a | n/a | n/a | new | **new** |
| 2nd data page half written (torn page) | **TORN, undetected** | detected, page lost | mixed pages | new | **new** |
| torn page + WAL file destroyed | **TORN, undetected** | detected, page lost | mixed, pages intact | detected, page lost | **mixed, pages intact** |
| 2 of 4 pages updated | **mixed** | mixed | mixed | new | **new** |
| all 4 pages written, not fsync'ed | new | new | new | new | **new** |
| all applied, WAL not emptied | n/a | new | new | new | **new** |
| crash while emptying the WAL | n/a | n/a | n/a | new | **new** |
| control: no crash | new | new | new | new | **new** |

`n/a` = the crash point does not exist on that code path. "old" / "new" = all four pages consistent at that generation;
both are correct outcomes for the FULL engine exactly as the table says (before the commit is durable the update must
vanish, after it the update must be complete). **FULL: 12 of 12 scenarios correct.**

What each mechanism contributes, as the table shows:

* **Plain file**: a torn page is *silently* accepted, and a half-applied multi-page update leaves pages from two different
  generations. Nothing notices.
* **CRC32 alone** turns silent corruption into a detected error - but the page is lost. Detection is not recovery.
* **Copy-on-write alone** guarantees that no page is ever torn, but a multi-page update can still be half applied.
* **WAL alone** makes the whole transaction atomic and repairs torn pages by replay - but if the log itself is lost, the torn
  page is lost too.
* **FULL** combines them: transactions are atomic, torn pages are repaired, and even in the worst case (log destroyed) no
  page is damaged.

The Recovery Manager's report for each FULL scenario is in `results/crash_test_results.md`, e.g. for the torn page:
`committed_tx=1 pages_redone=3 skipped=1 corrupt_slots_at_open=1 unrecoverable=0`.

### 1.2 Crash during recovery

Recovery has to survive being killed itself. A writer is killed after its commit is durable (or with a torn log record); then the **recovery
run** is killed at the given point - once, or several times in a row - and finally the store is opened normally.

| Recovery is killed ... | Correct outcome | WAL only | **FULL** |
|---|---|---|---|
| after 2 of 4 pages were replayed | new | new | **new** |
| while re-writing the 2nd page (torn page) | new | new | **new** |
| after replaying all pages, before the fsync | new | new | **new** |
| after the replay, before the log is emptied | new | new | **new** |
| in the middle of emptying the log | new | new | **new** |
| right after cutting off a torn log tail | old (update must vanish) | old | **old** |
| three recovery attempts in a row, each killed after one page | new | new | **new** |

**FULL: 7 of 7.** For every row the harness first checks that recovery really was interrupted at that point.

### 1.3 Random kill -9 (100 trials each)

A child process commits generations in a tight loop; it is killed with SIGKILL after a random 15-250 ms.

| Store | Trials | Consistent | Mixed generations | Torn / detected / open failed | Lost acknowledged commits |
|---|---|---|---|---|---|
| Plain file | 100 | 96 | **4** | 0 | 0 |
| **Full engine** | 100 | **100** | 0 | 0 | 0 |

The plain file ends up with mixed generations in a few percent of the kills (4 in this run, 9 in an earlier 100-trial run - it depends on
where the random kill lands), even though the window is tiny: the kill has to land between two of the four page writes. The full engine was correct
every time and never lost a commit it had acknowledged.
(A process kill cannot split a single `write()`, so torn pages appear in section 1.1, where the fault injector writes half a
page on purpose.)

## 2. What the protection costs

5000 single-page commits into a 256-page database:

| Mode | commits/s | avg latency | p99 |
|---|---|---|---|
| Plain file, no fsync (not durable) | 126,676 | 8 us | 21 us |
| Plain file + fsync | 11,392 | 88 us | 238 us |
| CRC32 only (in-place, fsync) | 9,092 | 110 us | 407 us |
| CRC32 + Copy-on-Write | 7,971 | 126 us | 1.13 ms |
| CRC32 + WAL (in-place) | 4,587 | 218 us | 550 us |
| **FULL: WAL + Recovery + CoW + CRC32** | **4,736** | **211 us** | **489 us** |

* The honest comparison is FULL against *Plain file + fsync*, because both are durable: the engine is about **2.4x slower per
  commit** (2.4-2.8x across several runs). The reason is structural - a commit needs two fsyncs (log, then data) instead of one. That is the price of
  atomicity and recoverability.
* CRC32 costs almost nothing: about 0.07 us per 4 KB page (JDK hardware-accelerated CRC32), versus tens of microseconds for
  an fsync. Reads of the engine and of the plain file are in the same range (about 2-6 us each, all served from the OS
  cache; the ordering between rows changes from run to run, so there is no measurable read penalty).
* The machine had a single shared CPU, so differences between neighbouring rows (for example FULL being slightly ahead of
  WAL-only) are noise; the 2-3x gap to the plain durable file is the real signal.

## 3. Recovery time

Time for `StorageEngine.open()` after a crash, by amount of un-checkpointed WAL:

| Committed transactions in WAL | WAL size | A: all already applied (skip) | B: nothing applied (redo everything) |
|---|---|---|---|
| 100 | 0.4 MB | 16.6 ms | 4.9 ms (100 pages redone) |
| 1,000 | 4.0 MB | 20.3 ms | 43.5 ms (1,000 pages) |
| 5,000 | 20.1 MB | 89.0 ms | 170.9 ms (5,000 pages) |

Recovery time grows roughly linearly with the log. B is the worst case (every logged page must be written again). With the
default checkpoint every 32 commits the log holds at most a few dozen transactions, so recovery after a real crash took
under 4 ms in the crash tests (see the reports in `results/crash_test_results.md`).

## 4. Threats to validity

* `kill -9` keeps the OS page cache alive, so this proves correct behaviour under process crashes and torn writes, not under
  true power loss (lost or reordered writes). This is a stated assumption of the design.
* Numbers come from one machine with one CPU and are indicative only.
* The workload is a small multi-page overwrite of 4 pages; recovery time and cost scale with the data, the correctness
  argument does not depend on the size.
* Only one writer, by design.
