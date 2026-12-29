# `scripts/` Index

This directory contains active offline quality gates, helper scripts, and historical one-off verification scripts kept for reference.

## Primary Entry Points (Use These)

| Script | Purpose |
| --- | --- |
| `verify-all.sh` | Single offline gate: JS syntax, ESM graph, Room SQLite migrations, 17 live Node parity/regression suites, Playwright offline smoke, and 14-module JVM unit tests (`--quick` skips Gradle, `--jvm` runs Gradle only). |
| `release-preflight.sh` | Read-only pre-release safety check (clean git tree, version code, zero third-party mirrors, keystore presence without printing secrets, optional APK signature/VCI/SHA-256 verification). Does **not** build an APK. |
| `build-local-offline-m2.py` | Flattens `~/.gradle/caches/modules-2/files-2.1` into a standard Maven2 layout (including `.module` aliases) for pure offline, zero-mirror builds. |
| `offline-build.init.gradle` | Gradle init script pointing exclusively at the local Maven2 tree (`-DlocalM2Dir=...` or `/var/tmp/local-m2`) and `mavenLocal()`. |
| `verify-webview-offline.py` | Self-contained Playwright Chromium smoke tests with all external network traffic blocked (`mark.html`, `chat-stream.html`, `panel-lite-bootstrap.js`, `runtime.js` 3 modes + `/api/extensions/discover`, and optional 6-plugin offline load). |
| `esm-graph-validator.mjs` | Validates ES module import graph integrity in `st-runtime`. |
| `verify_room_migration_sqlite.py` | Verifies Room SQLite migrations across `28 -> 29 -> 30 -> 31 -> 32` including interrupted recovery. |

## Active Node Test Suites (Included in `verify-all.sh`)

- `bugfix-5issues-regression.test.mjs`
- `dim1-macro-parity.test.mjs`
- `dim2-regex-parity.test.mjs`
- `dim3-vars-swipe-bookmarks.test.mjs`
- `dim4-worldinfo-compat.test.mjs`
- `dim5-prompt-manager-openai.test.mjs`
- `dim7-plugins-bridge-parity.test.mjs`
- `group-chats-bridge.test.mjs`
- `room-migration-v29-v32.test.mjs`
- `runtime-module-linking.test.mjs`
- `task-dh-webview-iphonie-imggen.test.mjs`
- `task-e-regex-parity.test.mjs`
- `task-tavern-compat.test.mjs`
- `unit4-webview-storage-backup.test.mjs`
- `unit5-st-parity-and-plugins.test.mjs`
- `unit6-panel-lite-quiescent.test.mjs`
- `webview-boot-ccv3-cancel.test.mjs`

## Historical / Superseded Scripts (Not in `verify-all.sh`)

These scripts are **not** run in `verify-all.sh` because they depend on removed `audit/` artifacts or assert superseded file locations/version numbers (kept intact for archaeological reference; note running `st119-contract-and-release-meta.test.mjs` generates an untracked `audit/` directory):

- Require missing `audit/` files: `merge-10-22-0-verification.test.mjs`, `phase5-9-integration.test.mjs`, `st119-contract-and-release-meta.test.mjs`, `workspace-node-isolation.test.mjs`
- Superseded literal source-string / version checks (stale paths after `MessageHtmlBlock.kt` extraction or old `2.5.9`/`241` version expectations): `second-pass-review-regressions.test.mjs`, `st119-migration-and-5plugins.test.mjs`, `task-abc-upgrade-migration-provider.test.mjs`, `task-fg-longfloor-and-cancel.test.mjs`, `upstream-310-fusion.test.mjs`
- Platform-specific / device helpers: `verify-node-runtime-on-device.sh`, `verify-tavern-compat-jvm.ps1`, `perf-benchmark.mjs`
