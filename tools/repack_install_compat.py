#!/usr/bin/env python3
"""Normalize compact LSPatch ZIPs using apksigner, preserving the host certificate.

This does not claim to reproduce every OEM installer. It removes overlapping ZIP
entry ranges and adds v1/v2/v3 signatures while checking every application payload.
Passwords are read by apksigner from a caller-selected environment variable.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile


SIGNATURE = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC))$", re.I)
BENIGN_V1_META_WARNING = re.compile(r"^WARNING: META-INF/[^\r\n]+ not protected by signature\.")
ORIGIN = "assets/lspatch/origin.apk"


def unexpected_apksigner_warnings(text: str) -> list[str]:
    return [line.strip() for line in text.splitlines()
            if "WARNING" in line and not BENIGN_V1_META_WARNING.match(line.strip())]


def run(command: list[str | Path]) -> str:
    result = subprocess.run(list(map(str, command)), capture_output=True, text=True, encoding="utf-8", errors="replace")
    if result.returncode:
        # Do not echo command arguments or arbitrary tool diagnostics that might
        # contain local signing details. The caller may inspect tools locally.
        raise ValueError(f"{Path(str(command[0])).name} failed (exit {result.returncode})")
    return (result.stdout or "") + (result.stderr or "")


def resolve_zipalign(apksigner: Path, explicit: Path | None = None) -> Path:
    if explicit is not None:
        return explicit.resolve(strict=True)
    exe = "zipalign.exe" if os.name == "nt" else "zipalign"
    candidate = apksigner.resolve().parent.parent / exe
    if not candidate.is_file():
        raise ValueError(f"zipalign not found near {apksigner}")
    return candidate


def certificates(text: str) -> list[str]:
    return sorted(re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})", text))


def digest(stream, length: int | None = None) -> str:
    result = hashlib.sha256()
    while length is None or length:
        data = stream.read(1 << 20 if length is None else min(length, 1 << 20))
        if not data:
            if length: raise ValueError("truncated entry")
            break
        result.update(data)
        if length is not None: length -= len(data)
    return result.hexdigest()


def offset(path: Path, entry: zipfile.ZipInfo) -> int:
    with path.open("rb") as stream:
        stream.seek(entry.header_offset)
        header = stream.read(30)
    if len(header) != 30 or header[:4] != b"PK\x03\x04": raise ValueError("invalid local ZIP header")
    name, extra = struct.unpack_from("<HH", header, 26)
    return entry.header_offset + 30 + name + extra


def payloads(path: Path, *, standard: bool) -> dict[str, str]:
    result = {}
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)): raise ValueError("duplicate ZIP names")
        if standard:
            bad = archive.testzip()
            if bad: raise ValueError(f"ZIP CRC failed: {bad}")
            intervals = sorted((offset(path, entry), offset(path, entry) + entry.compress_size)
                               for entry in archive.infolist() if entry.compress_size)
            if any(right > next_left for (_, right), (next_left, _) in zip(intervals, intervals[1:])):
                raise ValueError("overlapping ZIP payloads remain")
        for entry in archive.infolist():
            # The old Google Play source stamp is signer metadata, not app data.
            # apksigner removes it when the APK is signed by the LSPatch signer.
            if entry.is_dir() or SIGNATURE.fullmatch(entry.filename) or entry.filename == "stamp-cert-sha256": continue
            if entry.filename == "resources.arsc" and (entry.compress_type != zipfile.ZIP_STORED or offset(path, entry) % 4):
                raise ValueError("resources.arsc must be uncompressed and 4-byte aligned")
            if entry.filename == ORIGIN and not standard:
                if entry.compress_type != zipfile.ZIP_STORED: raise ValueError("unexpected compressed original")
                with path.open("rb") as stream:
                    stream.seek(offset(path, entry)); result[entry.filename] = digest(stream, entry.file_size)
            else:
                with archive.open(entry) as stream: result[entry.filename] = digest(stream)
    return result


def align_descriptor_flags(source: Path, destination: Path) -> int:
    """Repair LSPatch CD bit 3 to match copied local headers; never alter payloads.

    Some Baidu native libraries retain data descriptors in the original local ZIP
    headers while LSPatch clears that bit in the rebuilt central directory.
    apksigner rejects this mismatch before it can normalize the compact archive.
    The caller verifies the signed input first and compares every payload afterward.
    """
    repairs = []
    with zipfile.ZipFile(source) as archive, source.open("rb") as stream:
        cursor = archive.start_dir
        for entry in archive.infolist():
            stream.seek(cursor)
            central = stream.read(46)
            if len(central) != 46 or central[:4] != b"PK\x01\x02":
                raise ValueError("invalid central ZIP header")
            flags = struct.unpack_from("<H", central, 8)[0]
            name, extra, comment = struct.unpack_from("<HHH", central, 28)
            stream.seek(entry.header_offset)
            local = stream.read(30)
            if len(local) != 30 or local[:4] != b"PK\x03\x04":
                raise ValueError("invalid local ZIP header")
            local_flags = struct.unpack_from("<H", local, 6)[0]
            if (flags ^ local_flags) & 8:
                repairs.append((cursor + 8, (flags & ~8) | (local_flags & 8)))
            cursor += 46 + name + extra + comment
    if repairs:
        if destination.exists() or source.resolve() == destination.resolve():
            raise ValueError("descriptor repair output must be new and distinct")
        shutil.copyfile(source, destination)
        with destination.open("r+b") as stream:
            for at, flags in repairs:
                stream.seek(at)
                stream.write(struct.pack("<H", flags))
    return len(repairs)


def repack(source: Path, destination: Path, *, java: Path, apksigner: Path, keystore: Path,
           password_env: str = "NAVKIT_HOST_KS_PASS", zipalign: Path | None = None) -> dict:
    source, destination = source.resolve(), destination.resolve()
    if source == destination or destination.exists(): raise ValueError("output must be a new path distinct from input")
    if not os.environ.get(password_env): raise ValueError(f"missing signing password environment variable: {password_env}")
    zipalign_bin = resolve_zipalign(apksigner, zipalign)
    base = [java, "-jar", apksigner]
    before_certs = certificates(run(base + ["verify", "--print-certs", source]))
    if not before_certs: raise ValueError("input has no verified signer")
    before = payloads(source, standard=False)
    if ORIGIN not in before: raise ValueError("expected an integrated LSPatch base APK")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="nk-compat-") as tmp:
        tmp_dir = Path(tmp)
        normalized = tmp_dir / "normalized.apk"
        aligned = tmp_dir / "aligned.apk"
        output = tmp_dir / "compatible.apk"
        prepared = tmp_dir / "descriptor-aligned.apk"
        descriptor_repairs = align_descriptor_flags(source, prepared)
        sign_flags = ["--ks", keystore, "--ks-pass", f"env:{password_env}", "--key-pass", f"env:{password_env}",
                      "--min-sdk-version", "21",
                      "--alignment-preserved", "--lib-page-alignment", "16384",
                      "--v1-signing-enabled", "true", "--v2-signing-enabled", "true",
                      "--v3-signing-enabled", "true", "--v4-signing-enabled", "false"]
        run(base + ["sign", *sign_flags, "--out", normalized, prepared if descriptor_repairs else source])
        prepared.unlink(missing_ok=True)
        run([zipalign_bin, "-P", "16", "-f", "4", normalized, aligned])
        normalized.unlink(missing_ok=True)
        run([zipalign_bin, "-c", "-P", "16", "4", aligned])
        run([zipalign_bin, "-c", "4", aligned])
        run(base + ["sign", *sign_flags, "--out", output, aligned])
        aligned.unlink(missing_ok=True)
        verbose_text = run(base + ["verify", "--verbose", "--min-sdk-version", "21", "--print-certs", output])
        unexpected = unexpected_apksigner_warnings(verbose_text)
        if unexpected:
            raise ValueError(f"ZIP header warnings remain after compatibility normalization: {unexpected[:3]}")
        after_certs = certificates(verbose_text)
        if after_certs != before_certs: raise ValueError("signing certificate changed; refusing incompatible update")
        align_text = run([zipalign_bin, "-c", "-P", "16", "4", output]) + run([zipalign_bin, "-c", "4", output])
        if "WARNING" in align_text:
            raise ValueError("zipalign reported ZIP header mismatch warnings after compatibility normalization")
        after = payloads(output, standard=True)
        if after != before:
            missing = sorted(before.keys() - after.keys())
            added = sorted(after.keys() - before.keys())
            changed = sorted(k for k in before.keys() & after.keys() if before[k] != after[k])
            raise ValueError(f"application payload changed during ZIP normalization: missing={missing}, added={added}, changed={changed}")
        verified = []
        for sdk, scheme in ((23, "v1"), (24, "v2"), (28, "v3"), (35, "v3")):
            text = run(base + ["verify", "--verbose", "--min-sdk-version", str(sdk), "--max-sdk-version", str(sdk), output])
            if not re.search(r"Verified using " + scheme + r" scheme[^\n]*: true", text):
                raise ValueError(f"signature verification failed for {scheme}/API {sdk}")
            verified.append({"sdk": sdk, "scheme": scheme})
        # Exclusive creation prevents accidental overwrite even across concurrent calls.
        with output.open("rb") as src, destination.open("xb") as dst:
            shutil.copyfileobj(src, dst)
    with destination.open("rb") as stream: sha = digest(stream)
    return {"file": destination.name, "size": destination.stat().st_size, "sha256": sha,
            "signerSha256": before_certs, "payloadsPreserved": len(before),
            "standardZip": True, "pageAligned16k": True, "zipWarnings": 0,
            "descriptorFlagsRepaired": descriptor_repairs,
            "signatureChecks": verified, "oemRuntimeTested": False}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--InputApk", type=Path, required=True)
    parser.add_argument("--OutputApk", type=Path, required=True)
    parser.add_argument("--Java", type=Path, required=True)
    parser.add_argument("--ApksignerJar", type=Path, required=True)
    parser.add_argument("--Zipalign", type=Path, default=None)
    parser.add_argument("--Keystore", type=Path, required=True)
    parser.add_argument("--PasswordEnv", default="NAVKIT_HOST_KS_PASS")
    args = parser.parse_args()
    result = repack(args.InputApk, args.OutputApk, java=args.Java, apksigner=args.ApksignerJar,
                    keystore=args.Keystore, password_env=args.PasswordEnv, zipalign=args.Zipalign)
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__": main()
