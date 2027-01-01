#!/usr/bin/env python3
"""Package reviewable project source with an explicit allowlist, excluding device evidence."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import zipfile

from build_nonroot import inspect_elf, sha256
from verify_module import verify_dependency_jars

ROOT = Path(__file__).resolve().parent.parent
ROOT_FILES = {".gitignore", ".gitattributes", "README.md", "LICENSE", "CHANGELOG.md", "BUILD.md"}
APP_FILES = {"app/AndroidManifest.xml", "app/build.ps1"}
SOURCE_TREES = {"app/src", "app/stub-src", "app/res", "app/META-INF", "app/native", "registry-pack",
                "tools/variant-stubs", "tools/module-stubs", "tests/ui"}
PUBLIC_DOCS = {"docs/RELEASE-2.3.3.md", "docs/VALIDATION-2.3.3.md", "docs/kotlin-migration-guide.md",
               "docs/miuix-design-spec.md", "docs/AMAP-1702-ANCHORS.md", "docs/RELEASE-2.3.4.md",
               "docs/VALIDATION-2.3.4.md", "docs/REGRESSION.md", "docs/validation-2.3.4-results.json", "docs/RELEASE-2.3.5.md",
               "docs/VALIDATION-2.3.5.md", "docs/validation-2.3.5-results.json",
               "docs/RELEASE-2.3.6.md", "docs/VALIDATION-2.3.6.md", "docs/validation-2.3.6-results.json",
               "docs/VALIDATION-2.3.6-r3.md", "docs/RELEASE-2.3.6-MODULE.md",
               "docs/VALIDATION-2.4.4.md",
               "docs/images/2.4.4/relay.png", "docs/images/2.4.4/relay.svg",
               "docs/images/2.4.4/panel.png", "docs/images/2.4.4/panel.svg"}
EXCLUDED_PARTS = {".git", ".codex", ".agents", ".aws", "__pycache__", ".idea", ".vscode", "evidence", "shots"}
EXCLUDED_SUFFIXES = {".apk", ".zip", ".keystore", ".jks", ".p12", ".log", ".db", ".sqlite", ".pyc", ".dex", ".o", ".obj"}
NATIVE_ABIS = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}


def source_files(source: Path):
    dependencies = verify_dependency_jars(source)
    jars = {"app/libs/" + item["localJar"] for item in dependencies["artifacts"]}
    libs = jars | {"app/libs/README-aidl.md", "app/libs/dependencies.json", "app/libs/kotlin-stdlib-1.9.23.jar"}
    libs |= {f"app/libs/{abi}/libnavkit_style.so" for abi in NATIVE_ABIS}
    # libnavkit_geom.so is this project's own single-translation-unit build of
    # app/native/amap_buildings.c. Shipping it keeps the package buildable without an NDK;
    # rebuild it with `python app/native/build_buildings.py` after touching the .c.
    libs |= {"app/libs/arm64-v8a/libnavkit_geom.so"}
    for path in sorted(source.rglob("*")):
        if not path.is_file():
            continue
        if not path.resolve().is_relative_to(source):
            raise ValueError("Source contains a file link outside the project")
        relative = path.relative_to(source)
        name = relative.as_posix()
        if any(part in EXCLUDED_PARTS for part in relative.parts) or path.suffix.lower() in EXCLUDED_SUFFIXES:
            continue
        selected = (name in ROOT_FILES or name in APP_FILES or name in libs or name in PUBLIC_DOCS or
                    any(name.startswith(tree + "/") for tree in SOURCE_TREES) or
                    (len(relative.parts) == 2 and relative.parts[0] in {"tests", "tools"}
                     and path.suffix.lower() in {".java", ".cpp", ".h", ".py", ".ps1", ".md", ".json", ".cjs"}))
        if not selected:
            continue
        # Native dependencies are restricted to this project's single own library.
        if path.suffix.lower() == ".so":
            if name not in libs:
                raise ValueError("Unexpected native library in source package")
            # inspect_elf enforces the Xposed Modern-Native-Hook contract (exported
            # native_init). libnavkit_style.so is the only library that contract
            # applies to; libnavkit_geom.so is a plain JNI library loaded by the
            # module's own System.loadLibrary call and has no native_init export.
            if name.endswith("/libnavkit_style.so"):
                inspect_elf(path.read_bytes())
        # Reject accidental GitHub credentials without echoing their contents.
        if path.suffix.lower() in {".md", ".kt", ".java", ".py", ".ps1", ".sh", ".json", ".properties", ".txt", ".cpp", ".h", ".c", ".xml", ".prop", ".cjs"}:
            if re.search(rb"\b(?:github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9]{20,})", path.read_bytes()):
                raise ValueError(f"Credential-shaped content detected in {name}; not packaged")
        yield path, name


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--SourceDirectory", type=Path, default=ROOT)
    parser.add_argument("--OutputZip", type=Path, required=True)
    parser.add_argument("--DryRun", action="store_true")
    args = parser.parse_args()
    source = args.SourceDirectory.resolve(strict=True)
    files = list(source_files(source))
    names = {name for _, name in files}
    required = {"app/AndroidManifest.xml", "app/build.ps1", "app/native/style_proto.h", "app/native/label_assets.cpp",
                "app/native/native_hook_dispatch.h", "app/native/baidu_file_assets.h",
                "app/native/build.py", "app/META-INF/xposed/java_init.list", "app/META-INF/xposed/native_init.list",
                "app/libs/api-102.0.0.jar", "app/libs/service-classes.jar", "app/libs/interface-102.0.0.jar",
                "app/libs/kotlin-stdlib-1.9.23.jar", "tools/variant-stubs/org/navkit/core/BaiduPanel.java",
                "app/native/vendor/zstd/LICENSE", "app/native/vendor/zstd/COPYING",
                "tools/build_payload.py", "docs/VALIDATION-2.4.4.md",
                "docs/images/2.4.4/relay.png", "docs/images/2.4.4/panel.png"}
    required |= {f"app/libs/{abi}/libnavkit_style.so" for abi in NATIVE_ABIS}
    if not required.issubset(names):
        raise ValueError(f"Required source/dependency files missing: {sorted(required - names)}")
    manifest = {"sourceFiles": len(files), "files": [{"path": name, "sha256": sha256(path)} for path, name in files],
                "excludes": "Device evidence, original map APKs, build outputs, signing keys, VCS metadata and credentials"}
    if args.DryRun:
        print(json.dumps({"sourceFiles": len(files), "sourceBytes": sum(p.stat().st_size for p, _ in files),
                          "paths": [name for _, name in files], "archiveCreated": False}, ensure_ascii=False, indent=2))
        return
    target = args.OutputZip.resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_suffix(target.suffix + ".partial")
    try:
        with zipfile.ZipFile(temporary, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
            for path, name in files:
                archive.write(path, "Mapadkiller-source/" + name)
            archive.writestr("SOURCE_MANIFEST.json", json.dumps(manifest, ensure_ascii=False, indent=2) + "\n")
        with zipfile.ZipFile(temporary) as archive:
            failed = archive.testzip()
            if failed is not None:
                raise ValueError(f"ZIP integrity failed: {failed}")
            for record in manifest["files"]:
                data = archive.read("Mapadkiller-source/" + record["path"])
                if hashlib.sha256(data).hexdigest() != record["sha256"]:
                    raise ValueError(f"Source content changed while packaging: {record['path']}")
        temporary.replace(target)
    finally:
        temporary.unlink(missing_ok=True)
    print(json.dumps({"zip": target.name, "sha256": sha256(target), "sourceFiles": len(files),
                      "bytes": target.stat().st_size}, ensure_ascii=False))


if __name__ == "__main__":
    main()
