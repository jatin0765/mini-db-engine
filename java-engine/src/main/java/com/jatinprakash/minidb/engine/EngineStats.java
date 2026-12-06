package com.jatinprakash.minidb.engine;

import com.jatinprakash.minidb.recovery.RecoveryReport;

/** Snapshot of engine counters (handy for the demo, the shell and the upcoming frontend). */
public record EngineStats(String mode, long commits, long pagesWritten, long pageReads, long checkpoints,
                          long crcFailures, long fallbackReads, long walBytes, long dataFileBytes,
                          int pageCount, RecoveryReport lastRecovery) {
}
