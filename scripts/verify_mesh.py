"""Regrade a paired Mac run from instrumentation logs, receipts, transcripts and raw PCM."""
import argparse
import array
import hashlib
import json
import math
import re
import sys
import wave
from pathlib import Path

PHONE, MAC = "ON_DEVICE", "PAIRED_MAC"
FACTS = {"garden": "open today", "museum": "closed tomorrow",
         "train": "arrives early", "ferry": "leaves tonight"}
STEPS = {
    "P0": ["installVerifySwitchUnload", "gate4b_cancelStopsTheEngineAndTheNextJobRuns",
           "gate4c_aDeadWorkerDoesNotTakeTheApplicationDown", "gate4d_aMissingPinnedModelFailsVisibly",
           "gate6d_lowMemoryUnloadsIdleModels"],
    "P1": ["pairAndGenerate", "losePeerDuringGeneration", "unavailableMacFailsWithoutLocalFallback",
           "recoverInterruptedJobOnce"],
    "P2": ["automaticPlacement"],
    "P3": ["reconnectAndCheckAnnouncements"],
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def tokens(text):
    return re.findall("[a-z]+", text.lower())


def word_error(reference, heard):
    row = list(range(len(heard) + 1))
    for i, word in enumerate(reference, 1):
        next_row = [i]
        for j, other in enumerate(heard, 1):
            next_row.append(min(row[j] + 1, next_row[-1] + 1, row[j-1] + (word != other)))
        row = next_row
    return row[-1] / len(reference)


def grade_clip(path, name, data, budget):
    require(hashlib.sha256(path.read_bytes()).hexdigest() == data["wavSha256"], "audio digest mismatch")
    reference, heard = tokens(data["script"]), tokens(data["transcript"])
    for words in (reference, heard):
        phrase = FACTS[name]
        require(name in words and f" {phrase} " in " " + " ".join(words) + " ", "missing announcement facts")
        conflicts = {"no", "not", "never", "isn", "won", "doesn", "cancelled", "late"}
        conflicts.update(set(tokens(" ".join(FACTS.values()))) - set(tokens(phrase)))
        require(not conflicts.intersection(words), "negated or conflicting announcement")
    wer = word_error(reference, heard)
    require(wer <= 0.25, f"word error rate {wer:.2f}")
    with wave.open(str(path), "rb") as wav:
        require(wav.getnchannels() == 1 and wav.getsampwidth() == 2, "expected mono PCM16")
        frames = wav.getnframes()
        duration = frames / wav.getframerate()
        require(1 <= duration <= 12, f"duration {duration}s")
        pcm = wav.readframes(frames)
        require(len(pcm) == frames * 2, "truncated audio")
    samples = array.array("h", pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    rms = math.sqrt(sum(x * x for x in samples) / frames) / 32768
    clipping = sum(abs(x) >= 32767 for x in samples) / frames
    require(rms >= 0.005 and clipping < 0.001, "quiet or clipped audio")
    elapsed = 0
    for op, location in [("text.generate/1", MAC), ("speech.synthesize/1", PHONE), ("speech.transcribe/1", PHONE)]:
        row = data[op]
        require(row["location"] == location and row["backend"] and row["model"], f"wrong provider for {op}")
        require(row["actualMs"] > 0 and row["queueMs"] >= 0, "invalid timing")
        elapsed += row["actualMs"] + row["queueMs"]
    require(elapsed <= budget, f"{elapsed} ms exceeds {budget} ms")
    return dict(wordError=wer, rms=round(rms, 5), clipped=clipping, durationSec=round(duration, 3),
                elapsedMs=elapsed, pcmSha256=hashlib.sha256(pcm).hexdigest())


def lifecycle(data):
    jobs = data["jobs"]
    require(len(jobs) == 3 and data["residentAfter"] == 0, "incomplete lifecycle")
    require(jobs[0]["bundleDigest"] == jobs[2]["bundleDigest"] != jobs[1]["bundleDigest"], "no A-B-A switch")
    for job, answer, runtime in zip(jobs, ("paris", "tokyo", "rome|roma"), ("litert-lm", "llama.cpp", "litert-lm")):
        require(job["location"] == PHONE and job["pluginId"] in (runtime, runtime + ".gpu"), "wrong engine")
        require(set(tokens(job["answer"])).intersection(answer.split("|")), "wrong capital")
    return dict(engines=[j["actualBackend"] for j in jobs], residentAfter=0)


def recovery(data):
    history = data["history"]
    states = [event["state"] for event in history]
    require(all(event["jobId"] == data["jobId"] for event in history), "job identity changed")
    require(any(e["state"] == "FAILED" and "PEER_DISCONNECTED" in e["detail"] for e in history),
            "no recorded peer loss")
    require(data["attempt"] >= 2 and states[-1] == "COMPLETED" and states.count("COMPLETED") == 1,
            "recovery must finish exactly once")
    require(data["location"] == MAC and data["peerId"], "missing Mac identity")
    return dict(job=data["jobId"], attempt=data["attempt"], completions=1)


def placement(data, peer):
    estimates = dict(data["estimatedMs"])
    remote_ms = estimates.pop("paired-mac")
    require({"litert-lm", "llama.cpp"} <= estimates.keys(), "missing CPU comparison")
    for plugin in [*estimates, "paired-mac"]:
        trials = [t for t in data["trials"] if t["pluginId"] == plugin]
        require(len({t["jobId"] for t in trials}) >= 3, f"insufficient trials for {plugin}")
        if plugin == "litert-lm.gpu":
            require(all(t["actualBackend"] == "LiteRT GPU" for t in trials), "GPU backend mismatch")
    require("automaticMac" in data, f"no automatic offload receipt (local {data.get('fastestColdLocalMs')} ms, Mac {remote_ms} ms)")
    local, remote = data["automaticLocal"], data["automaticMac"]
    require(local["location"] == PHONE and estimates[local["pluginId"]] == min(estimates.values())
            and "lowest expected" in local["placementReason"], "unexpected local choice")
    require(remote_ms < data["deadlineBudgetMs"] < data["fastestColdLocalMs"], "invalid offload window")
    require(remote["location"] == MAC and remote["peerId"] == peer and "deadline" in remote["placementReason"]
            and remote["completedAtMs"] <= data["deadlineMs"], "deadline or peer mismatch")
    require("litert-lm.gpu" in estimates or data.get("gpuFailure"), "missing GPU result")
    return dict(backend=local["actualBackend"], estimatedMs=data["estimatedMs"],
                budgetMs=data["deadlineBudgetMs"], remoteMs=remote["totalMs"] + remote["queueWaitMs"])


def verify(directory, budget):
    def read(name):
        data = json.loads((directory / (name + ".json")).read_text())
        require(data["run"] == directory.name, f"stale {name} report")
        return data

    def speech():
        clips, jobs, hashes = {}, set(), set()
        for name in FACTS:
            data = read(name)
            try:
                clip = grade_clip(directory / (name + ".wav"), name, data, budget)
            except ValueError as error:
                raise ValueError(f"{name} {error}") from error
            require(clip["pcmSha256"] not in hashes, "repeated audio")
            hashes.add(clip["pcmSha256"])
            for op in ("text.generate/1", "speech.synthesize/1", "speech.transcribe/1"):
                job = data[op]["job"]
                require(job and job not in jobs, "reused speech workflow job")
                jobs.add(job)
            clips[name] = clip
        return dict(clips=clips, budgetMs=budget)

    device = (directory / "device.txt").read_text().splitlines()
    report = dict(run=directory.name, device=device[0], emulator=device[-1:] == ["1"], gates={})
    resumes = directory / "foreground-resumes.txt"
    report["foregroundAssisted"] = resumes.exists()
    checks = {"P0": lambda: lifecycle(read("lifecycle")), "P1": lambda: recovery(read("recovery")),
              "P2": lambda: placement(read("placement"), read("recovery")["peerId"]), "P3": speech}
    for gate, methods in STEPS.items():
        errors = []
        row = report["gates"][gate] = {"errors": errors}
        for method in methods:
            path = directory / (method + ".txt")
            log = path.read_text() if path.exists() else ""
            marker = "MESH_FIRST_TOKEN" if method == "losePeerDuringGeneration" else ""
            if "OK (1 test)" not in log.splitlines() or f"Test:{marker}.\n" not in log:
                errors.append(f"{method} failed, skipped or missing")
        try:
            if gate == "P2":
                row["gpuFailure"] = read("placement").get("gpuFailure")
            row.update(checks[gate]())
        except (OSError, EOFError, wave.Error, KeyError, TypeError, IndexError, ValueError, ZeroDivisionError) as error:
            errors.append(str(error))
        row["passed"] = not errors
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    parser.add_argument("--budget-ms", type=int, default=30_000)
    args = parser.parse_args()
    result = verify(args.directory, args.budget_ms)
    (args.directory / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
    for gate, row in result["gates"].items():
        print(gate, "PASS" if row["passed"] else "FAIL", *row["errors"])
        if row.get("gpuFailure"):
            print("  GPU unavailable", row["gpuFailure"])
    sys.exit(0 if all(row["passed"] for row in result["gates"].values()) else 1)
