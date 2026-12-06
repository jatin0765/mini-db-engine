package com.jatinprakash.minidb.storage;

import java.io.IOException;

/** The requested page was never written (both physical slots are empty). */
public class PageNotFoundException extends IOException {
    private final int pageId;

    public PageNotFoundException(int pageId) {
        super("No page found at pageId=" + pageId);
        this.pageId = pageId;
    }

    public int getPageId() {
        return pageId;
    }
}
