package com.jatinprakash.minidb.engine;

/**
 * Which protection mechanisms are switched on. The full engine has all of them; the partial
 * presets exist so the crash tests and benchmarks can show what each mechanism buys on its own
 * (an "ablation study").
 *
 * <pre>
 *   CRC_ONLY : in-place page writes + CRC32 (detects damage, cannot repair it)   = Milestones 1-2
 *   WAL_ONLY : WAL + in-place page writes (+CRC)                                 = Milestones 1-4
 *   COW_ONLY : copy-on-write page replacement (+CRC), no log
 *   FULL     : WAL + recovery + copy-on-write + CRC32                            = everything
 * </pre>
 */
public final class EngineConfig {

    public final boolean useWal;
    public final boolean useCow;
    /** After this many commits the WAL is emptied (checkpoint). Only relevant when useWal. */
    public final int checkpointEveryCommits;

    private EngineConfig(boolean useWal, boolean useCow, int checkpointEveryCommits) {
        this.useWal = useWal;
        this.useCow = useCow;
        this.checkpointEveryCommits = Math.max(1, checkpointEveryCommits);
    }

    public static EngineConfig full()    { return new EngineConfig(true, true, 32); }
    public static EngineConfig crcOnly() { return new EngineConfig(false, false, 1); }
    public static EngineConfig walOnly() { return new EngineConfig(true, false, 32); }
    public static EngineConfig cowOnly() { return new EngineConfig(false, true, 1); }

    public static EngineConfig forMode(String mode) {
        return switch (mode) {
            case "FULL" -> full();
            case "CRC_ONLY" -> crcOnly();
            case "WAL_ONLY" -> walOnly();
            case "COW_ONLY" -> cowOnly();
            default -> throw new IllegalArgumentException("Unknown engine mode: " + mode);
        };
    }

    public EngineConfig withCheckpointEvery(int commits) {
        return new EngineConfig(useWal, useCow, commits);
    }

    public String modeName() {
        if (useWal && useCow) return "FULL";
        if (useWal) return "WAL_ONLY";
        if (useCow) return "COW_ONLY";
        return "CRC_ONLY";
    }

    @Override
    public String toString() {
        return modeName() + "{checkpointEvery=" + checkpointEveryCommits + "}";
    }
}
