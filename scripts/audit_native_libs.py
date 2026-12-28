#!/usr/bin/env python3
"""Fails if native libraries in an APK can collide when they load into one process.

Android resolves libraries by SONAME, once per process. Two engines that ship the same SONAME, or
export the same symbols, end up sharing one copy without any warning.
"""

import argparse
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import tempfile
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
PAGE_SIZE = 16384

# Provided by Android. Anything else that a library needs must be in the APK.
SYSTEM = {
    "libEGL.so", "libGLESv2.so", "libGLESv3.so", "libOpenSLES.so", "libaaudio.so", "libandroid.so", "libc.so",
    "libcamera2ndk.so", "libdl.so", "libjnigraphics.so", "liblog.so", "libm.so", "libmediandk.so",
    "libnativewindow.so", "libneuralnetworks.so", "libsync.so", "libvulkan.so", "libz.so",
}

# Our own library must stand alone, because another engine ships its own copy of the same code.
SELF_CONTAINED = {"libsymbiotic_llama.so"}


def readelf(*args):
    return subprocess.run(["readelf", "-W", *args], check=True, capture_output=True, text=True).stdout


def inspect(path):
    dynamic = readelf("-d", path)
    segments = readelf("-l", path)
    symbols = readelf("--dyn-syms", path)
    exported = [
        fields[7].split("@")[0]
        for fields in (line.split() for line in symbols.splitlines())
        if len(fields) >= 8 and fields[4] in ("GLOBAL", "WEAK") and fields[6] != "UND" and fields[6] != "Ndx"
    ]
    soname = re.search(r"\(SONAME\).*\[(.+)]", dynamic)
    return {
        "soname": soname.group(1) if soname else None,
        "needed": re.findall(r"\(NEEDED\).*\[(.+)]", dynamic),
        "exports": exported,
        "alignment": min((int(line.split()[-1], 16) for line in segments.splitlines() if line.strip().startswith("LOAD")), default=0),
    }


def audit_abi(abi, libraries):
    problems = []
    by_soname = {}
    for name, info in libraries.items():
        by_soname.setdefault(info["soname"] or name, []).append(name)
        for needed in info["needed"]:
            if needed not in SYSTEM and needed not in libraries:
                problems.append(f"{abi}/{name} needs {needed}, which is not in the APK")
        if abi in ("arm64-v8a", "x86_64") and info["alignment"] < PAGE_SIZE:
            problems.append(f"{abi}/{name} is aligned to {info['alignment']} bytes and cannot load on 16 KB page devices")
        if name in SELF_CONTAINED:
            extra = [n for n in info["needed"] if n not in SYSTEM]
            leaked = [s for s in info["exports"] if s != "JNI_OnLoad" and not s.startswith("Java_ai_symbiotic_")]
            if extra:
                problems.append(f"{abi}/{name} must be self-contained but needs {', '.join(extra)}")
            if leaked:
                problems.append(f"{abi}/{name} exports {len(leaked)} internal symbols, such as {leaked[0]}")
    for soname, names in by_soname.items():
        if len(names) > 1:
            problems.append(f"{abi}: {' and '.join(sorted(names))} share the SONAME {soname}")
    return problems


def forbidden_packaging():
    """pickFirst makes the build pass by dropping one of two conflicting libraries."""
    for script in ROOT.rglob("*.gradle.kts"):
        if "build" in script.relative_to(ROOT).parts[:-1]:
            continue
        for number, line in enumerate(script.read_text().splitlines(), 1):
            if "pickFirst" in line and not line.strip().startswith("//"):
                yield f"{script.relative_to(ROOT)}:{number} uses pickFirst, which hides native conflicts"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=pathlib.Path)
    parser.add_argument("--report", type=pathlib.Path, help="write the library list as JSON")
    args = parser.parse_args()

    problems = list(forbidden_packaging())
    report = {}
    with zipfile.ZipFile(args.apk) as apk, tempfile.TemporaryDirectory() as scratch:
        for entry in sorted(apk.namelist()):
            match = re.fullmatch(r"lib/([^/]+)/([^/]+\.so)", entry)
            if not match:
                continue
            abi, name = match.groups()
            data = apk.read(entry)
            copy = pathlib.Path(scratch, "library.so")
            copy.write_bytes(data)
            report.setdefault(abi, {})[name] = {**inspect(copy), "sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data)}
    for abi, libraries in report.items():
        problems += audit_abi(abi, libraries)
    if not report:
        problems.append("The APK contains no native libraries")

    for abi, libraries in report.items():
        for info in libraries.values():
            info["exports"] = len(info["exports"])
    if args.report:
        apk_digest = hashlib.sha256(args.apk.read_bytes()).hexdigest()
        args.report.write_text(json.dumps({"apkSha256": apk_digest, "libraries": report}, indent=2) + "\n")
    for abi, libraries in report.items():
        for name, info in libraries.items():
            print(f"{abi:12} {name:34} {info['bytes'] >> 10:7} KB  {', '.join(info['needed'])}")
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
