#!/usr/bin/env bash
# Interactive menu with every part of the project (same as running Main from IntelliJ).
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.Main "$@"
