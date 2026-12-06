<div align="center">

# Mini DB Engine

### A crash-resistant page storage engine, built from scratch in Java

**Write-Ahead Log · CRC32 checksums · Copy-on-Write pages · Crash Recovery**

Kill it with `kill -9` at any point of a write. It comes back with every acknowledged commit intact.

[![Live Demo](https://img.shields.io/badge/live_demo-open_in_browser-00e8ff?style=for-the-badge)](https://jatin0765.github.io/mini-db-engine/)
&nbsp;
![Java](https://img.shields.io/badge/Java-17%2B-f89820?style=for-the-badge&logo=openjdk&logoColor=white)
&nbsp;
![Dependencies](https://img.shields.io/badge/dependencies-zero-39ff88?style=for-the-badge)
&nbsp;
![License](https://img.shields.io/badge/license-MIT-b46bff?style=for-the-badge)

![Tests](https://img.shields.io/badge/component_tests-33%2F33_passing-2ea043)
![Crash matrix](https://img.shields.io/badge/kill_--9_crash_points-19%2F19_correct-2ea043)
![Stress](https://img.shields.io/badge/random_kill_--9-100%2F100_consistent-2ea043)
![Recovery](https://img.shields.io/badge/recovery_after_crash-%3C_4_ms-2ea043)

<br>

<img src="docs/screenshots/03-command-center.png" alt="Mini DB Engine dashboard after a crash and recovery" width="100%">

</div>

---

## Table of contents

- [Why this project exists](#why-this-project-exists)
- [Highlights](#highlights)
- [Results at a glance](#results-at-a-glance)
- [Screenshots](#screenshots)
- [Architecture](#architecture)
- [How a commit survives a crash](#how-a-commit-survives-a-crash)
- [On-disk format](#on-disk-format)
- [Quick start](#quick-start)
- [Deployment](#deployment)
- [Using the engine from code](#using-the-engine-from-code)
- [HTTP API](#http-api)
- [Testing and verification](#testing-and-verification)
- [Project structure](#project-structure)
- [Design decisions and trade-offs](#design-decisions-and-trade-offs)
- [Limitations](#limitations)
- [Author](#author)
- [License](#license)

---

## Why this project exists

When a program dies in the middle of writing a file (a crash, `kill -9`, a power cut), the file can end up with half of
the old data and half of the new, or with a multi-page update applied to some pages and not others. Nothing notices,
and the damage surfaces much later.

Real databases solve this with a small set of well-known techniques. **Mini DB Engine implements those techniques from
first principles**, with no libraries, and then **proves they work** by killing the process at every single step of the
write path and checking what survives.

The engine guarantees three things:

| Guarantee | Meaning |
|---|---|
| **Atomicity** | A transaction of one or more pages is either completely there after a restart, or completely absent. |
| **Durability** | Once `commit()` returns, the transaction survives any process crash. |
| **Detection** | If data is damaged anyway (bit rot, tampering), a read reports it instead of returning bad bytes. |

## Highlights

- **Write-Ahead Log (redo-only, no-steal).** Every change is logged with full page images and fsync'ed before the data
  file is touched, so recovery never has to undo anything.
- **CRC32 on every page**, covering page id, version and data, and verified on every read. Torn and misdirected writes
  are caught, not served.
- **Copy-on-Write pages.** Each page has two physical slots; an update goes to the spare slot, so a page is always either
  fully old or fully new and is never torn.
- **Idempotent crash recovery** that runs on every start. It is itself crash-safe: the tests kill recovery mid-way, even
  three times in a row.
- **Fault injection with real `kill -9`.** Named crash points in the engine; a harness starts a separate JVM per scenario,
  sends it SIGKILL at the chosen instruction and checks the result.
- **Ablation study.** The same faults are injected into five stores (plain file, CRC-only, CoW-only, WAL-only, full
  engine) to show what each mechanism contributes and where each one alone is not enough.
- **Interactive web dashboard.** A JavaScript port of the same engine (same bytes, same algorithm) runs in the browser,
  so you can crash it and watch recovery happen, with zero setup. It can also drive the real Java engine over HTTP.
- **Zero dependencies.** Plain JDK 17+: `FileChannel`, `ByteBuffer`, `java.util.zip.CRC32`, `com.sun.net.httpserver`.

## Results at a glance

All numbers are produced by the code in this repository (raw output in
[`java-engine/results/`](java-engine/results), full analysis in
[`java-engine/docs/EVALUATION.md`](java-engine/docs/EVALUATION.md)).

### kill -9 at every point of the write path

A transaction rewrites 4 pages from generation 1 (old) to generation 2 (new). A separate JVM is killed at the named point,
restarted, and the pages are read back.

| Crash point | Plain file | CRC only | CoW only | WAL only | **Full engine** |
|---|---|---|---|---|---|
| WAL record half written | n/a | n/a | n/a | old | **old ✅** |
| COMMIT written, not yet fsync'ed | n/a | n/a | n/a | new | **new ✅** |
| 2nd data page half written (torn) | ❌ torn, undetected | ⚠️ detected, lost | ❌ mixed | new | **new ✅** |
| torn page + WAL destroyed | ❌ torn, undetected | ⚠️ detected, lost | mixed, intact | ⚠️ detected, lost | **mixed, every page intact** |
| 2 of 4 pages updated | ❌ mixed | ❌ mixed | ❌ mixed | new | **new ✅** |
| crash while emptying the WAL | n/a | n/a | n/a | new | **new ✅** |

*Excerpt: the full table has 12 write-path scenarios plus 7 "crash during recovery" scenarios. The full engine is correct
in all 19. "old" is the correct result before the commit is durable, "new" after it.*

### Random kill -9 stress (100 trials)

| Store | Consistent | Mixed generations | Lost acknowledged commits |
|---|---|---|---|
| Plain file | 96 | **4** | 0 |
| **Full engine** | **100** | **0** | **0** |

### What the protection costs

| Mode (5,000 single-page commits) | commits/s | avg latency | p99 |
|---|---|---|---|
| Plain file + fsync (durable, unprotected) | 11,392 | 88 µs | 238 µs |
| **Full engine** (WAL + CoW + CRC32 + recovery) | **4,736** | **211 µs** | **489 µs** |

About **2.4× the cost of a plain durable write**: a commit needs two fsyncs (log, then data) instead of one. CRC32 itself is
practically free (~0.07 µs per 4 KB page with the JDK's hardware-accelerated implementation). Recovery after a real crash
takes **a few milliseconds**.

## Screenshots

<table>
  <tr>
    <td width="50%"><img src="docs/screenshots/01-write-and-commit.png" alt="Write pages and arm a crash"><br><sub><b>01 · Write & commit.</b> Write pages, build multi-page transactions and arm a crash at any point of the write path.</sub></td>
    <td width="50%"><img src="docs/screenshots/02-recovery-story.png" alt="Recovery story"><br><sub><b>02 · Recovery story.</b> Opens after every crash and explains, step by step, what was written, where it died and what recovery decided.</sub></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/04-database.png" alt="Database pages and slots"><br><sub><b>Database.</b> Every page with its two physical slots, CRC status and version. Corrupt bytes on disk and watch the checksum catch it.</sub></td>
    <td><img src="docs/screenshots/05-write-ahead-log.png" alt="Write-ahead log viewer"><br><sub><b>Write-Ahead Log.</b> The live log: records, generation and size. Watch a checkpoint empty it.</sub></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/06-crash-matrix.png" alt="Full crash matrix"><br><sub><b>Crash Lab.</b> The full matrix: every crash point × every store, 74 scenarios, with the full engine correct in all 19 of its cells.</sub></td>
    <td><img src="docs/screenshots/07-reports.png" alt="Reports from the Java engine"><br><sub><b>Reports.</b> Crash-test, benchmark and test reports measured with the real Java engine.</sub></td>
  </tr>
</table>

<details>
<summary><b>More: "How it works" tab</b></summary>
<br>
<img src="docs/screenshots/08-how-it-works.png" alt="How it works tab" width="100%">
</details>

## Architecture

```mermaid
flowchart TB
    APP["Application / Shell / HTTP API"] --> API

    subgraph ENGINE["StorageEngine  (single writer, lock file)"]
        API["StorageEngine API<br/>begin · writePage · readPage · commit · verifyAll"]
        TX["Transaction<br/>buffers page images"]
        API --> TX
    end

    TX -->|"1 · append BEGIN, PAGE_WRITE…, COMMIT<br/>2 · fsync  (durability point)"| WAL[("Write-Ahead Log<br/>minidb.wal")]
    TX -->|"3 · write each page into its spare slot"| COW["Copy-on-Write Updater<br/>write → fsync → read back → verify"]
    COW --> PM["Page Manager<br/>fixed 4 KB pages, 2 slots each"]
    PM --> CRC{{"CRC32<br/>pageId + version + data"}}
    CRC --> DATA[("Data file<br/>minidb.data")]

    subgraph START["On every open()"]
        RM["Recovery Manager<br/>scan → analyse → redo → checkpoint"]
    end
    WAL -.->|"committed transactions"| RM
    RM -.->|"replay newest committed images<br/>(idempotent, version-checked)"| COW

    FI["Fault Injector<br/>named crash points · torn writes · self kill -9"] -.-> TX
    FI -.-> COW
    FI -.-> RM
```

| Layer | Class(es) | Responsibility |
|---|---|---|
| Engine API | `StorageEngine`, `Transaction`, `EngineConfig`, `EngineStats` | Public API, single-writer lock, commit orchestration, checkpoints |
| Write-ahead log | `WriteAheadLog`, `LogRecord` | Append-only redo log with per-record CRC and log generations |
| Copy-on-write | `CopyOnWriteUpdater` | Never overwrite in place; write spare slot, fsync, verify, switch |
| Page storage | `PageManager`, `Page`, `DirSync` | Fixed 4 KB pages over `FileChannel`, slot classification, directory fsync |
| Recovery | `RecoveryManager`, `RecoveryReport` | Redo committed transactions on start-up, cut torn log tails |
| Verification | `FaultInjector`, `CrashTestHarness`, `CrashWorker`, `SelfTests`, `Benchmark`, `PlainFileStore` | Fault injection, kill -9 harness, component tests, benchmark, unprotected baseline |
| Web backend | `ApiServer`, `Json` | Optional JSON API for the dashboard (JDK `HttpServer`, no libraries) |

## How a commit survives a crash

```mermaid
sequenceDiagram
    autonumber
    participant App
    participant Engine as StorageEngine
    participant WAL as Write-Ahead Log
    participant Data as Data file (CoW slots)

    App->>Engine: tx.write(p1), tx.write(p2), tx.commit()
    Engine->>WAL: append BEGIN, PAGE_WRITE(p1), PAGE_WRITE(p2), COMMIT
    Engine->>WAL: fsync
    Note over WAL: Durability point.<br/>From here the transaction survives any crash.
    loop for each page
        Engine->>Data: write new image into the spare slot
    end
    Engine->>Data: fsync, read back, verify CRC and version
    Note over Data: The intact slot with the highest version<br/>is the current page. A torn slot fails its CRC,<br/>so the old copy stays current.
    Engine-->>App: commit() returns
    Engine->>WAL: every N commits: checkpoint (truncate)
```

**Recovery** runs inside every `StorageEngine.open()`:

1. **Scan** the WAL up to the first incomplete or corrupt record, and cut off that torn tail.
2. **Analyse**: a transaction is committed if and only if its COMMIT record is in the intact part of the log.
3. **Redo**: for each page take the newest committed image; apply it only if its version is newer than what is on disk.
4. **Checkpoint**: fsync the data file and empty the log.

Because every log record is a full page image and every redo is version-checked, recovery is **idempotent**: if it is
killed half-way, the next start simply finishes the job.

## On-disk format

**Data file** (`minidb.data`): every logical page owns two physical slots of 4,112 bytes.

```
slot   = [ CRC32 : 4B ][ pageId : 4B ][ version : 8B ][ data : 4096B ]
page N → slot 0 at offset 2N·4112,  slot 1 at offset (2N+1)·4112
```

The current copy of a page is the **intact slot with the highest version**. There is no page table to keep crash-safe.

**Write-ahead log** (`minidb.wal`): a CRC-protected 20-byte header, then length-prefixed, CRC-protected records.

```
header = [ magic | format | generation | CRC32 ]
record = [ len ][ CRC32 ][ generation, lsn, type, txId, pageId, dataLen, data ]
type   ∈ { BEGIN, PAGE_WRITE (full page image), COMMIT }
```

Every checkpoint bumps the **generation**; the reader only accepts records of the header's generation, so bytes from an
older "life" of the log can never be replayed, even if a file system persisted the new header but not the truncation.

## Quick start

### Option 1 · Live demo (nothing to install)

Open **[jatin0765.github.io/mini-db-engine](https://jatin0765.github.io/mini-db-engine/)**, press *skip, use defaults*,
then try a one-click demo such as **"Torn page write → repaired from the log"**.

### Option 2 · Run the dashboard locally

```bash
git clone https://github.com/jatin0765/mini-db-engine.git
cd mini-db-engine/web
python3 -m http.server 8000        # or VS Code → "Open with Live Server"
# open http://localhost:8000
```

The default **Browser engine** stores its database in `localStorage`. Crashes are simulated at the same named points;
"power loss" mode additionally drops, reorders or tears unsynced writes.

### Option 3 · Run the real Java engine

Requires **JDK 17+**. There are no dependencies to download.

```bash
cd java-engine
scripts/run.sh                 # interactive menu: demos, tests, crash tests, benchmark, shell, web backend
scripts/run-tests.sh           # 33 component tests
scripts/run-crash-tests.sh     # kill -9 matrix + crash-during-recovery + random-kill stress
scripts/run-benchmark.sh       # write / read / CRC / recovery benchmark
scripts/run-shell.sh           # put / get / tx / corrupt / verify by hand
scripts/run-server.sh          # HTTP backend for the dashboard's "Java engine" mode
```

Without the scripts (any OS):

```bash
javac -d out $(find src/main/java -name "*.java")
java -cp out com.jatinprakash.minidb.Main
```

Maven works too: `mvn package`, then `java -jar target/mini-db-engine.jar`.

> The crash tests start separate JVMs and kill them with a real `kill -9`. Linux, macOS and WSL are the reference
> environments; on Windows `taskkill /F` is used instead.

### Option 4 · Backend in Docker

```bash
docker build -t mini-db-engine .
docker run --rm -p 8080:8080 -v minidb-data:/data mini-db-engine
curl http://localhost:8080/api/status
```

Then switch the dashboard's **Engine** dropdown to *Java engine* and enter `http://localhost:8080`.

## Deployment

| What | Where | How |
|---|---|---|
| **Dashboard** (static, in-browser engine) | GitHub Pages | Automatic: [`.github/workflows/deploy-pages.yml`](.github/workflows/deploy-pages.yml) publishes `web/` on every push to `main`. One-time setup: *Settings → Pages → Source: **GitHub Actions***. |
| **CI** | GitHub Actions | [`.github/workflows/ci.yml`](.github/workflows/ci.yml) compiles on Java 17 and 21, runs the 33 component tests, the full kill -9 crash matrix and a random-kill stress run, and uploads the generated reports. |
| **Java backend** (optional) | Docker / any container host | [`Dockerfile`](Dockerfile): multi-stage build, runs as a non-root user, data on the `/data` volume. Honours `PORT` and `MINIDB_HOST`. |

> **About exposing the backend publicly.** The backend is a single-writer demo server: one shared database, and endpoints
> that deliberately crash and restart child processes. It is meant for local use (it binds to `127.0.0.1` unless
> `MINIDB_HOST` is set). The public demo therefore uses the in-browser engine, which needs no server at all.

## Using the engine from code

```java
try (StorageEngine db = StorageEngine.open(Path.of("data/mydb"))) {
    db.writePage(0, "hello".getBytes());                // one-page transaction

    Transaction tx = db.begin();                        // several pages, all or nothing
    tx.write(1, "alice=50".getBytes())
      .write(2, "bob=150".getBytes());
    tx.commit();                                        // durable once this returns

    byte[] page = db.readPage(1);                       // CRC32-verified; throws CorruptedPageException if damaged
    System.out.println(db.lastRecovery());              // what recovery did at start-up
    System.out.println(db.verifyAll());                 // scan every page and slot
}
```

## HTTP API

Served by `ApiServer` (JDK `HttpServer`, JSON, CORS enabled). The in-browser engine answers with exactly the same JSON
shapes, which is how the dashboard can switch between the two.

| Method | Endpoint | Description |
|---|---|---|
| `GET` | `/api/health` | Liveness check |
| `GET` | `/api/status` | Engine mode, page count, statistics, last recovery report |
| `GET` | `/api/pages` | All pages with both physical slots |
| `GET` | `/api/page/{id}` | Read one page (CRC-verified) |
| `GET` | `/api/wal` | Current write-ahead log records |
| `POST` | `/api/write` | Write one page (auto-committed transaction) |
| `POST` | `/api/tx` | Multi-page transaction, optionally with a crash point (real child JVM + `kill -9`, then recovery) |
| `POST` | `/api/corrupt` | Flip bits or tear a slot on disk |
| `POST` | `/api/verify` | Verify every page and slot |
| `POST` | `/api/checkpoint` | Force a checkpoint |
| `POST` | `/api/reset` | Delete and recreate the demo database |
| `GET` | `/api/lab/points` | List crash points for the Crash Lab |
| `POST` | `/api/lab/run` | Run one crash scenario on two stores side by side |
| `GET` | `/api/results` | Stored crash-test, benchmark and self-test reports |

## Testing and verification

| Suite | What it proves | Command |
|---|---|---|
| **Component tests** (33) | Each layer on its own: CRC detection, slot classification, WAL scan and torn tails, log generations, CoW slot alternation, transaction atomicity, single-writer lock | `scripts/run-tests.sh` |
| **Crash-point matrix** | `kill -9` at 10 named points (+ torn page, + lost WAL, + control) across 5 stores | `scripts/run-crash-tests.sh matrix` |
| **Crash during recovery** (7) | Recovery killed after 2 of 4 pages, mid torn write, before fsync, before and while emptying the log, after a torn tail, and 3 times in a row | included in the matrix run |
| **Random kill stress** | SIGKILL at a random moment; checks consistency and that no acknowledged commit is lost | `scripts/run-crash-tests.sh stress 100` |
| **Benchmark** | Write and read throughput per mode, CRC cost, recovery time vs. log size | `scripts/run-benchmark.sh` |
| **Cross-engine check** | The JavaScript crash matrix matches the Java harness output cell by cell (74/74) | Dashboard → Crash Lab → *Run all scenarios* |

The fault injector is armed with `-Dminidb.crash.point=NAME -Dminidb.crash.after=N`. With no point armed, each hook is
a single null check, so the production path is unaffected.

## Project structure

```
mini-db-engine/
├── .github/workflows/
│   ├── ci.yml                    build + tests + kill -9 crash matrix on Java 17 and 21
│   └── deploy-pages.yml          publish web/ to GitHub Pages
├── docs/screenshots/             images used in this README
├── java-engine/                  the real engine (source of truth)
│   ├── pom.xml
│   ├── scripts/                  run.sh, run-tests.sh, run-crash-tests.sh, run-benchmark.sh, run-server.sh/.bat, ...
│   ├── docs/
│   │   ├── DESIGN.md             design decisions of every layer
│   │   └── EVALUATION.md         engine vs plain file: consistency, cost, recovery time
│   ├── results/                  generated reports (crash tests, benchmark, self-tests)
│   └── src/main/java/com/jatinprakash/minidb/
│       ├── Main.java · Shell.java
│       ├── engine/               StorageEngine, Transaction, EngineConfig, EngineStats
│       ├── storage/              PageManager, Page, PageWrite, ScanReport, DirSync, exceptions
│       ├── wal/                  WriteAheadLog, LogRecord
│       ├── cow/                  CopyOnWriteUpdater
│       ├── recovery/             RecoveryManager, RecoveryReport
│       ├── fault/                FaultInjector
│       ├── crashtest/            CrashTestHarness, CrashWorker, Workload
│       ├── baseline/             PlainFileStore (unprotected comparison store)
│       ├── bench/                Benchmark
│       ├── verify/               SelfTests (no JUnit needed)
│       └── web/                  ApiServer, Json
├── web/                          interactive dashboard (static HTML/CSS/JS)
│   ├── index.html · style.css
│   ├── engine.js                 JavaScript port of the engine on a simulated disk
│   ├── browser-api.js            same JSON API as ApiServer, served in-page
│   ├── lab.js                    crash matrix, cross-checked against the Java results
│   ├── recovery-story.js         step-by-step crash explanation
│   ├── app.js · cyberpunk-ui.js  UI
│   └── results-data.js           Java reports baked in for zero-setup viewing
├── Dockerfile                    optional backend container
├── LICENSE
└── README.md
```

## Design decisions and trade-offs

| Decision | Why | Cost |
|---|---|---|
| **Redo-only log, no-steal data file** | Nothing reaches the data file before COMMIT is durable, so recovery never needs undo. Removes half of ARIES. | Pages must be held until commit |
| **Full page images in the log** | Records are self-sufficient and idempotent, and can repair a torn data page | Larger log than delta logging |
| **Copy-on-write with two slots per page** | Every page is atomic on its own, even if the log is lost; no page table to protect | 2× data-file space |
| **CRC over id + version + data** | Also catches misdirected writes and garbled headers, not just bit flips | ~0.07 µs per page |
| **One fsync per commit for the log** | All records of a transaction become durable together | Commits are fsync-bound |
| **Log generations** | Defence in depth against replaying stale log bytes after a partial truncate | A few bytes per record |
| **Directory fsync after creating files** | File fsync alone does not persist a new directory entry | One extra fsync at open |
| **Single writer (lock file)** | Keeps the core small and the correctness argument complete | No concurrent writers |

Full reasoning per layer: [`java-engine/docs/DESIGN.md`](java-engine/docs/DESIGN.md).

## Limitations

- **Storage layer only.** No SQL, indexes or concurrency control; single process, single writer.
- **`kill -9` is a very good, but not perfect, stand-in for power loss.** It keeps the OS page cache, so it cannot
  reproduce lost or reordered writes. The fsyncs that guard against those are in place, and the browser engine's
  "power loss" mode simulates them, but the Java tests cannot prove them on real hardware.
- **Corruption in the middle of the WAL** (not a crash artefact) stops recovery at that record: detected, not repaired.
- **Benchmark numbers** come from one machine and depend heavily on the disk's fsync latency. Compare rows, not absolutes.

## Author

**Jatin Prakash** · solo project: design, engine, test harness, benchmark and dashboard.

- GitHub: [@jatin0765](https://github.com/jatin0765)
- Email: [jatinprakash814@gmail.com](mailto:jatinprakash814@gmail.com)

## License

Released under the [MIT License](LICENSE). © 2026 Jatin Prakash.
