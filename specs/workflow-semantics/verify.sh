#!/bin/bash
# Validates the spec in about a minute: every model, mutant and witness, and a sample of generated
# programs. With a server URL it also runs 40 tests against that server.
#   TLA2TOOLS=/path/to/tla2tools.jar ./verify.sh [server-url]
# SEED picks the generated programs and tests; set it to run a sample again.
cd "$(dirname "$0")" || exit 1
SEED=${SEED:-$RANDOM}
echo "seed $SEED"
START=$SECONDS
python3 check.py | grep -v 'reached$\|caught by\|caught: outcome'
CHECK=${PIPESTATUS[0]}
echo "check.py: exit $CHECK after $((SECONDS - START))s"
python3 enumerate.py --size 3 --limit 100 --timeout 20 --seed "$SEED"
SWEPT=$?
echo "enumerate.py: exit $SWEPT"
SERVER=0
if [ -n "$1" ]; then
  python3 server_check.py --server "$1" --tests 40 --size 3 --jobs 6 --settle 1 --deadline 25 --seed "$SEED"
  SERVER=$?
  echo "server_check.py: exit $SERVER (any mismatches are listed above)"
fi
echo "total $((SECONDS - START))s"
[ $CHECK -eq 0 ] && [ $SWEPT -eq 0 ] && [ $SERVER -eq 0 ]
