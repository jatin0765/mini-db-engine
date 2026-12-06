# Design write-up

Short explanation of what each layer does and why it was built that way. Names in `code font` are the classes in
`src/main/java/com/jatinprakash/minidb/`.

## 0. The problem and the failure model

An application calls "write this page". If the process dies in the middle, the file can contain half of the old page and
half of the new one, or a multi-page update can be applied to some pages and not others. The engine has to guarantee:

* **Atomicity** - a transaction (one or more pages) is either completely there after a restart or completely absent.
* **Durability** - once `commit()` has returned, the transaction survives a crash.
* **Detection** - if data is damaged anyway (bit rot, tampering), a read reports it instead of returning bad bytes.

Failure model tested: the process is killed at any instruction of the write path (`kill -9`), including in the middle of a
page write or a log write (torn write, produced by writing half the bytes and then killing). Not covered: a failing disk,
silent file-system bugs (out of scope by assumption), concurrent writers.

## 1. Layers (bottom to top) and the ideas behind them

### 1.1 Page storage - Milestone 1 (`PageManager`, `Page`)

The data file is an array of fixed 4096-byte pages, accessed with `FileChannel` positional reads/writes and `ByteBuffer`.
Fixed-size pages make an offset a simple multiplication, and make "one page write" the unit of everything above.

**Physical layout.** Every logical page owns two physical slots of 4112 bytes:

```
slot = [ 4B CRC32 ][ 4B pageId ][ 8B version ][ 4096B data ]
page N -> slot 0 at offset 2N*4112, slot 1 at offset (2N+1)*4112
```
The second slot is what makes copy-on-write possible (1.4). The `version` is the LSN of the commit that wrote the page.

### 1.2 CRC32 checksums - Milestone 2

The CRC covers **pageId + version + data**, not just the data. That also catches a page that is intact but was written to
the wrong place (misdirected write) or has a garbled header. `readSlot` classifies a slot as EMPTY, VALID or CORRUPT
(checksum mismatch, wrong page id, or too short = torn write) and every `readPage` re-verifies straight from disk.

Two bugs of the first version were fixed here: a page that is cut off at the end of the file used to raise a
`BufferUnderflowException` instead of a corruption error, and a single `read()` call was trusted to fill the buffer.

If the newest copy of a page fails verification *after* the file was opened but an older intact copy exists, the older copy
is served and `fallbackReads` is incremented (visible in `stats()` / `verifyAll()`), rather than failing the read. This is a
deliberate trade-off; it can only happen through bit rot, because a crash never leaves a torn slot without a committed WAL
record that repairs it on the next start.

### 1.3 Write-ahead log - Milestone 3 (`WriteAheadLog`, `LogRecord`)

An append-only file: a 20-byte header `[magic | format | generation | CRC32]`, then records
`[len][CRC32][generation, lsn, type, txId, pageId, dataLen, data]`. Types are BEGIN, PAGE_WRITE and COMMIT. A PAGE_WRITE holds the
**complete new page image**.

Decisions:

* **Redo-only log, "no-steal" data file.** Nothing is written to the data file before the transaction's COMMIT record is
  durable. So after a crash there is never anything to *undo*: uncommitted work is simply not in the data file. That removes
  the whole undo half of ARIES and keeps recovery short enough to read in one sitting.
* **Full page images** make every log record self-sufficient and idempotent (replaying it twice gives the same result), and
  they can also repair a page whose data-file write was torn.
* **Per-record CRC** lets the reader recognise a record that was only half written; the scan stops at the first incomplete or
  corrupt record and everything after it is treated as never written.
* **One fsync per commit** (`force(false)`, i.e. fdatasync semantics): all records of a transaction are appended, then a
  single fsync makes them durable together.
* LSNs keep increasing across checkpoints, because they double as page versions.
* **Log generation.** Every checkpoint bumps a generation number stored in the (CRC-protected) header, and every record carries the
  generation it was written in; the reader only accepts records of the header's generation. Emptying the log by truncation already
  removes old records, so this is defence in depth: even if a file system persisted the new header but not the truncation, bytes
  of an older "life" of the log can never be replayed (tested with a hand-built log whose header says generation 2 but whose
  records say generation 1). A damaged header is refused rather than guessed at.

### 1.4 Copy-on-write - Milestone 5 (`CopyOnWriteUpdater`)

