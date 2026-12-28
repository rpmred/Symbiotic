#!/usr/bin/env python3
"""Turns the output of `am instrument -r` into one line per test. Exits with 1 if anything failed."""

import pathlib
import re
import sys

RESULTS = {"0": "passed", "-1": "failed", "-2": "failed", "-3": "blocked", "-4": "blocked"}

# This suite ends its own process, so a crash is the only good ending.
MUST_CRASH = "killed"


def results(text):
    """Yields each finished test, then the one that was running when the process ended, if any."""
    test = None
    for line in text.splitlines():
        if match := re.match(r"INSTRUMENTATION_STATUS: test=(\S+)", line):
            test = match[1]
        elif (match := re.match(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line)) and match[1] != "1" and test:
            yield test, RESULTS.get(match[1], "failed")
            test = None
    if "INSTRUMENTATION_CODE: -1" not in text:
        yield test or "startup", "crashed"


def main():
    folder = pathlib.Path(sys.argv[1])
    lines = []
    ok = True
    for path in sorted(folder.glob("instrumentation-*.txt")):
        suite = path.stem.removeprefix("instrumentation-")
        found = list(results(path.read_text(errors="replace")))
        if suite == MUST_CRASH:
            found = [(test, "passed" if result == "crashed" and test != "startup" else "failed") for test, result in found]
        ok = ok and bool(found) and all(result in ("passed", "blocked") for _, result in found)
        lines += [f"{suite:<10} {test:<64} {result}" for test, result in found or [("nothing ran", "failed")]]
    summary = "\n".join(lines) + "\n"
    (folder / "summary.txt").write_text(summary)
    print(summary)
    sys.exit(0 if ok and lines else 1)


if __name__ == "__main__":
    main()
