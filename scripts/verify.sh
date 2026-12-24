#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
reports=test-reports/host
mkdir -p "$reports"
status=0
./mvnw -B clean verify "$@" >"$reports/verify.log" 2>&1 || status=$?
cat "$reports/verify.log"
for path in target/surefire-reports target/failsafe-reports target/site/jacoco; do
  if [ -d "$path" ]; then
    mkdir -p "$reports/$(basename "$path")"
    cp -R "$path/." "$reports/$(basename "$path")/"
  fi
done
exit "$status"