A page is never overwritten in place. An update
1. writes the new version into the slot that is **not** current,
2. fsyncs,
3. reads it back and verifies CRC and version,
4. only then treats it as the current copy.

There is no separate "pointer switch" write, because the current copy of a page is *defined* as the intact slot with the
highest version. A half-written new copy has a bad CRC, so the old copy simply remains the current one. The valid-CRC
new slot *is* the atomic switch. The price is twice the disk space; the benefit is no page table to keep crash-safe.

Why keep copy-on-write when the WAL already contains full page images? Because the two protect different things. The WAL
makes a **multi-page transaction** atomic. Copy-on-write makes **each page** atomic on its own and keeps the previous version
readable at all times, so the data file never contains a torn page that needs the log to be usable. The crash matrix shows
the difference: with the WAL destroyed after a torn write, `WAL_ONLY` has lost a page, `FULL` has every page intact.

### 1.5 Recovery - Milestone 4 (`RecoveryManager`)

Runs inside every `StorageEngine.open()`:

1. **Scan** the WAL up to the first incomplete/corrupt record and cut off that torn tail.
2. **Analyse**: a transaction is committed iff its COMMIT record is in the intact part of the log.
3. **Redo**: for each page take the newest committed image; apply it if its LSN is newer than the version currently on disk,
   through the same copy-on-write path. Older or equal records are skipped.
4. **Checkpoint**: fsync the data file and empty the log.

Because of the version check and full page images, recovery is **idempotent**: a crash during recovery is harmless, the next
start redoes whatever is left. Torn page slots found on open are repaired as a side effect of step 3. The
`RecoveryReport` records what happened (records scanned, committed/incomplete transactions, pages redone/skipped, bytes of torn
tail dropped, corrupt slots found).

### 1.6 Directory fsync (`DirSync`)

Creating the data file, the log and the lock file changes the *directory*, and fsync on a file does not persist that. After
creating them the engine therefore fsyncs the directory itself (`FileChannel.open(dir).force(true)`); on Windows, which cannot open a
directory, the call is a harmless no-op.

### 1.7 Checkpointing

After a commit is fully applied, the WAL is redundant. Every `checkpointEveryCommits` commits (default 32) the data file is
fsync'ed and the log is truncated to its header. A crash in the middle of that (after truncate, before the header is
rewritten) leaves an empty file, which is read as an empty log - tested as `CHECKPOINT_AFTER_TRUNCATE`.

### 1.8 Engine API (`StorageEngine`, `Transaction`)

`open()`, `begin()`, `writePage()`, `readPage()`, `checkpoint()`, `verifyAll()`, `stats()`, `close()`. A lock file
(`FileLock`) enforces the single-writer assumption. If a commit fails part-way (I/O error), the engine
refuses further work and does not checkpoint, so the next `open()` finishes the job via recovery.

The commit path, with the crash points the tests use:

```
WAL_BEFORE_APPEND
  append BEGIN, PAGE_WRITE... (WAL_TORN_RECORD can cut a record in half)
WAL_BEFORE_COMMIT_RECORD
  append COMMIT
WAL_AFTER_COMMIT_BEFORE_SYNC
  fsync WAL                                   <- durability point
WAL_AFTER_SYNC
  for each page: write into spare slot        (DATA_TORN_PAGE_WRITE can cut a page in half)
    APPLY_AFTER_PAGE_WRITE
APPLY_BEFORE_SYNC
  fsync data file, verify, switch
APPLY_DONE_BEFORE_CHECKPOINT
  every N commits: truncate WAL               (CHECKPOINT_AFTER_TRUNCATE)
```

## 2. Testing design (Milestone 6)

* **`FaultInjector`** - the engine calls named hooks; started with `-Dminidb.crash.point=NAME -Dminidb.crash.after=N` the
  process sends itself SIGKILL at the N-th time that point is reached (no hook armed = one null check). For torn writes it
  writes half of the buffer, fsyncs, and *then* kills, which is what a power cut in the middle of a write leaves behind.
* **`CrashTestHarness`** starts a fresh JVM per scenario, restarts the store afterwards (which runs recovery) and classifies the
  result: consistent old, consistent new, mixed generations, torn page, corruption detected, open failed. Each generation
  writes all four pages with a page filled with one repeating number, so even a page torn inside is recognisable.
