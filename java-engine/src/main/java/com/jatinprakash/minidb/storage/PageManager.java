package com.jatinprakash.minidb.storage;

import com.jatinprakash.minidb.fault.FaultInjector;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Milestone 1 - Basic Storage Layer  (fixed-size pages via FileChannel + ByteBuffer)
 * Milestone 2 - CRC32 verification on every read
 * Milestone 5 - two physical slots per logical page, so a page can be replaced copy-on-write
 *
 * Data-file layout: logical page N owns two physical slots,
 * <pre>
 *   slot 0 at offset (2N)   * TOTAL_PAGE_SIZE
 *   slot 1 at offset (2N+1) * TOTAL_PAGE_SIZE
 * </pre>
 * The CURRENT copy of a page is the intact (CRC-verified) slot with the highest version.
 * A slot is EMPTY (never written), VALID, or CORRUPT (checksum/size/page-id mismatch).
 *
 * This class only does slot I/O + verification + bookkeeping. WHERE a new copy goes is decided
 * by {@code CopyOnWriteUpdater} (Milestone 5); WHEN it is allowed is decided by the WAL (Milestone 3).
 * {@link #writePage(Page)} is the original Milestone-1/2 behaviour (in-place, always slot 0) and is
 * kept so that "checksums only" can be measured and demonstrated on its own.
 */
public class PageManager implements AutoCloseable {

    public enum SlotState { EMPTY, VALID, CORRUPT }

    /** Outcome of reading + verifying one physical slot. */
    public static final class SlotRead {
        public final SlotState state;
        public final Page page;             // only when VALID
        public final String detail;         // only when CORRUPT
        public final long storedChecksum;
        public final long actualChecksum;

        private SlotRead(SlotState state, Page page, String detail, long stored, long actual) {
            this.state = state;
            this.page = page;
            this.detail = detail;
            this.storedChecksum = stored;
            this.actualChecksum = actual;
        }

        static SlotRead empty() { return new SlotRead(SlotState.EMPTY, null, null, 0, 0); }
        static SlotRead valid(Page p, long crc) { return new SlotRead(SlotState.VALID, p, null, crc, crc); }
        static SlotRead corrupt(String detail, long stored, long actual) {
            return new SlotRead(SlotState.CORRUPT, null, detail, stored, actual);
        }
    }

    private static final class PageState {
        int currentSlot = -1;                 // -1 = no intact copy
        long version = -1;
        final boolean[] slotCorrupt = new boolean[2];
        long storedChecksum;
        long actualChecksum;
        String corruptDetail = "no intact copy";
    }

    private final Path path;
    private final FileChannel channel;
    private final Map<Integer, PageState> table = new HashMap<>();
    private long crcFailures;
    private long fallbackReads;

    public PageManager(Path dataFilePath) throws IOException {
        this.path = dataFilePath;
        RandomAccessFile raf = new RandomAccessFile(dataFilePath.toFile(), "rw");
        this.channel = raf.getChannel();
        try {
            scan();
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    public Path path() {
        return path;
    }

    public static long slotOffset(int pageId, int slot) {
        return ((long) pageId * 2 + slot) * Page.TOTAL_PAGE_SIZE;
    }

    // ------------------------------------------------------------------ slot level

    /**
     * Reads one physical slot and verifies it.
     * Fixes two problems of the first version: short reads (a torn/incomplete page at the end
     * of the file) are reported as CORRUPT instead of crashing with BufferUnderflowException,
     * and the read loops until the buffer is full instead of trusting a single read() call.
     */
    public synchronized SlotRead readSlot(int pageId, int slot) throws IOException {
        long offset = slotOffset(pageId, slot);
        ByteBuffer buf = ByteBuffer.allocate(Page.TOTAL_PAGE_SIZE);
        int total = 0;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, offset + total);
            if (n < 0) {
                break; // EOF
            }
            total += n;
        }
        byte[] raw = buf.array();

        if (allZero(raw, total)) {
            return SlotRead.empty();       // never written (or only sparse-extended)
        }
        if (total < Page.TOTAL_PAGE_SIZE) {
            return SlotRead.corrupt("short page: only " + total + " of " + Page.TOTAL_PAGE_SIZE
                    + " bytes present (torn/incomplete write)", 0, 0);
        }

        ByteBuffer rb = ByteBuffer.wrap(raw);
        long stored = rb.getInt() & 0xFFFFFFFFL;
        int storedId = rb.getInt();
        long version = rb.getLong();
        byte[] data = new byte[Page.PAGE_SIZE];
        rb.get(data);

        Page page = new Page(storedId, version, data);
        long actual = page.computeChecksum();

        // compare as unsigned 32-bit values since CRC32 values can exceed Integer.MAX_VALUE
        if (stored != actual) {
            return SlotRead.corrupt("checksum mismatch", stored, actual);
        }
        if (storedId != pageId) {
            return SlotRead.corrupt("misdirected write: slot holds page " + storedId, stored, actual);
        }
        return SlotRead.valid(page, actual);
    }

    /** Writes a full page image into one physical slot (no fsync, no bookkeeping). */
    public synchronized void writeSlot(int pageId, int slot, Page page) throws IOException {
        if (slot != 0 && slot != 1) {
            throw new IllegalArgumentException("slot must be 0 or 1");
        }
        if (page.getPageId() != pageId) {
            throw new IllegalArgumentException("page id mismatch: " + page.getPageId() + " vs " + pageId);
        }
        FaultInjector.writeFully(channel, page.toDiskBuffer(), slotOffset(pageId, slot), "DATA_TORN_PAGE_WRITE");
    }

    /** Flush all pending writes of the data file to the storage device. */
    public synchronized void sync() throws IOException {
        channel.force(true);
    }

    // ------------------------------------------------------------------ logical level

    /** Which slot a copy-on-write update of this page must write into (never the current one). */
    public synchronized int inactiveSlot(int pageId) {
        PageState st = table.get(pageId);
        if (st == null || st.currentSlot < 0) {
            return 0;
        }
        return 1 - st.currentSlot;
    }

    /** Declare {@code slot} the current copy of the page (called once that copy is verified). */
    public synchronized void switchTo(int pageId, int slot, long version) {
        PageState st = table.computeIfAbsent(pageId, k -> new PageState());
        st.currentSlot = slot;
        st.version = version;
        st.slotCorrupt[slot] = false;
    }

    /** Version of the current intact copy of a page, or -1 if it has none. */
    public synchronized long currentVersion(int pageId) {
        PageState st = table.get(pageId);
        return (st == null || st.currentSlot < 0) ? -1 : st.version;
    }

    public synchronized int currentSlot(int pageId) {
        PageState st = table.get(pageId);
        return st == null ? -1 : st.currentSlot;
    }

    /**
     * Reads the current copy of a page and re-verifies its CRC32 straight from disk.
     *
     * @throws PageNotFoundException  page was never written
     * @throws CorruptedPageException no intact copy of the page exists
     */
    public synchronized Page readPage(int pageId) throws IOException {
        PageState st = table.get(pageId);
        if (st == null) {
            throw new PageNotFoundException(pageId);
        }
        if (st.currentSlot < 0) {
            throw new CorruptedPageException(pageId, st.storedChecksum, st.actualChecksum, st.corruptDetail);
        }

        SlotRead r = readSlot(pageId, st.currentSlot);
        if (r.state == SlotState.VALID) {
            return r.page;
        }

        // The copy we trusted no longer verifies (bit rot / tampering after open).
        crcFailures++;
        int failed = st.currentSlot;
        st.slotCorrupt[failed] = true;
        SlotRead other = readSlot(pageId, 1 - failed);
        if (other.state == SlotState.VALID) {
            fallbackReads++;                       // visible in stats: an OLDER copy is being served
            st.currentSlot = 1 - failed;
            st.version = other.page.getVersion();
            return other.page;
        }
        st.currentSlot = -1;
        st.storedChecksum = r.storedChecksum;
        st.actualChecksum = r.actualChecksum;
        st.corruptDetail = r.detail;
        throw new CorruptedPageException(pageId, r.storedChecksum, r.actualChecksum, r.detail);
    }

    /**
     * Milestone 1/2 behaviour: write the page IN PLACE (slot 0) and flush it.
     * No protection against a crash in the middle of this write - it can only be DETECTED afterwards.
     */
    public synchronized void writePage(Page page) throws IOException {
        writePageUnsynced(page);
        sync();
    }

    public synchronized void writePageUnsynced(Page page) throws IOException {
        writeSlot(page.getPageId(), 0, page);
        switchTo(page.getPageId(), 0, page.getVersion());
    }

    // ------------------------------------------------------------------ scanning / stats

    /** Re-reads every slot of the file, verifies it, and rebuilds the in-memory page table. */
    public synchronized ScanReport scan() throws IOException {
        table.clear();
        long pairSize = 2L * Page.TOTAL_PAGE_SIZE;
        long pages = (channel.size() + pairSize - 1) / pairSize;

        int withData = 0, valid = 0, unrecoverable = 0, corruptSlots = 0;
        long maxVersion = 0;
        List<Integer> unrecoverableIds = new ArrayList<>();

        for (int pid = 0; pid < pages; pid++) {
            SlotRead r0 = readSlot(pid, 0);
            SlotRead r1 = readSlot(pid, 1);
            if (r0.state == SlotState.EMPTY && r1.state == SlotState.EMPTY) {
                continue;
            }
            withData++;
            PageState st = new PageState();
            st.slotCorrupt[0] = r0.state == SlotState.CORRUPT;
            st.slotCorrupt[1] = r1.state == SlotState.CORRUPT;
            corruptSlots += (st.slotCorrupt[0] ? 1 : 0) + (st.slotCorrupt[1] ? 1 : 0);

            SlotRead best = null;
            int bestSlot = -1;
            if (r0.state == SlotState.VALID) { best = r0; bestSlot = 0; }
            if (r1.state == SlotState.VALID
                    && (best == null || r1.page.getVersion() > best.page.getVersion())) {
                best = r1; bestSlot = 1;
            }
            if (best == null) {
                SlotRead bad = r0.state == SlotState.CORRUPT ? r0 : r1;
                st.storedChecksum = bad.storedChecksum;
                st.actualChecksum = bad.actualChecksum;
                st.corruptDetail = bad.detail;
                unrecoverable++;
                unrecoverableIds.add(pid);
            } else {
                st.currentSlot = bestSlot;
                st.version = best.page.getVersion();
                maxVersion = Math.max(maxVersion, st.version);
                valid++;
            }
            table.put(pid, st);
        }
        return new ScanReport(withData, valid, unrecoverable, corruptSlots, maxVersion, unrecoverableIds);
    }

    public synchronized long maxVersion() {
        long max = 0;
        for (PageState st : table.values()) {
            if (st.currentSlot >= 0) {
                max = Math.max(max, st.version);
            }
        }
        return max;
    }

    public synchronized int corruptSlotCount() {
        int n = 0;
        for (PageState st : table.values()) {
            n += (st.slotCorrupt[0] ? 1 : 0) + (st.slotCorrupt[1] ? 1 : 0);
        }
        return n;
    }

    public synchronized int unrecoverablePageCount() {
        int n = 0;
        for (PageState st : table.values()) {
            if (st.currentSlot < 0) {
                n++;
            }
        }
        return n;
    }

    public synchronized List<Integer> pageIds() {
        return new ArrayList<>(new TreeSet<>(table.keySet()));
    }

    public synchronized long crcFailures() { return crcFailures; }

    public synchronized long fallbackReads() { return fallbackReads; }

    public synchronized long fileSize() throws IOException { return channel.size(); }

    private static boolean allZero(byte[] b, int len) {
        for (int i = 0; i < len; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public synchronized void close() throws IOException {
        channel.close();
    }
}
