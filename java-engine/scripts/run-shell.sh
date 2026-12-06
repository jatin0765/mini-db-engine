#!/usr/bin/env bash
# Interactive shell: put/get/tx/verify/corrupt ... Try: kill -9 it mid-way and start it again.
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.Shell "$@"
