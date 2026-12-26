#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
# Settings (API keys etc.) are read by the Java app itself from the environment or from ./.env (gitignored).
./scripts/build.sh
exec java -cp out com.tomato.Main
