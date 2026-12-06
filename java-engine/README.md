# Mini DB Engine · Java engine

The **Java project**: the real storage engine, its tests, the kill -9 crash harness, the benchmark and an optional HTTP
backend. Author: **Jatin Prakash** ([jatinprakash814@gmail.com](mailto:jatinprakash814@gmail.com)). Overview, screenshots
and architecture diagrams: see the [main README](../README.md).

**Looking for the easiest way to see it in action?** Open the parent folder's `web/index.html` with VS Code's Live
Server - no Java needed, see `../README.md`. It runs a byte-for-byte-compatible JavaScript port of this engine right
in the browser tab, and its "Reports" tab already shows the results measured here. This README is for the Java code itself.

| Milestone | Status | Where |
|---|---|---|
| 1. Basic storage layer - fixed-size pages via `FileChannel` + `ByteBuffer` | done | `storage/PageManager`, `storage/Page` |
| 2. CRC32 checksums - verified on every read | done | `storage/Page`, `storage/CorruptedPageException` |
| 3. Write-Ahead Log | done | `wal/WriteAheadLog`, `wal/LogRecord` |
| 4. Crash recovery | done | `recovery/RecoveryManager`, `recovery/RecoveryReport` |
| 5. Copy-on-Write page updates | done | `cow/CopyOnWriteUpdater` |
| 6. Testing and benchmarking (kill -9, comparison with a plain file) | done | `crashtest/`, `bench/`, `verify/`, `baseline/` |
| Extra: optional HTTP backend for a browser frontend | done | `web/ApiServer` (frontend lives in `../web`) |

## 1. Optional: point the frontend at this real Java engine instead of the browser port

The `../web` frontend defaults to an in-browser JavaScript engine (no setup). If you want it to drive **this real
Java program** instead (real files, real `kill -9` of a separate process), start the backend here and switch the
frontend's "Engine" dropdown to *Java engine*:

* **IntelliJ / VS Code:** run `src/main/java/com/jatinprakash/minidb/Main.java`, type **`11`**. Or run `web/ApiServer.java` directly.
* **Terminal:** `scripts/run-server.sh` (Linux / macOS / Git-Bash) or `scripts\run-server.bat` (Windows, needs `javac` on the PATH).

You should see `Mini DB API is running: http://127.0.0.1:8080/api/status`. Different port? `scripts/run-server.sh 9000`,
then enter `http://127.0.0.1:9000` in the frontend's offline card.

## 2. Run everything else

**IntelliJ IDEA:** File -> Open -> the `mini-db-engine` folder (JDK 17+), run `Main` and pick from the menu:

```
 1-4  demos of Milestones 1+2, 3, 4, 5      6  component tests (33)
 5    all demos                             7  kill -9 crash-point matrix (+ crash during recovery)
 10   interactive shell                     8  random kill -9 stress
 11   web backend (for ../web in Java mode)   9  benchmark
```

**Terminal (Linux / macOS / Git-Bash / WSL):**
```bash
scripts/run.sh                # the same menu
scripts/run-demo.sh           # all demos, no menu
scripts/run-tests.sh          # 33 component tests
scripts/run-crash-tests.sh    # kill -9 matrix + crash-during-recovery + random-kill stress   (all 100 = 100 stress trials)
scripts/run-benchmark.sh      # write/read/CRC/recovery benchmark
scripts/run-server.sh         # optional backend, for ../web in "Java engine" mode
scripts/run-shell.sh          # put / get / tx / corrupt / verify by hand
scripts/run-all.sh            # everything
```
Without scripts: `javac -d out $(find src -name "*.java")` then `java -cp out com.jatinprakash.minidb.Main`.
Maven works too; nothing needs downloading, the project has no dependencies.

The crash tests start separate JVMs and kill them with a real `kill -9` (Linux is the reference environment).
On Windows they still run (`taskkill /F` is used instead), but Linux/WSL is the reference environment.

## 3. How it works in one minute

```
Application -> StorageEngine API -> [ WAL ] -> Copy-on-Write updater -> PageManager (CRC32) -> data file
                                       ^                                      ^
                            Recovery Manager (runs on every start: replays committed WAL records)
```

