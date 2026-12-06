# Crash test results (Milestone 6)

Generated 2026-09-21 on Linux, Java 21.0.10. Every crash below is a real `kill -9` (SIGKILL) of a separate JVM process.

## 1. Crash-point matrix

Setup: 4 pages hold generation 1 (**old**). One transaction rewrites all 4 pages to generation 2 (**new**). The process is killed at the given point, restarted, and the 4 pages are read back.

| # | Crash point | What is interrupted | Expected | PLAIN | CRC_ONLY | COW_ONLY | WAL_ONLY | FULL | 
|---|---|---|---|---|---|---|---|---|
| 0 | `WAL_BEFORE_APPEND` | dies before anything of the transaction is logged | old | n/a | n/a | n/a | OK(old) | OK(old) | 
| 1 | `WAL_TORN_RECORD` | a WAL record is only half written (torn log write) | old | n/a | n/a | n/a | OK(old) | OK(old) | 
| 2 | `WAL_BEFORE_COMMIT_RECORD` | all page records logged, COMMIT record missing | old | n/a | n/a | n/a | OK(old) | OK(old) | 
| 3 | `WAL_AFTER_COMMIT_BEFORE_SYNC` | COMMIT record written, not yet fsync'ed | either | n/a | n/a | n/a | OK(new) | OK(new) | 
| 4 | `WAL_AFTER_SYNC` | commit durable in the WAL, data file untouched | new | n/a | n/a | n/a | OK(new) | OK(new) | 
| 5 | `DATA_TORN_PAGE_WRITE` | 2nd page only half written in the data file (torn page) | new | TORN(silent) | DETECTED(lost) | MIXED | OK(new) | OK(new) | 
| 6 | `DATA_TORN_PAGE_WRITE + WAL lost` | same torn page, and the WAL file is destroyed afterwards | page_atomic | TORN(silent) | DETECTED(lost) | MIXED(pages intact) | DETECTED(lost) | MIXED(pages intact) | 
| 7 | `APPLY_AFTER_PAGE_WRITE` | 2 of 4 pages already updated, 2 still old | new | MIXED | MIXED | MIXED | OK(new) | OK(new) | 
| 8 | `APPLY_BEFORE_SYNC` | all 4 pages written, data file not yet fsync'ed | new | OK(new) | OK(new) | OK(new) | OK(new) | OK(new) | 
| 9 | `APPLY_DONE_BEFORE_CHECKPOINT` | everything applied, WAL not yet emptied | new | n/a | OK(new) | OK(new) | OK(new) | OK(new) | 
| 10 | `CHECKPOINT_AFTER_TRUNCATE` | dies in the middle of emptying the WAL | new | n/a | n/a | n/a | OK(new) | OK(new) | 
| 11 | `(control: no crash)` | update runs to completion - sanity check of the harness | new | OK(new) | OK(new) | OK(new) | OK(new) | OK(new) | 

Legend: `OK(old)` / `OK(new)` = all pages consistent at that generation; `MIXED` = some pages new, some old (multi-page update half applied, undetected); `TORN(silent)` = a page contains half old / half new bytes and nothing noticed; `DETECTED(lost)` = checksum caught the damage but the page cannot be repaired; `MIXED(pages intact)` = no page is damaged, but the transaction is not atomic (only possible when the WAL itself is gone); `n/a` = that crash point does not exist on this code path (the process finished normally).

**FULL engine: 12 / 12 crash scenarios ended in an expected, consistent state.**

### Recovery reports of the FULL engine

