#!/usr/bin/env bash
# Real kill -9 crash tests (Milestone 6).
#   scripts/run-crash-tests.sh            -> crash-point matrix + random-kill stress (30 trials)
#   scripts/run-crash-tests.sh matrix     -> only the crash-point matrix
#   scripts/run-crash-tests.sh stress 100 -> only the stress test, 100 trials per mode
# Results: results/crash_test_results.md   (Linux/macOS; on Windows it falls back to taskkill /F)
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.crashtest.CrashTestHarness "${@:-all}"
