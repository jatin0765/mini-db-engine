#!/usr/bin/env bash
# Component tests of every layer. Exit code 0 = all passed. Output is also saved to results/selftest_output.txt
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.verify.SelfTests | tee results/selftest_output.txt
