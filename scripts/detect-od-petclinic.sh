#!/usr/bin/env bash
# detect-od-petclinic.sh — build test-order locally, then run detect-dependencies on
# spring-petclinic to verify that LocalePolluterTest/LocaleVictimTest is caught.
#
# Usage:
#   ./scripts/detect-od-petclinic.sh [--stop-on-first]
#
# Options:
#   --stop-on-first   Stop as soon as the first OD pair is detected (faster)
#
# Exit codes:
#   0  OD bug detected (expected — LocalePolluterTest is a deliberate polluter)
#   1  OD bug NOT detected (regression — detection is broken)
#   2  Build or configuration error
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$SCRIPT_DIR/.."
PETCLINIC="$ROOT/third-party/spring-petclinic"
# Resolve the effective plugin version from the checkout's own pom (not a
# hardcoded pin). help:evaluate is the goal that evaluates the expression.
PLUGIN_VERSION="$(mvn -B -ntp -q -f "$ROOT/pom.xml" help:evaluate -Dexpression=project.version -DforceStdout 2>/dev/null)"
if [[ -z "$PLUGIN_VERSION" ]]; then
    log "ERROR: could not resolve test-order plugin version from $ROOT/pom.xml"
    exit 2
fi
STOP_ON_FIRST=false

while [[ $# -gt 0 ]]; do
    case "$1" in
        --stop-on-first) STOP_ON_FIRST=true; shift ;;
        *) echo "Unknown option: $1" >&2; exit 2 ;;
    esac
done

log() { echo "$(date +%H:%M:%S) [detect-od-petclinic] $*"; }

# ── 1. Build and install the plugin locally ───────────────────────────────────
log "Installing test-order plugin to local Maven repository..."
mvn -f "$ROOT/pom.xml" install -pl test-order-maven-plugin -am \
    -Dspotless.check.skip=true -Dcheckstyle.skip=true \
    -DskipTests -q
log "Plugin installed."

# ── 2. Learn run — populate the dependency index ─────────────────────────────
log "Running learn pass to populate dependency index..."
# Remove any stale report from a prior invocation BEFORE detection so this
# run's result is the only possible source of truth.
REPORT="$PETCLINIC/.test-order/detection/od-detection-report.json"
rm -f "$REPORT"
mvn -f "$PETCLINIC/pom.xml" \
    "me.bechberger:test-order-maven-plugin:${PLUGIN_VERSION}:learn" \
    -Dmaven.gitcommitid.skip=true \
    -Dspotless.check.skip=true \
    --batch-mode -q
log "Learn pass complete."

# ── 3. Run detect-dependencies on petclinic ───────────────────────────────────
log "Running detect-dependencies on spring-petclinic..."
log "(LocalePolluterTest/LocaleVictimTest should be flagged as an order-dependent pair)"

set +e
mvn -f "$PETCLINIC/pom.xml" \
    "me.bechberger:test-order-maven-plugin:${PLUGIN_VERSION}:detect-dependencies" \
    -Dtestorder.detect.algorithm=combined \
    -Dtestorder.detect.timeBudget=200 \
    -Dtestorder.detect.stopOnFirst="${STOP_ON_FIRST}" \
    -Dmaven.gitcommitid.skip=true \
    -Dspotless.check.skip=true \
    --batch-mode 2>&1 | tee "$ROOT/target/detect-od-petclinic.log"
MVN_EXIT=${PIPESTATUS[0]}
set -e

if [[ $MVN_EXIT -ne 0 ]]; then
    log "ERROR: mvn exited with code $MVN_EXIT — check target/detect-od-petclinic.log"
    exit 2
fi

# Parse with a set -e-safe guard: a missing or corrupt report is a
# configuration error (exit 2); exit 1 is reserved for a valid report
# without the expected finding.
if ! FINDING_COUNT="$(python3 - "$REPORT" <<'PYEOF'
import json, sys
try:
    data = json.load(open(sys.argv[1]))
    findings = data.get("findings", [])
    if not isinstance(findings, list):
        print("ERROR: findings is not a list", file=sys.stderr)
        sys.exit(2)
    print(len(findings))
    for f in findings:
        victim = f.get("victim", "?")
        ftype  = f.get("type", "?")
        chain  = " -> ".join(f.get("dependencyChain", []))
        print(f"  [{ftype}] victim={victim}  chain={chain}", file=sys.stderr)
except (json.JSONDecodeError, FileNotFoundError) as e:
    print(f"ERROR: {e}", file=sys.stderr)
    sys.exit(2)
PYEOF
)"; then
    log "ERROR: Failed to parse detection report (missing or invalid: $REPORT)"
    exit 2
fi

if [[ "$FINDING_COUNT" -gt 0 ]]; then
    log "SUCCESS: ${FINDING_COUNT} OD finding(s) detected."
    exit 0
else
    log "FAILURE: No OD findings — detection did not catch the expected pair."
    exit 1
fi
