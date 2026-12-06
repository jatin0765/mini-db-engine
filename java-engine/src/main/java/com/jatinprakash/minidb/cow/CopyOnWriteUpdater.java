package com.jatinprakash.minidb.cow;

import com.jatinprakash.minidb.fault.FaultInjector;
import com.jatinprakash.minidb.storage.Page;
import com.jatinprakash.minidb.storage.PageManager;
import com.jatinprakash.minidb.storage.PageWrite;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Milestone 5 - Copy-on-Write page replacement.
 *
 * A page is NEVER overwritten in place. Every logical page has two physical slots; an update
 * <ol>
 *   <li>PREPARES the new version in the slot that is not current (the old version stays untouched),</li>
 *   <li>flushes it to disk,</li>
 *   <li>VERIFIES it by reading it back and checking CRC32 + version,</li>
 *   <li>and only then SWITCHES the page over to the new copy.</li>
 * </ol>
 * The "switch" needs no extra write: the new slot becoming intact IS the switch, because the current
 * copy of a page is defined as the intact slot with the highest version. If the crash hits while the
 * new copy is half written, its CRC fails, and the untouched old copy is still the current one.
 * So at every instant a page is either completely old or completely new - never half of each.
 */
public class CopyOnWriteUpdater {

    private final PageManager pages;

    public CopyOnWriteUpdater(PageManager pages) {
        this.pages = pages;
    }

    /** Applies a batch (at most one write per page) with a single fsync. */
    public void applyAll(List<PageWrite> writes) throws IOException {
        record Prepared(int pageId, int slot, long version) {}
        List<Prepared> prepared = new ArrayList<>(writes.size());

        // 1. prepare every new copy next to its old copy
        for (PageWrite w : writes) {
            int target = pages.inactiveSlot(w.pageId());
            pages.writeSlot(w.pageId(), target, new Page(w.pageId(), w.version(), w.data()));
            prepared.add(new Prepared(w.pageId(), target, w.version()));
            FaultInjector.checkpoint("APPLY_AFTER_PAGE_WRITE");
        }
        FaultInjector.checkpoint("APPLY_BEFORE_SYNC");

        // 2. make them durable
        pages.sync();

        // 3. verify what is on disk, then 4. switch
        for (Prepared p : prepared) {
            PageManager.SlotRead check = pages.readSlot(p.pageId(), p.slot());
            if (check.state != PageManager.SlotState.VALID || check.page.getVersion() != p.version()) {
                throw new IOException("Copy-on-write verification failed for page " + p.pageId()
                        + " (slot " + p.slot() + ": " + check.state + ")");
            }
        }
        for (Prepared p : prepared) {
            pages.switchTo(p.pageId(), p.slot(), p.version());
        }
    }

    /** Convenience for a single page. */
    public void update(int pageId, long version, byte[] data) throws IOException {
        applyAll(List.of(new PageWrite(pageId, version, data)));
    }
}
