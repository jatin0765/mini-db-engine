package com.jatinprakash.minidb.engine;

import com.jatinprakash.minidb.storage.Page;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A group of page writes that becomes visible - and survives a crash - ALL OR NOTHING.
 * Writes are buffered here; nothing is logged or written until {@link #commit()}.
 */
public final class Transaction {

    private final StorageEngine engine;
    private final Map<Integer, byte[]> writes = new LinkedHashMap<>();
    private boolean finished;

    Transaction(StorageEngine engine) {
        this.engine = engine;
    }

    /** Stage a new content for a page. Writing the same page twice keeps the last content. */
    public Transaction write(int pageId, byte[] data) {
        if (finished) {
            throw new IllegalStateException("transaction already finished");
        }
        if (pageId < 0) {
            throw new IllegalArgumentException("pageId must be >= 0");
        }
        if (data.length > Page.PAGE_SIZE) {
            throw new IllegalArgumentException("data exceeds page size (" + Page.PAGE_SIZE + " bytes)");
        }
        writes.put(pageId, data.clone());
        return this;
    }

    public int size() {
        return writes.size();
    }

    Map<Integer, byte[]> writes() {
        return writes;
    }

    public void commit() throws IOException {
        if (finished) {
            throw new IllegalStateException("transaction already finished");
        }
        finished = true;
        engine.commit(this);
    }

    public void abort() {
        finished = true;
        writes.clear();
    }
}
