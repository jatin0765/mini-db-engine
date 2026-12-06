package com.jatinprakash.minidb.web;

import com.jatinprakash.minidb.crashtest.CrashTestHarness;
import com.jatinprakash.minidb.crashtest.CrashTestHarness.ChildResult;
import com.jatinprakash.minidb.crashtest.CrashTestHarness.LabResult;
import com.jatinprakash.minidb.crashtest.CrashTestHarness.Point;
import com.jatinprakash.minidb.crashtest.CrashTestHarness.RecoveryPoint;
import com.jatinprakash.minidb.engine.EngineConfig;
import com.jatinprakash.minidb.engine.EngineStats;
import com.jatinprakash.minidb.engine.StorageEngine;
import com.jatinprakash.minidb.engine.Transaction;
import com.jatinprakash.minidb.recovery.RecoveryReport;
import com.jatinprakash.minidb.storage.CorruptedPageException;
import com.jatinprakash.minidb.storage.Page;
import com.jatinprakash.minidb.storage.PageManager;
import com.jatinprakash.minidb.storage.PageNotFoundException;
import com.jatinprakash.minidb.storage.ScanReport;
import com.jatinprakash.minidb.wal.LogRecord;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * HTTP backend for the web frontend (../web/index.html), used when the frontend's Engine dropdown is set to "Java engine".
 *
 * A browser page - even one served by VS Code's Live Server - cannot run Java, so the real engine runs here and the
 * page talks to it over JSON (CORS is open; by default it listens on the loopback address only, see bindAddress()).
 * Built on the JDK's own com.sun.net.httpserver: no libraries to download.
 *
 * All requests are handled by ONE worker thread, so the engine (which is a single-writer engine anyway) is never
 * touched concurrently, and "close the engine, kill a child process, reopen" flows are trivially safe.
 *
 * Run:  java -cp out com.jatinprakash.minidb.web.ApiServer [port] [dataDir]      (defaults: 8080, ~/.minidb-web)
 */
public final class ApiServer {

    public static final int DEFAULT_PORT = 8080;

