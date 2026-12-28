#!/bin/bash
# Runs TLC on one model, from any directory: ./run.sh MC_Compose
# JAVA names the java to use; the default is the one on the PATH.
cd "$(dirname "$0")" || exit 1
J=${JAVA:-java}
T=${TLA2TOOLS:?set TLA2TOOLS to the path of tla2tools.jar}
exec "$J" -XX:+UseParallelGC -cp "$T" tlc2.TLC -workers auto -metadir "${TMPDIR:-/tmp}/tlc-$1" "$@"
