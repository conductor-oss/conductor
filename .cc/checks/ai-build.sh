#!/bin/bash
# Check: the conductor-ai module is formatted and its main and test sources compile.
cd "$(dirname "$0")/../.." || exit 1
if [ -z "$JAVA_HOME" ] && [ -d /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi
[ -n "$GRADLE_USER_HOME" ] || { [ -d .cc-cache/gradle ] && export GRADLE_USER_HOME="$PWD/.cc-cache/gradle"; }
mkdir -p .cc-cache/ai-build
if ./gradlew :conductor-ai:spotlessCheck :conductor-ai:compileTestJava --offline --no-daemon --no-configuration-cache > .cc-cache/ai-build/log.txt 2>&1; then
  echo "ai-build OK"
  exit 0
fi
echo "FAIL: spotlessCheck or compileTestJava failed for :conductor-ai: $(grep -m1 -E 'error:|FAILED|What went wrong' -A1 .cc-cache/ai-build/log.txt | tr '\n' ' ')"
exit 1
