#!/usr/bin/env bash
# usage: scripts/demo.sh [--base URL] [--secret S]   (server must be running with EVAL_HOOKS_ENABLED=true)
cd "$(dirname "$0")/.."
[ -d out ] || ./scripts/build.sh
exec java -cp out com.tomato.sim.Demo "$@"
