# Benchmark results (Milestone 6)

Generated 2026-09-21. Machine: Linux, 1 CPUs, Java 21.0.10, work dir on file system `ext4`. Absolute numbers depend heavily on the disk (especially fsync); compare the rows with each other, and re-run `scripts/run-benchmark.sh` on your own machine.

## 1. Write performance

Each operation rewrites one random page of a 256-page database and waits until it is committed (fsync where the mode has one).

| Mode | writes/s | avg latency | p50 | p99 |
|---|---|---|---|---|
| Plain file, no fsync | 126,676 | 7.9 us | 3.7 us | 20.5 us |
| Plain file + fsync | 11,392 | 87.8 us | 70.5 us | 237.8 us |
| CRC32 only (in-place, fsync) | 9,092 | 110.0 us | 77.7 us | 407.2 us |
| CRC32 + Copy-on-Write | 7,971 | 125.5 us | 80.9 us | 1.13 ms |
| CRC32 + WAL (in-place) | 4,587 | 218.0 us | 189.4 us | 549.7 us |
| FULL: WAL + Recovery + CoW + CRC32 | 4,736 | 211.1 us | 191.5 us | 489.1 us |

## 2. Read performance

Random single-page reads. The engine modes recompute and verify the CRC32 of every page read from disk; the plain file returns whatever bytes are there.

| Mode | reads/s | avg latency |
|---|---|---|
| Plain file, no fsync | 228,925 | 4.4 us |
| Plain file + fsync | 425,405 | 2.4 us |
| CRC32 only (in-place, fsync) | 155,663 | 6.4 us |
| CRC32 + Copy-on-Write | 244,874 | 4.1 us |
| CRC32 + WAL (in-place) | 239,145 | 4.2 us |
| FULL: WAL + Recovery + CoW + CRC32 | 563,938 | 1.8 us |

## 3. Checksum cost

CRC32 of one 4096-byte page takes about **0.07 us** (57.3 GB/s, using the JDK's hardware-accelerated CRC32) - negligible next to a disk write, so the checksums cost almost nothing.

## 4. Recovery time

Time the engine needs at start-up after a crash, depending on how much un-checkpointed log it has to process.

**A. Everything already applied** (crash after the data file was updated but before the WAL was emptied): recovery scans the log and skips records whose pages are already up to date.

| Committed transactions in WAL | WAL size | Recovery time | Pages redone |
|---|---|---|---|
| 100 | 0.4 MB | 16.6 ms | 0 |
| 1,000 | 4.0 MB | 20.3 ms | 0 |
| 5,000 | 20.1 MB | 89.0 ms | 0 |

**B. Nothing applied - worst case** (crash right after the WAL fsync of K transactions, each writing a different page): recovery must redo every page from the log.

| Committed transactions in WAL | WAL size | Recovery time | Pages redone |
|---|---|---|---|
| 100 | 0.4 MB | 4.9 ms | 100 |
| 1,000 | 4.0 MB | 43.5 ms | 1000 |
| 5,000 | 20.1 MB | 170.9 ms | 5000 |

With the default checkpoint interval (every 32 commits) the WAL never holds more than a few dozen transactions, so recovery after a real crash is a matter of milliseconds.

