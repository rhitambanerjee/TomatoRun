#!/usr/bin/env bash
# Zero-dependency build: only a JDK 21+ is required (no Maven/Gradle, no downloads).
set -euo pipefail
cd "$(dirname "$0")/.."
rm -rf out && mkdir -p out
javac -d out $(find src/main -name '*.java')
echo "built -> out/"