* **Ablation.** The same faults are injected into five stores: a plain file (`PlainFileStore`), CRC only, copy-on-write only,
  WAL only, and the full engine, to show what each mechanism contributes and where each is not enough.
* **Crash during recovery**: recovery must itself be safely interruptible, so that is tested: a writer is killed after its
  commit is durable (or with a torn log record), then the *recovery run* is killed - after 2 of 4 pages, in the middle of a torn page write,
  before the fsync, before the log is emptied, in the middle of emptying it, right after a torn log tail was cut off - and once even
  three times in a row (7 scenarios, `RECOVERY_POINTS` in `CrashTestHarness`). The harness checks that each recovery run really was
  interrupted, then opens the store normally and classifies the result.
* **Random kill stress**: kill at a random moment, restart, check consistency and that every acknowledged commit (`ACK g`
  printed after `commit()` returned) is still there.
* **`SelfTests`** recreate the on-disk state a crash leaves behind (half slot, log without COMMIT, torn log tail ...) and
  check each layer separately; no JUnit so it runs with a plain JDK.

## 3. What is and is not proven

* A `kill -9` stops the process but the operating system still has everything the process had written, so the page cache
  survives. It therefore cannot reproduce *lost* (never-persisted) writes or reordering of writes by the disk, which a real
  power loss can. The fsync calls that guard against that are in the code, but this test setup cannot prove they are sufficient.
  This is a stated assumption of the design.
* A single `write()` cannot be split by a kill; torn writes are therefore produced explicitly by the fault injector.
* The WAL is trusted to be intact up to its torn tail. Corruption in the *middle* of the log (not a crash artefact) would make
  recovery stop at that record; later committed transactions would be lost. Detected, not repaired.
* Recovery time grows with the amount of un-checkpointed log (measured in `results/benchmark_results.md`); the default
  checkpoint interval keeps it small.

## 4. The web layer (optional Java backend)

`web/ApiServer` is a small HTTP server built on the JDK's own `com.sun.net.httpserver` (no libraries; `web/Json` is a 150-line JSON
reader/writer). It owns one `StorageEngine` and exposes it as JSON endpoints (`/api/pages`, `/api/write`, `/api/tx`, `/api/wal`,
`/api/verify`, `/api/lab/run`, ...) - the exact same shape of JSON the frontend's in-browser JavaScript engine answers with, so the
frontend (`../web`) can point at either one from its "Engine" dropdown. It can be served by VS Code's Live Server because the
backend sends CORS headers. Decisions:

* **One worker thread handles every request**, so the single-writer engine is never touched concurrently and flows such as "close the
  engine, run a child process, reopen" cannot interleave with other requests.
* **The live crash is real.** `POST /api/tx` with a crash point closes the engine (releasing the single-writer lock), starts a separate JVM
  that performs the transaction with that crash point armed and kills itself with SIGKILL there, then reopens the engine, which runs
  recovery. The report shown in the UI is what recovery actually did. Whether the transaction "survived", "vanished" or (never) came out
  "partial" is decided from the pages' **versions**, not their text, so the verdict is right even when the new content equals the old.
* **The Crash Lab reuses the test harness** (`CrashTestHarness.runLab`), so the UI shows exactly the scenarios of the automated tests.
* The server listens on the loopback address by default (set `MINIDB_HOST=0.0.0.0` to expose it, as the Dockerfile does), and the demo database lives in `~/.minidb-web` (or the directory given on the command line), outside the project folder.
* All database text reaches the page via `textContent`, never `innerHTML`.

## 5. Mapping to the architecture diagram

| Diagram box | Class |
|---|---|
| Application / Storage Engine API | `StorageEngine`, `Transaction` |
| Page Manager | `PageManager` |
| Copy-on-Write Updater | `CopyOnWriteUpdater` |
| Write-Ahead Log (WAL) | `WriteAheadLog`, `LogRecord` |
| CRC32 Checksum | `Page.computeChecksum()`, verification in `PageManager.readSlot` |
| Durable Data File | `minidb.data` |
| Crash / Restart -> Recovery Manager -> Replay valid changes -> Restore consistent state | `RecoveryManager` (runs inside `StorageEngine.open`) |
| Benchmark Runner / Plain File Writes / Baseline File / Protected Engine | `Benchmark`, `CrashTestHarness`, `PlainFileStore` |
