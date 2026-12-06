package com.jatinprakash.minidb.storage;

import java.util.List;

/**
 * Result of scanning the whole data file (done at open time and by verifyAll()).
 *
 * @param pagesWithData     logical pages that have at least one non-empty slot
 * @param validPages        pages that have at least one intact, checksum-verified copy
 * @param unrecoverablePages pages with data but NO intact copy (real corruption)
 * @param corruptSlots      individual physical slots that failed verification (e.g. torn writes)
 * @param maxVersion        highest version found among intact slots
 * @param unrecoverablePageIds ids of the unrecoverable pages
 */
public record ScanReport(int pagesWithData, int validPages, int unrecoverablePages, int corruptSlots,
                         long maxVersion, List<Integer> unrecoverablePageIds) {

    @Override
    public String toString() {
        return "ScanReport{pages=" + pagesWithData + ", valid=" + validPages + ", unrecoverable="
                + unrecoverablePages + " " + unrecoverablePageIds + ", corruptSlots=" + corruptSlots
                + ", maxVersion=" + maxVersion + "}";
    }
}
