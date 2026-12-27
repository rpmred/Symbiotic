#!/usr/bin/env python3
"""Turns the output of `am instrument -r` into one line per gate. Exits with 1 if any gate failed."""

import pathlib
import re
import sys

RESULTS = {"0": "passed", "-1": "failed", "-2": "failed", "-3": "blocked", "-4": "blocked"}


def results(text):
    test = None
    for line in text.splitlines():
        if match := re.match(r"INSTRUMENTATION_STATUS: test=(\S+)", line):
            test = match[1]
        elif (match := re.match(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line)) and match[1] != "1" and test:
            yield test, RESULTS.get(match[1], "failed")
            test = None


def main():
    folder = pathlib.Path(sys.argv[1])
    text = (folder / "instrumentation.txt").read_text(errors="replace")
    found = dict(results(text))
    lines = [f"{'gate':<58} result"] + [f"{test:<58} {result}" for test, result in found.items()]
    started = re.findall(r"INSTRUMENTATION_STATUS: test=(\S+)", text)
    crashed = "INSTRUMENTATION_CODE: -1" not in text
    if crashed:
        lines.append(f"The run stopped early, during {started[-1] if started else 'startup'}")
    summary = "\n".join(lines) + "\n"
    (folder / "summary.txt").write_text(summary)
    print(summary)
    sys.exit(1 if crashed or not found or "failed" in found.values() else 0)


if __name__ == "__main__":
    main()
