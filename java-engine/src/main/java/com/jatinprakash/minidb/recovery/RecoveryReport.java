package com.jatinprakash.minidb.recovery;

/**
 * What the Recovery Manager found and did at startup (Milestone 4).
 *
 * @param walRecordsScanned      intact records read from the WAL
 * @param committedTransactions  transactions that have a COMMIT record (their changes must survive)
 * @param incompleteTransactions transactions cut off by the crash (their changes are discarded)
 * @param pagesRedone            pages that were (re)written from the log
 * @param recordsSkipped         committed page records not applied (already on disk, or superseded)
 * @param tornTailBytesDiscarded bytes of half-written log record dropped from the end of the WAL
 * @param corruptSlotsAtOpen     physical page slots that failed their CRC when the file was opened
 * @param unrecoverablePages     pages that still have no intact copy after recovery
 * @param durationNanos          time recovery took
 */
public record RecoveryReport(int walRecordsScanned, int committedTransactions, int incompleteTransactions,
                             int pagesRedone, int recordsSkipped, long tornTailBytesDiscarded,
                             int corruptSlotsAtOpen, int unrecoverablePages, long durationNanos) {

    public static RecoveryReport none() {
        return new RecoveryReport(0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** True when the engine was shut down cleanly / had nothing to recover. */
    public boolean nothingToDo() {
        return walRecordsScanned == 0 && tornTailBytesDiscarded == 0 && corruptSlotsAtOpen == 0;
    }

    public double durationMillis() {
        return durationNanos / 1_000_000.0;
    }

    public String summary() {
        return "wal_records=" + walRecordsScanned
                + " committed_tx=" + committedTransactions
                + " incomplete_tx=" + incompleteTransactions
                + " pages_redone=" + pagesRedone
                + " skipped=" + recordsSkipped
                + " torn_tail_bytes=" + tornTailBytesDiscarded
                + " corrupt_slots_at_open=" + corruptSlotsAtOpen
                + " unrecoverable=" + unrecoverablePages
                + String.format(" time=%.2fms", durationMillis());
    }

    @Override
    public String toString() {
        return "RecoveryReport{" + summary() + "}";
    }
}