    private final int port;
    private final Path dir;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "minidb-api");
        t.setDaemon(false);
        return t;
    });
    private HttpServer http;
    private StorageEngine engine;          // only touched from the worker thread

    private static final class BadRequest extends RuntimeException {
        BadRequest(String msg) {
            super(msg);
        }
    }

    public ApiServer(int port, Path dir) {
        this.port = port;
        this.dir = dir;
    }

    public static Path defaultDir() {
        return Path.of(System.getProperty("user.home"), ".minidb-web");
    }

    public static void main(String[] args) throws Exception {
        String envPort = System.getenv("PORT");                       // set by container hosts (Docker, Render, ...)
        int port = args.length > 0 ? Integer.parseInt(args[0])
                : (envPort != null && !envPort.isBlank() ? Integer.parseInt(envPort.trim()) : DEFAULT_PORT);
        Path dir = args.length > 1 ? Path.of(args[1]) : defaultDir();
        ApiServer server = new ApiServer(port, dir);
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::stopQuietly));
        server.printBanner();
    }

    /** Used by the menu in Main: start, wait for Enter, stop. */
    public static void runUntilEnter(BufferedReader in) throws Exception {
        ApiServer server = new ApiServer(DEFAULT_PORT, defaultDir());
        server.start();
        server.printBanner();
        System.out.println("Press ENTER here to stop the server and return to the menu.");
        in.readLine();
        server.stop();
        System.out.println("Server stopped.");
    }

    private void printBanner() {
        System.out.println();
        System.out.println("Mini DB API is running:  http://127.0.0.1:" + port + "/api/status");
        System.out.println("Database directory:      " + dir.toAbsolutePath());
        System.out.println("Now open web/index.html (Live Server or the GitHub Pages site) and switch its Engine dropdown to 'Java engine'.");
    }

    /**
     * Loopback by default (local demo tool). Set MINIDB_HOST=0.0.0.0 to listen on all interfaces,
     * e.g. inside a Docker container.
     */
    static InetAddress bindAddress() throws java.net.UnknownHostException {
        String host = System.getenv("MINIDB_HOST");
        return host == null || host.isBlank() ? InetAddress.getLoopbackAddress() : InetAddress.getByName(host.trim());
    }

    public void start() throws Exception {
        Files.createDirectories(dir);
        worker.submit(() -> {
            openEngine();
            return null;
        }).get();
        http = HttpServer.create(new InetSocketAddress(bindAddress(), port), 0);
        http.createContext("/", this::handle);
        http.setExecutor(worker);
        http.start();
    }

    public void stop() throws Exception {
        if (http != null) {
            http.stop(0);
        }
        worker.submit(() -> {
            closeEngine();
            return null;
        }).get();
        worker.shutdown();
    }

    private void stopQuietly() {
        try {
            stop();
        } catch (Exception ignored) { }
    }

    private void openEngine() throws IOException {
        engine = StorageEngine.open(dir, EngineConfig.full().withCheckpointEvery(16));
    }

    private void closeEngine() throws IOException {
        if (engine != null) {
            StorageEngine e = engine;
            engine = null;
            e.close();
        }
    }

    private StorageEngine eng() {
        if (engine == null) {
            throw new IllegalStateException("the engine is not open - restart the API server");
        }
        return engine;
    }

    // =====================================================================================
    // HTTP plumbing
    // =====================================================================================

    private void handle(HttpExchange ex) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type");
        try {
            if (ex.getRequestMethod().equals("OPTIONS")) {
                ex.sendResponseHeaders(204, -1);
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Object result = route(ex.getRequestMethod(), ex.getRequestURI().getPath(), body);
            respond(ex, 200, result);
        } catch (BadRequest e) {
            respond(ex, 400, m("ok", false, "error", e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            respond(ex, 500, m("ok", false, "error", String.valueOf(e.getMessage() != null ? e.getMessage() : e)));
        } finally {
            ex.close();
        }
    }

    private static void respond(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] bytes = Json.toJson(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @SuppressWarnings("unchecked")
    private Object route(String method, String path, String body) throws Exception {
        Map<String, Object> in = body.isBlank() ? Map.of() : (Map<String, Object>) Json.parse(body);
        String key = method + " " + path;

        if (method.equals("GET") && path.startsWith("/api/page/")) {
            return readPage(parseInt(path.substring("/api/page/".length()), "page id"));
        }
        return switch (key) {
            case "GET /api/health" -> m("ok", true);
            case "GET /api/status" -> status();
            case "GET /api/pages" -> pages();
            case "GET /api/wal" -> wal();
            case "GET /api/results" -> results();
            case "GET /api/lab/points" -> labPoints();
            case "POST /api/write" -> write(in);
            case "POST /api/tx" -> tx(in);
            case "POST /api/corrupt" -> corrupt(in);
            case "POST /api/verify" -> verify();
            case "POST /api/checkpoint" -> checkpoint();
            case "POST /api/reset" -> reset();
            case "POST /api/lab/run" -> labRun(in);
            default -> throw new BadRequest("unknown endpoint: " + key);
        };
    }

    // =====================================================================================
    // Endpoints - live database
    // =====================================================================================

    private Object status() {
        StorageEngine e = eng();
        EngineStats s = e.stats();
        return m("ok", true, "dir", dir.toAbsolutePath().toString(), "mode", s.mode(), "pageCount", s.pageCount(),
                "stats", m("commits", s.commits(), "pagesWritten", s.pagesWritten(), "pageReads", s.pageReads(),
                        "checkpoints", s.checkpoints(), "crcFailures", s.crcFailures(), "fallbackReads", s.fallbackReads(),
                        "walBytes", s.walBytes(), "dataFileBytes", s.dataFileBytes()),
                "lastRecovery", recovery(s.lastRecovery()));
    }

    private static Map<String, Object> recovery(RecoveryReport r) {
        return m("walRecordsScanned", r.walRecordsScanned(), "committedTransactions", r.committedTransactions(),
                "incompleteTransactions", r.incompleteTransactions(), "pagesRedone", r.pagesRedone(),
                "recordsSkipped", r.recordsSkipped(), "tornTailBytesDiscarded", r.tornTailBytesDiscarded(),
                "corruptSlotsAtOpen", r.corruptSlotsAtOpen(), "unrecoverablePages", r.unrecoverablePages(),
                "millis", r.durationMillis(), "nothingToDo", r.nothingToDo(), "summary", r.summary());
    }

    private Object pages() throws IOException {
        List<Object> list = new ArrayList<>();
        for (int id : eng().pageIds()) {
            if (list.size() >= 500) break;
            list.add(pageInfo(id));
        }
        return m("ok", true, "pages", list);
    }

    /** The copy of a page that a reader would get: the intact slot with the highest version (mirrors what scan() does). */
    private record Best(int slot, Page page) {}

    private Best best(int pageId) throws IOException {
        PageManager pm = eng().pageManager();
        Best best = null;
        for (int s = 0; s < 2; s++) {
            PageManager.SlotRead r = pm.readSlot(pageId, s);
            if (r.state == PageManager.SlotState.VALID
                    && (best == null || r.page.getVersion() > best.page().getVersion())) {
                best = new Best(s, r.page);
            }
        }
        return best;
    }

    private Map<String, Object> pageInfo(int pageId) throws IOException {
        PageManager pm = eng().pageManager();
        Best best = best(pageId);
        List<Object> slots = new ArrayList<>();
        for (int s = 0; s < 2; s++) {
            PageManager.SlotRead r = pm.readSlot(pageId, s);
            boolean valid = r.state == PageManager.SlotState.VALID;
            slots.add(m("slot", s, "state", r.state.name().toLowerCase(),
                    "version", valid ? (Object) r.page.getVersion() : null,
                    "current", best != null && best.slot() == s,
                    "detail", r.detail));
        }
        String text = null;
        boolean binary = false;
        int size = 0;
        if (best != null) {
            byte[] data = best.page().getData();
            size = trimmedLength(data);
            text = preview(data);
            binary = text == null && size > 0;
            if (text != null && text.length() > 160) {
                text = text.substring(0, 160) + "...";
            }
        }
        return m("pageId", pageId, "status", best != null ? "valid" : "corrupt",
                "version", best != null ? (Object) best.page().getVersion() : null,
                "slot", best != null ? (Object) best.slot() : null,
                "text", text, "binary", binary, "size", size, "slots", slots);
    }

    private Object readPage(int pageId) {
        StorageEngine e = eng();
        long fallbacksBefore = e.stats().fallbackReads();
        try {
            byte[] data = e.readPage(pageId);
            PageManager pm = e.pageManager();
            String text = preview(data);
            return m("ok", true, "pageId", pageId, "text", text, "binary", text == null && trimmedLength(data) > 0,
                    "size", trimmedLength(data), "version", pm.currentVersion(pageId), "slot", pm.currentSlot(pageId),
                    "fallback", e.stats().fallbackReads() > fallbacksBefore);
        } catch (CorruptedPageException ex) {
            return m("ok", false, "kind", "corrupt", "error", ex.getMessage(),
                    "expectedChecksum", ex.getExpectedChecksum(), "actualChecksum", ex.getActualChecksum());
        } catch (PageNotFoundException ex) {
            return m("ok", false, "kind", "missing", "error", ex.getMessage());
        } catch (IOException ex) {
            return m("ok", false, "kind", "io", "error", ex.getMessage());
        }
    }

    private Object write(Map<String, Object> in) throws IOException {
        int pageId = intField(in, "pageId");
        byte[] data = textBytes(in);
        long t0 = System.nanoTime();
        eng().writePage(pageId, data);
        long micros = (System.nanoTime() - t0) / 1000;
        return m("ok", true, "pageId", pageId, "micros", micros, "version", eng().pageManager().currentVersion(pageId));
    }

    @SuppressWarnings("unchecked")
    private Object tx(Map<String, Object> in) throws Exception {
        Object rawWrites = in.get("writes");
        if (!(rawWrites instanceof List<?> list) || list.isEmpty()) {
            throw new BadRequest("a transaction needs at least one page write");
        }
        List<int[]> ids = new ArrayList<>();
        List<byte[]> datas = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> w = (Map<String, Object>) o;
            ids.add(new int[]{intField(w, "pageId")});
            datas.add(textBytes(w));
        }

        String crashLabel = in.get("crashPoint") instanceof String s && !s.isBlank() ? s : null;
        if (crashLabel == null) {
            Transaction tx = eng().begin();
            for (int i = 0; i < ids.size(); i++) {
                tx.write(ids.get(i)[0], datas.get(i));
            }
            long t0 = System.nanoTime();
            tx.commit();
            long micros = (System.nanoTime() - t0) / 1000;
            return m("ok", true, "crashed", false, "committed", ids.size(), "micros", micros);
        }
        return txWithCrash(ids, datas, crashLabel);
    }

    /**
     * The showpiece: really kill the writer in the middle of a commit.
     * The engine is closed (releasing the single-writer lock), a separate JVM performs the transaction with a crash
     * point armed and kills itself with SIGKILL exactly there, then the engine is re-opened - which runs crash recovery.
     */
    private Object txWithCrash(List<int[]> ids, List<byte[]> datas, String label) throws Exception {
        Point point = null;
        for (Point p : CrashTestHarness.POINTS) {
            if (p.label().equals(label) && p.name() != null && !p.deleteWal()) {
                point = p;
            }
        }
        if (point == null) {
            throw new BadRequest("unknown crash point: " + label);
        }

        List<Object> before = allPageInfos();
        closeEngine();

        List<String> args = new ArrayList<>(List.of("tx", "FULL", dir.toAbsolutePath().toString()));
        for (int i = 0; i < ids.size(); i++) {
            args.add(ids.get(i)[0] + "=b64:" + Base64.getEncoder().encodeToString(datas.get(i)));
        }
        ChildResult child = CrashTestHarness.runChild(args, point.name(), point.after());
        boolean crashed = child.output().contains("CRASHPOINT " + point.name());

        openEngine();                                  // <- crash recovery runs here
        List<Object> after = allPageInfos();

        // Did the transaction survive completely, vanish completely, or (must never happen) partially?
        // Decided by page VERSIONS, not text: every commit gives its pages a new, higher version, so this works
        // even when the new content happens to be identical to the old content.
        int applied = 0, unchanged = 0;
        for (int i = 0; i < ids.size(); i++) {
            int id = ids.get(i)[0];
            Best b = best(id);
            long afterVersion = b == null ? -1 : b.page().getVersion();
            long beforeVersion = findVersion(before, id);
            if (afterVersion > beforeVersion) {
                applied++;
            }
            if (afterVersion == beforeVersion) {
                unchanged++;
            }
        }
        String outcome;
        if (!crashed) outcome = "not_crashed";
        else if (applied == ids.size()) outcome = "applied";
        else if (unchanged == ids.size()) outcome = "rolled_back";
        else outcome = "partial";
        boolean consistent = !outcome.equals("partial");
        boolean expectationMet = switch (point.expect()) {
            case "NEW" -> outcome.equals("applied");
            case "OLD" -> outcome.equals("rolled_back");
            default -> outcome.equals("applied") || outcome.equals("rolled_back");
        };

        return m("ok", true, "crashed", crashed, "label", point.label(), "what", point.what(),
                "expect", point.expect().toLowerCase(), "outcome", outcome, "consistent", consistent,
                "expectationMet", expectationMet, "childOutput", child.output().trim(),
                "recovery", recovery(eng().lastRecovery()), "before", before, "after", after);
    }

    private List<Object> allPageInfos() throws IOException {
        List<Object> list = new ArrayList<>();
        for (int id : eng().pageIds()) {
            list.add(pageInfo(id));
        }
        return list;
    }

    /** Version of a page in a snapshot, or -1 if the page did not exist / had no intact copy. */
    @SuppressWarnings("unchecked")
    private static long findVersion(List<Object> infos, int pageId) {
        for (Object o : infos) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (((Number) m.get("pageId")).intValue() == pageId) {
                return m.get("version") instanceof Number n ? n.longValue() : -1;
            }
        }
        return -1;
    }

    private Object corrupt(Map<String, Object> in) throws IOException {
        int pageId = intField(in, "pageId");
        String kind = in.get("kind") instanceof String s ? s : "bitflip";
        Best best = best(pageId);
        PageManager pm = eng().pageManager();
        if (best == null) {
            throw new BadRequest("page " + pageId + " has no intact copy to damage");
        }
        try (RandomAccessFile raf = new RandomAccessFile(pm.path().toFile(), "rw")) {
            if (kind.equals("torn")) {
                // a crash half-way through writing the NEXT version: garbage in the spare slot only
                int spare = 1 - best.slot();
                byte[] half = new byte[2000];
                java.util.Arrays.fill(half, (byte) 0x7F);
                raf.seek(PageManager.slotOffset(pageId, spare));
                raf.write(half);
                return m("ok", true, "kind", "torn", "slot", spare,
                        "message", "Wrote 2000 bytes of garbage into the SPARE slot (slot " + spare
                                + ") - like a crash half-way through a copy-on-write update. The current copy is untouched.");
            }
            long off = PageManager.slotOffset(pageId, best.slot()) + Page.HEADER_SIZE + 3;
            raf.seek(off);
            int b = raf.read();
            raf.seek(off);
            raf.writeByte(b ^ 0xFF);
            return m("ok", true, "kind", "bitflip", "slot", best.slot(),
                    "message", "Flipped one byte of page " + pageId + " (slot " + best.slot() + ") directly on disk.");
        }
    }

    private Object verify() throws IOException {
        ScanReport r = eng().verifyAll();
        return m("ok", true, "pagesWithData", r.pagesWithData(), "validPages", r.validPages(),
                "unrecoverablePages", r.unrecoverablePages(), "corruptSlots", r.corruptSlots(),
                "maxVersion", r.maxVersion(), "unrecoverablePageIds", r.unrecoverablePageIds());
    }

    private Object checkpoint() throws IOException {
        eng().checkpoint();
        return m("ok", true, "walBytes", eng().stats().walBytes());
    }

    private Object wal() throws IOException {
        StorageEngine.WalSnapshot snap = eng().walSnapshot();
        List<LogRecord> recs = snap.records();
        List<Object> out = new ArrayList<>();
        for (int i = Math.max(0, recs.size() - 300); i < recs.size(); i++) {
            LogRecord r = recs.get(i);
            String p = r.type() == LogRecord.Type.PAGE_WRITE ? preview(r.data()) : null;
            if (p != null && p.length() > 60) {
                p = p.substring(0, 60) + "...";
            }
            out.add(m("lsn", r.lsn(), "type", r.type().name(), "txId", r.txId(),
                    "pageId", r.type() == LogRecord.Type.PAGE_WRITE ? (Object) r.pageId() : null,
                    "bytes", r.data().length, "preview", p));
        }
        return m("ok", true, "enabled", snap.enabled(), "generation", snap.generation(), "sizeBytes", snap.sizeBytes(),
                "tornBytes", snap.tornBytes(), "recordCount", recs.size(), "records", out);
    }

    private Object reset() throws IOException {
        closeEngine();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().startsWith("minidb.")).forEach(p -> p.toFile().delete());
        }
        openEngine();
        return m("ok", true);
    }

    // =====================================================================================
    // Endpoints - crash lab and reports
    // =====================================================================================

    private static Object labPoints() {
        List<Object> points = new ArrayList<>();
        List<Object> live = new ArrayList<>();
        for (Point p : CrashTestHarness.POINTS) {
            points.add(m("label", p.label(), "what", p.what(), "expect", p.expect().toLowerCase(), "group", "write path"));
            if (p.name() != null && !p.deleteWal()) {
                live.add(m("label", p.label(), "what", p.what(), "expect", p.expect().toLowerCase()));
            }
        }
        for (RecoveryPoint rp : CrashTestHarness.RECOVERY_POINTS) {
            points.add(m("label", rp.label(), "what", rp.what(), "expect", rp.expect().toLowerCase(), "group", "crash during recovery"));
        }
        return m("ok", true, "modes", List.of("PLAIN", "CRC_ONLY", "COW_ONLY", "WAL_ONLY", "FULL"),
                "points", points, "liveCrashPoints", live);
    }

    private static Object labRun(Map<String, Object> in) throws Exception {
        String mode = in.get("mode") instanceof String s ? s : "FULL";
        String label = in.get("label") instanceof String s ? s : "";
        LabResult r = CrashTestHarness.runLab(mode, label);
        return m("ok", true, "mode", r.mode(), "label", r.label(), "what", r.what(), "expect", r.expect().toLowerCase(),
                "reached", r.reached(), "outcome", r.outcome(), "passed", r.ok(), "generations", r.generations(),
                "detail", r.detail(), "recovery", r.recovery());
    }

    private static Object results() throws IOException {
        return m("ok", true, "crash", readOrEmpty("results/crash_test_results.md"),
                "benchmark", readOrEmpty("results/benchmark_results.md"),
                "selftests", readOrEmpty("results/selftest_output.txt"));
    }

    private static String readOrEmpty(String file) throws IOException {
        Path p = Path.of(file);
        return Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
    }

    // =====================================================================================
    // helpers
    // =====================================================================================

    private static Map<String, Object> m(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    private static int parseInt(String s, String what) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            throw new BadRequest(what + " must be a whole number");
        }
    }

    private static int intField(Map<String, Object> in, String name) {
        Object v = in.get(name);
        if (v instanceof Number n && n.doubleValue() >= 0 && n.doubleValue() == Math.floor(n.doubleValue())) {
            return n.intValue();
        }
        if (v instanceof String s) {
            return parseInt(s, name);
        }
        throw new BadRequest(name + " must be a whole number >= 0");
    }

    private static byte[] textBytes(Map<String, Object> in) {
        String text = in.get("text") instanceof String s ? s : "";
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        if (data.length > Page.PAGE_SIZE) {
            throw new BadRequest("a page holds at most " + Page.PAGE_SIZE + " bytes (this text is " + data.length + ")");
        }
        return data;
    }

    private static int trimmedLength(byte[] data) {
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return end;
    }

    private static byte[] trimZeros(byte[] data) {
        return java.util.Arrays.copyOf(data, trimmedLength(data));
    }

    /** Text of a page, or null if it is empty/binary. */
    private static String preview(byte[] data) {
        int end = trimmedLength(data);
        if (end == 0) {
            return "";
        }
        String t = new String(data, 0, end, StandardCharsets.UTF_8);
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if ((c < 32 && c != '\n' && c != '\t' && c != '\r') || c == '\uFFFD') {
                return null;
            }
        }
        return t;
    }
}
