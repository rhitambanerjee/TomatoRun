#!/usr/bin/env bash
# usage: scripts/simulate.sh [--base URL] [--orders 200] [--riders 100] [--duration 60] ...
# Target must run with EVAL_HOOKS_ENABLED=true. Defaults to http://localhost:8080
set -euo pipefail
cd "$(dirname "$0")/.."
[ -d out ] || ./scripts/build.sh
java -cp out com.tomato.sim.Simulator "$@"
