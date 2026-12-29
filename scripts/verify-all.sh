#!/usr/bin/env bash
# Unified offline verification gate for rikkaST (zero network, zero third-party mirrors).
#
# Usage:
#   scripts/verify-all.sh           # Full gate: JS + ESM + SQLite + 17 Node suites + Playwright + 14-module JVM tests
#   scripts/verify-all.sh --quick   # Skip Gradle JVM unit tests (fast JS/Playwright iteration)
#   scripts/verify-all.sh --jvm     # Only run 14-module JVM unit tests
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

MODE="full"
if [[ "${1:-}" == "--quick" ]]; then
  MODE="quick"
elif [[ "${1:-}" == "--jvm" ]]; then
  MODE="jvm"
fi

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
LOCAL_M2="${LOCAL_M2_DIR:-/var/tmp/local-m2}"
GRADLE_TMP="${GRADLE_TMP_DIR:-/var/tmp/gradle-tmp}"

run_js_and_smoke() {
  echo "=== [1/4] JS syntax checks ==="
  node --check app/src/main/assets/st-runtime/runtime.js
  node --check app/src/main/assets/st-runtime/panel-lite-bootstrap.js
  node --check app/src/main/assets/st-runtime/chat-stream.js
  echo "JS_SYNTAX_OK"

  echo "=== [2/4] ESM graph & Room SQLite migration checks ==="
  node scripts/esm-graph-validator.mjs
  python3 scripts/verify_room_migration_sqlite.py

  echo "=== [3/4] Live Node parity & regression suites (17 suites) ==="
  local suites=(
    scripts/bugfix-5issues-regression.test.mjs
    scripts/dim1-macro-parity.test.mjs
    scripts/dim2-regex-parity.test.mjs
    scripts/dim3-vars-swipe-bookmarks.test.mjs
    scripts/dim4-worldinfo-compat.test.mjs
    scripts/dim5-prompt-manager-openai.test.mjs
    scripts/dim7-plugins-bridge-parity.test.mjs
    scripts/group-chats-bridge.test.mjs
    scripts/room-migration-v29-v32.test.mjs
    scripts/runtime-module-linking.test.mjs
    scripts/task-dh-webview-iphonie-imggen.test.mjs
    scripts/task-e-regex-parity.test.mjs
    scripts/task-tavern-compat.test.mjs
    scripts/unit4-webview-storage-backup.test.mjs
    scripts/unit5-st-parity-and-plugins.test.mjs
    scripts/unit6-panel-lite-quiescent.test.mjs
    scripts/webview-boot-ccv3-cancel.test.mjs
  )
  node --test "${suites[@]}"

  echo "=== [4/4] Offline Playwright WebView smoke tests ==="
  python3 scripts/verify-webview-offline.py
}

run_jvm_tests() {
  local modules=(common document highlight material3 mediagen oauth search speech ui videogen web workspace ai app)
  local tasks=()
  for m in "${modules[@]}"; do
    tasks+=(":${m}:testDebugUnitTest")
  done
  echo "=== [JVM] ${#modules[@]}-module unit tests (pure offline, zero third-party mirrors) ==="
  if [[ ! -d "$LOCAL_M2" ]]; then
    echo "Local Maven2 cache missing at $LOCAL_M2; building from ~/.gradle/caches..."
    python3 scripts/build-local-offline-m2.py "$LOCAL_M2"
  fi
  mkdir -p "$GRADLE_TMP"
  ./gradlew "${tasks[@]}" \
    --init-script scripts/offline-build.init.gradle \
    -DlocalM2Dir="$LOCAL_M2" \
    -Djava.io.tmpdir="$GRADLE_TMP" \
    --offline --no-daemon

  python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
modules = ["common", "document", "highlight", "material3", "mediagen", "oauth", "search", "speech", "ui", "videogen", "web", "workspace", "ai", "app"]
total_suites = total_t = total_f = total_e = total_s = 0
for mod in modules:
    t = f = e = s = 0
    files = sorted(glob.glob(f"{mod}/build/test-results/testDebugUnitTest/TEST-*.xml"))
    for p in files:
        r = ET.parse(p).getroot()
        t += int(r.attrib.get("tests", 0))
        f += int(r.attrib.get("failures", 0))
        e += int(r.attrib.get("errors", 0))
        s += int(r.attrib.get("skipped", 0))
    total_suites += len(files); total_t += t; total_f += f; total_e += e; total_s += s
    print(f":{mod}: suites={len(files)} tests={t} pass={t-f-e-s} fail={f} err={e} skip={s}")
print(f"TOTAL: modules={len(modules)} suites={total_suites} tests={total_t} pass={total_t-total_f-total_e-total_s} fail={total_f} err={total_e} skip={total_s}")
if total_f or total_e:
    raise SystemExit(1)
PY
}

if [[ "$MODE" == "quick" ]]; then
  run_js_and_smoke
elif [[ "$MODE" == "jvm" ]]; then
  run_jvm_tests
else
  run_js_and_smoke
  run_jvm_tests
fi

echo "VERIFY_ALL_GREEN mode=$MODE"
