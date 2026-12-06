#!/usr/bin/env bash
# Starts the Java backend so ../web (the frontend) can drive the real engine in "Java engine" mode.
# Then open ../web/index.html with Live Server and switch its Engine dropdown to "Java engine".
#   scripts/run-server.sh [port] [dataDir]
source "$(dirname "$0")/_build.sh"
java -cp out com.jatinprakash.minidb.web.ApiServer "$@"
