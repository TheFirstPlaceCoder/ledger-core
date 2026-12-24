#!/bin/sh
set -eu
set +e
./mvnw -B clean verify >/tmp/ledger-verify.log 2>&1
status=$?
set -e
cat /tmp/ledger-verify.log
if [ -d /reports ]; then
  cp /tmp/ledger-verify.log /reports/verify.log
  for path in target/surefire-reports target/failsafe-reports target/site/jacoco; do
    if [ -d "$path" ]; then cp -R "$path" /reports/; fi
  done
fi
exit "$status"
