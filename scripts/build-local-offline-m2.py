#!/usr/bin/env python3
"""
Flatten Gradle's modules-2 cache into a standard Maven2 directory layout so
builds can run with `--offline` and ZERO third-party Maven mirrors.

Usage:
    python3 scripts/build-local-offline-m2.py [OUT_DIR]
Default OUT_DIR: /var/tmp/local-m2

Then build with:
    ./gradlew :app:testDebugUnitTest \
      --init-script scripts/offline-build.init.gradle \
      -PlocalM2Dir=/var/tmp/local-m2 \
      --offline --no-daemon
"""
import json
import pathlib
import shutil
import sys


def main() -> int:
    src_root = pathlib.Path.home() / ".gradle/caches/modules-2/files-2.1"
    if not src_root.is_dir():
        print(f"ERROR: Gradle cache not found at {src_root}", file=sys.stderr)
        return 1

    dst_root = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "/var/tmp/local-m2").resolve()
    if dst_root.exists():
        shutil.rmtree(dst_root)
    dst_root.mkdir(parents=True, exist_ok=True)

    linked = 0
    conflicts = 0
    for group_dir in src_root.iterdir():
        if not group_dir.is_dir():
            continue
        group_path = pathlib.Path(*group_dir.name.split("."))
        for art_dir in group_dir.iterdir():
            if not art_dir.is_dir():
                continue
            for ver_dir in art_dir.iterdir():
                if not ver_dir.is_dir():
                    continue
                target_dir = dst_root / group_path / art_dir.name / ver_dir.name
                target_dir.mkdir(parents=True, exist_ok=True)
                for hash_dir in ver_dir.iterdir():
                    if not hash_dir.is_dir():
                        continue
                    for f in hash_dir.iterdir():
                        if not f.is_file():
                            continue
                        dst = target_dir / f.name
                        if dst.exists() or dst.is_symlink():
                            conflicts += 1
                            continue
                        dst.symlink_to(f)
                        linked += 1

    # Add aliases for Gradle Module Metadata (.module) entries whose `url`
    # differs from the cached `name` (e.g. KMP Android AARs and Guava relative ../ URLs).
    aliases = 0
    for mod_file in dst_root.rglob("*.module"):
        try:
            data = json.loads(mod_file.read_text(encoding="utf-8"))
        except Exception:
            continue
        d = mod_file.parent
        for variant in data.get("variants", []):
            for f in variant.get("files", []):
                name = f.get("name")
                url = f.get("url")
                if not name or not url or name == url:
                    continue
                src = d / name
                dst = (d / url).resolve()
                if not str(dst).startswith(str(dst_root) + "/"):
                    continue
                if src.exists() and not dst.exists():
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.symlink_to(src.resolve())
                    aliases += 1

    print(f"LOCAL_M2_READY dir={dst_root} symlinks={linked} module_aliases={aliases} conflicts={conflicts}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
