#!/usr/bin/env bash
# Write/read cost, CRC32 cost and recovery time. Optional argument: number of write operations (default 3000).
# Results: results/benchmark_results.md
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.bench.Benchmark "${@:-3000}"