| Crash point | State after restart | Recovery Manager report |
|---|---|---|
| `WAL_BEFORE_APPEND` | OK(old) | `wal_records=0 committed_tx=0 incomplete_tx=0 pages_redone=0 skipped=0 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=0.04ms` |
| `WAL_TORN_RECORD` | OK(old) | `wal_records=1 committed_tx=0 incomplete_tx=1 pages_redone=0 skipped=0 torn_tail_bytes=2068 corrupt_slots_at_open=0 unrecoverable=0 time=0.98ms` |
| `WAL_BEFORE_COMMIT_RECORD` | OK(old) | `wal_records=5 committed_tx=0 incomplete_tx=1 pages_redone=0 skipped=0 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=0.64ms` |
| `WAL_AFTER_COMMIT_BEFORE_SYNC` | OK(new) | `wal_records=6 committed_tx=1 incomplete_tx=0 pages_redone=4 skipped=0 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=2.14ms` |
| `WAL_AFTER_SYNC` | OK(new) | `wal_records=6 committed_tx=1 incomplete_tx=0 pages_redone=4 skipped=0 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=1.80ms` |
| `DATA_TORN_PAGE_WRITE` | OK(new) | `wal_records=6 committed_tx=1 incomplete_tx=0 pages_redone=3 skipped=1 torn_tail_bytes=0 corrupt_slots_at_open=1 unrecoverable=0 time=1.00ms` |
| `DATA_TORN_PAGE_WRITE + WAL lost` | MIXED(pages intact) | `wal_records=0 committed_tx=0 incomplete_tx=0 pages_redone=0 skipped=0 torn_tail_bytes=0 corrupt_slots_at_open=1 unrecoverable=0 time=0.03ms` |
| `APPLY_AFTER_PAGE_WRITE` | OK(new) | `wal_records=6 committed_tx=1 incomplete_tx=0 pages_redone=2 skipped=2 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=1.03ms` |
| `APPLY_BEFORE_SYNC` | OK(new) | `wal_records=6 committed_tx=1 incomplete_tx=0 pages_redone=0 skipped=4 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=0.76ms` |
| `APPLY_DONE_BEFORE_CHECKPOINT` | OK(new) | `wal_records=6 committed_tx=1 incomplete_tx=0 pages_redone=0 skipped=4 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=0.68ms` |
| `CHECKPOINT_AFTER_TRUNCATE` | OK(new) | `wal_records=0 committed_tx=0 incomplete_tx=0 pages_redone=0 skipped=0 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=0.04ms` |
| `(control: no crash)` | OK(new) | `wal_records=0 committed_tx=0 incomplete_tx=0 pages_redone=0 skipped=0 torn_tail_bytes=0 corrupt_slots_at_open=0 unrecoverable=0 time=0.03ms` |

## 1b. Crash during recovery

Recovery is designed to be safely interruptible. Here is the proof: a writer is killed after its commit is durable (or with a torn log record), then the **recovery run itself** is killed at the given point - once, or several times in a row - and finally the store is opened normally. Only modes that have a WAL take part.

| # | Recovery is killed ... | Expected | WAL_ONLY | FULL |
|---|---|---|---|---|
| 0 | commit durable in the WAL, then recovery itself is killed half-way through the replay | new | OK(new) | OK(new) | 
| 1 | recovery is killed while re-writing the 2nd page, leaving it half written | new | OK(new) | OK(new) | 
| 2 | all pages replayed, recovery killed before fsync | new | OK(new) | OK(new) | 
| 3 | replay finished, recovery killed before it emptied the log | new | OK(new) | OK(new) | 
| 4 | recovery killed in the middle of truncating the log | new | OK(new) | OK(new) | 
| 5 | a half-written log record was cut off, then recovery is killed; the update must still vanish | old | OK(old) | OK(old) | 
| 6 | the first two recovery attempts are both killed after one page; the third one finishes the job | new | OK(new) | OK(new) | 

**FULL engine: 7 / 7 recovery-crash scenarios ended in the expected, consistent state.**

## 2. Random kill -9 stress

A child process commits generations 2, 3, 4 ... (4 pages each) in a tight loop and prints `ACK g` after each commit returns. The harness kills it with SIGKILL after a random 15-250 ms, restarts the store and checks: (a) all pages consistent, (b) every acknowledged commit is still present (durability).

| Mode | Trials | Consistent | Mixed generations | Torn page (silent) | Corruption detected | Open failed | Lost acknowledged commits |
|---|---|---|---|---|---|---|---|
| PLAIN | 100 | 96 | 4 | 0 | 0 | 0 | 0 |
| FULL | 100 | 100 | 0 | 0 | 0 | 0 | 0 |

**FULL engine: every trial recovered to a consistent state with no acknowledged commit lost.**

Note: a process-level `kill -9` cannot split one `write()` call, so torn pages in this table would only appear through the fault-injection matrix above (Part 1), which writes half a page and then kills the process.

