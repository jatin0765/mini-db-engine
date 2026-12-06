#!/usr/bin/env bash
# Sourced by the other scripts. Compiles the project into ./out.
# Needs a JDK 17+ (uses 'javac'; falls back to the JDK compiler module if only 'java' is on the PATH).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
rm -rf out
mkdir -p out results data
SOURCES=$(find src/main/java -name '*.java')
if command -v javac >/dev/null 2>&1; then
  javac -d out $SOURCES
else
  java -m jdk.compiler/com.sun.tools.javac.Main -d out $SOURCES
fi