A write goes through these steps (`engine/StorageEngine.commit`):

1. The new page images are appended to the **WAL** together with BEGIN / COMMIT records, and the WAL is fsync'ed.
   From this moment the transaction survives a crash.
2. Each page is written with **copy-on-write**: the new version goes into the page's *spare* slot, is fsync'ed and
   read back and verified. The old version is never touched, so a page is always either completely old or completely new.
3. Every page carries a **CRC32** (over page id + version + data), checked on every read.
4. Every few commits the WAL is emptied (checkpoint) and gets a new generation number.

On start-up the **Recovery Manager** reads the WAL: transactions with a COMMIT record are redone (idempotently),
half-finished ones and half-written log records are discarded. Details and reasoning: `docs/DESIGN.md`.

## 4. Results (details in `docs/EVALUATION.md`, raw output in `results/`)

* 33 / 33 component tests pass.
* **kill -9 at 10 different points of the write path (11 scenarios, plus a no-crash control): the full engine ends in the
  correct state 12 / 12 times.** The same faults leave the plain-file baseline with torn pages (undetected) and mixed old/new pages.
* **Recovery itself killed, once or three times in a row (7 scenarios): full engine correct 7 / 7.**
* **Random kill -9, 100 trials: full engine 100 / 100 consistent with no acknowledged commit lost; the plain file ended up with
  mixed old/new pages in 4-9 of 100 kills** (varies from run to run with the timing of the kill).
* Cost of the protection: about 2.4-2.8x slower commits than an fsync'ed plain file (two fsyncs instead of one);
  CRC32 itself is practically free. Recovery after a real crash takes a few milliseconds.

## 5. Project structure

```
mini-db-engine/
├── pom.xml
├── scripts/                     run.sh, run-server.sh/.bat, run-tests.sh, run-crash-tests.sh, run-benchmark.sh, ...
├── docs/DESIGN.md               design decisions of every layer (the "short write-up")
├── docs/EVALUATION.md           comparison report: engine vs plain file
├── results/                     generated output: crash tests, benchmark, test run (shown in the Reports tab)
├── data/                        databases created by the demos (git-ignored)
└── src/main/java/com/jatinprakash/minidb/
    ├── Main.java                menu: demos, tests, crash tests, benchmark, shell, web backend
    ├── Shell.java               interactive shell
    ├── storage/                 M1+M2  Page, PageManager, CorruptedPageException, PageNotFoundException, PageWrite, ScanReport, DirSync
    ├── wal/                     M3     WriteAheadLog, LogRecord
    ├── recovery/                M4     RecoveryManager, RecoveryReport
    ├── cow/                     M5     CopyOnWriteUpdater
    ├── engine/                         StorageEngine (public API), Transaction, EngineConfig, EngineStats
    ├── fault/                   M6     FaultInjector (named crash points, torn writes, self kill -9)
    ├── baseline/                M6     PlainFileStore (unprotected comparison store)
    ├── crashtest/               M6     CrashTestHarness, CrashWorker, Workload
    ├── bench/                   M6     Benchmark
    ├── verify/                  M6     SelfTests (no JUnit needed)
    └── web/                     Optional HTTP backend for ../web in "Java engine" mode: ApiServer, Json (JDK only)
```

## 6. Using the engine from code

```java
try (StorageEngine db = StorageEngine.open(Path.of("data/mydb"))) {
    db.writePage(0, "hello".getBytes());               // one-page transaction

    Transaction tx = db.begin();                       // several pages, all or nothing
    tx.write(1, "a".getBytes()).write(2, "b".getBytes());
    tx.commit();

    byte[] page = db.readPage(1);                      // CRC32-verified; throws CorruptedPageException if damaged
    System.out.println(db.lastRecovery());             // what the recovery at start-up did
}
```

## 7. Limits (by design)

Single process and single writer (a lock file enforces it); storage layer only - no SQL, indexes or concurrency control;
a kill -9 is a very good, but not perfect, stand-in for a power failure (see `docs/DESIGN.md`, "What is and is not
proven"); the disk and file system are assumed to work correctly. The web backend listens on the loopback address by default (`MINIDB_HOST` changes that) and is a
demo tool, not a production server.
