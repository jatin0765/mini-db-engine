#!/usr/bin/env bash
# One-shot demo of all milestones (M1 storage, M2 CRC32, M3 WAL, M4 recovery, M5 copy-on-write).
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.Main demos
