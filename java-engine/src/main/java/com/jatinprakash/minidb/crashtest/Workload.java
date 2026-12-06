package com.jatinprakash.minidb.crashtest;

import com.jatinprakash.minidb.baseline.PlainFileStore;
import com.jatinprakash.minidb.engine.EngineConfig;
import com.jatinprakash.minidb.engine.StorageEngine;
import com.jatinprakash.minidb.engine.Transaction;
import com.jatinprakash.minidb.storage.CorruptedPageException;
import com.jatinprakash.minidb.storage.Page;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The workload used by the crash tests (Milestone 6).
 *
 * The database holds {@link #PAGES} pages. Every "generation" g rewrites ALL of them in one
 * transaction with a page whose 4096 bytes are the number g repeated 512 times. That makes damage
 * easy to classify after a crash:
 *   - all pages carry the same g            -> consistent (g = 1 old state, g = 2 new state)
 *   - pages carry different g               -> MIXED  (the multi-page update was applied half-way)
 *   - one page carries two different values -> TORN   (a page write was cut in the middle)
 *   - the engine throws CorruptedPageException -> corruption DETECTED (but not repaired)
 */
public final class Workload {

    public static final int PAGES = 4;
    static final String PLAIN = "PLAIN";

    private Workload() {}

    public static byte[] pageContent(long generation) {
        ByteBuffer b = ByteBuffer.allocate(Page.PAGE_SIZE);
        for (int i = 0; i < Page.PAGE_SIZE / 8; i++) {
            b.putLong(generation);
        }
        return b.array();
    }

    /** Generation stored in a page, or -1 if the page is torn (not a single repeated value). */
    public static long decode(byte[] page) {
        ByteBuffer b = ByteBuffer.wrap(page);
        long first = b.getLong();
        for (int i = 1; i < Page.PAGE_SIZE / 8; i++) {
            if (b.getLong() != first) {
                return -1;
            }
        }
        return first;
    }

    // ------------------------------------------------------------------ writing

    /** A store that can commit "generation g" (all PAGES pages at once). */
    public interface GenStore extends AutoCloseable {
        void commit(long generation) throws IOException;

        @Override
        void close() throws IOException;
    }

    public static GenStore openStore(String mode, Path dir, int checkpointEvery) throws IOException {
        Files.createDirectories(dir);
        if (PLAIN.equals(mode)) {
            PlainFileStore store = new PlainFileStore(dir.resolve("plain.data"), true);
            return new GenStore() {
                @Override
                public void commit(long g) throws IOException {
                    Map<Integer, byte[]> pages = new LinkedHashMap<>();
                    for (int i = 0; i < PAGES; i++) {
                        pages.put(i, pageContent(g));
                    }
                    store.writePages(pages);
                }

                @Override
                public void close() throws IOException {
                    store.close();
                }
            };
        }
        StorageEngine engine = StorageEngine.open(dir, EngineConfig.forMode(mode).withCheckpointEvery(checkpointEvery));
        return new GenStore() {
            @Override
            public void commit(long g) throws IOException {
                Transaction tx = engine.begin();
                for (int i = 0; i < PAGES; i++) {
                    tx.write(i, pageContent(g));
                }
                tx.commit();
            }

            @Override
            public void close() throws IOException {
                engine.close();
            }
        };
    }

    public static void commitGeneration(String mode, Path dir, long generation, int checkpointEvery) throws IOException {
        try (GenStore s = openStore(mode, dir, checkpointEvery)) {
            s.commit(generation);
        }
    }

    // ------------------------------------------------------------------ verifying

    public enum Kind { CONSISTENT, MIXED, TORN_SILENT, DETECTED, OPEN_FAILED }

    /** What the database looks like after the crash + restart. */
    public record Verdict(Kind kind, long generation, List<Long> generations, String detail, String recovery) {
        public boolean consistentAt(long g) {
            return kind == Kind.CONSISTENT && generation == g;
        }
    }

    /** Re-opens the store (which runs crash recovery for the engine modes) and classifies what it finds. */
    public static Verdict verify(String mode, Path dir) {
        List<Long> gens = new ArrayList<>();
        String recovery = "";
        try {
            if (PLAIN.equals(mode)) {
                try (PlainFileStore s = new PlainFileStore(dir.resolve("plain.data"), false)) {
                    for (int i = 0; i < PAGES; i++) {
                        gens.add(decode(s.readPage(i)));
                    }
                }
            } else {
                try (StorageEngine e = StorageEngine.open(dir, EngineConfig.forMode(mode).withCheckpointEvery(1))) {
                    recovery = e.lastRecovery().summary();
                    for (int i = 0; i < PAGES; i++) {
                        try {
                            gens.add(decode(e.readPage(i)));
                        } catch (CorruptedPageException ex) {
                            return new Verdict(Kind.DETECTED, -1, gens, "page " + i + ": " + ex.getMessage(), recovery);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            return new Verdict(Kind.OPEN_FAILED, -1, gens, ex.toString(), recovery);
        }

        if (gens.stream().anyMatch(g -> g < 0)) {
            return new Verdict(Kind.TORN_SILENT, -1, gens, "a page contains two different generations", recovery);
        }
        long first = gens.get(0);
        boolean same = gens.stream().allMatch(g -> g == first);
        return new Verdict(same ? Kind.CONSISTENT : Kind.MIXED, same ? first : -1, gens, "", recovery);
    }
}
