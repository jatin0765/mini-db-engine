#!/usr/bin/env bash
# Build once, then: component tests -> demo -> crash tests -> benchmark. Stops at the first failure.
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.verify.SelfTests | tee results/selftest_output.txt
java -cp out com.jatinprakash.minidb.Main demos
java -cp out com.jatinprakash.minidb.crashtest.CrashTestHarness all 30
java -cp out com.jatinprakash.minidb.bench.Benchmark 3000
