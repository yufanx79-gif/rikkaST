#!/usr/bin/env bash
# Read-only pre-release safety checklist for rikkaST (NEVER builds an APK, NEVER prints secrets).
#
# Usage:
#   scripts/release-preflight.sh [OPTIONAL_APK_PATH]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

EXPECTED_CERT_SHA256="b01fb58500aa307fbba70a0c0f242d949b131435e81b16acbd3e5b365ee45748"
ERRORS=0

echo "=== 1. Git state ==="
HEAD_SHORT="$(git rev-parse --short HEAD)"
HEAD_FULL="$(git rev-parse HEAD)"
echo "HEAD: $HEAD_SHORT ($HEAD_FULL)"
DIRTY="$(git status --porcelain)"
if [[ -n "$DIRTY" ]]; then
  echo "WARN: working tree is dirty:"
  echo "$DIRTY"
  ERRORS=$((ERRORS + 1))
else
  echo "OK: clean working tree"
fi

echo "=== 2. Version info ==="
grep -E "versionCode|versionName" app/build.gradle.kts | head -n 4

echo "=== 3. Mirror hygiene (Gradle settings) ==="
if rg -n -i "(aliyun|tencent|huawei|ustc|tsinghua|mirrors\.)" settings.gradle.kts build-logic/settings.gradle.kts 2>/dev/null; then
  echo "FAIL: third-party mirror reference found in Gradle settings"
  ERRORS=$((ERRORS + 1))
else
  echo "OK: no third-party mirrors in Gradle settings"
fi

echo "=== 4. Signing config presence (no secret values printed) ==="
if git check-ignore -q local.properties; then
  echo "OK: local.properties is gitignored"
else
  echo "FAIL: local.properties is NOT gitignored!"
  ERRORS=$((ERRORS + 1))
fi
if [[ -f local.properties ]]; then
  python3 - <<'PY'
import pathlib, sys
props = {}
for line in pathlib.Path("local.properties").read_text(encoding="utf-8").splitlines():
    s = line.strip()
    if s and not s.startswith("#") and "=" in s:
        k, v = s.split("=", 1)
        props[k.strip()] = v.strip()
ok = True
for k in ["sdk.dir", "chaquopy.python", "storeFile", "keyAlias", "storePassword", "keyPassword"]:
    present = bool(props.get(k))
    print(f"  {k}: present={present}")
    if not present:
        ok = False
sf = props.get("storeFile", "")
exists = bool(sf) and pathlib.Path(sf).is_file()
print(f"  storeFile_exists: {exists}")
if not (ok and exists):
    sys.exit(1)
PY
else
  echo "WARN: local.properties missing"
  ERRORS=$((ERRORS + 1))
fi

if [[ $# -ge 1 ]]; then
  APK="$1"
  echo "=== 5. APK verification: $APK ==="
  APKSIGNER="${ANDROID_HOME:-/opt/android-sdk}/build-tools/37.0.0/apksigner"
  AAPT2="${ANDROID_HOME:-/opt/android-sdk}/build-tools/37.0.0/aapt2"
  if [[ ! -f "$APK" ]]; then
    echo "FAIL: APK not found: $APK"
    ERRORS=$((ERRORS + 1))
  else
    CERT_OUT="$("$APKSIGNER" verify --verbose --print-certs "$APK")"
    echo "$CERT_OUT" | grep -E "Verifies|Verified using v2|certificate DN|certificate SHA-256 digest"
    if echo "$CERT_OUT" | grep -q "$EXPECTED_CERT_SHA256"; then
      echo "OK: matches official rikkaST cert SHA-256"
    else
      echo "FAIL: cert SHA-256 does NOT match official key ($EXPECTED_CERT_SHA256)"
      ERRORS=$((ERRORS + 1))
    fi
    "$AAPT2" dump badging "$APK" | head -n 3
    echo "SHA-256: $(sha256sum "$APK" | awk '{print $1}')"
    stat -c "Bytes: %s  Modified: %y" "$APK"
    python3 - "$APK" "$HEAD_FULL" <<'PY'
import sys, zipfile
apk, head_full = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk) as z:
    bad = z.testzip()
    assert bad is None, f"corrupt zip entry: {bad}"
    if "META-INF/version-control-info.textproto" in z.namelist():
        vci = z.read("META-INF/version-control-info.textproto").decode("utf-8", errors="replace")
        print("VCI:", " ".join(vci.split()))
        if head_full not in vci:
            print(f"WARN: APK VCI does not match HEAD ({head_full})")
print("ZIP_INTEGRITY_OK")
PY
  fi
fi

if [[ "$ERRORS" -gt 0 ]]; then
  echo "PREFLIGHT_FAILED errors=$ERRORS"
  exit 1
fi
echo "PREFLIGHT_OK"
