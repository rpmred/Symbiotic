import array
import hashlib
import tempfile
import unittest
import wave
from pathlib import Path

from verify_mesh import MAC, PHONE, grade_clip, placement, recovery, verify


class MeshGradingTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name)
        self.wav = self.directory / "garden.wav"
        self.clip = {"script": "The garden is open today.", "transcript": "The garden is open today.",
                     "passed": True, "quality": {"wordErrorRate": 0, "rms": 0.1}}
        self.audio(2000)
        for op, location in [("text.generate/1", MAC), ("speech.synthesize/1", PHONE), ("speech.transcribe/1", PHONE)]:
            self.clip[op] = dict(location=location, backend="test", model="test", actualMs=900, queueMs=100)

    def audio(self, amplitude):
        with wave.open(str(self.wav), "wb") as stream:
            stream.setparams((1, 2, 16000, 0, "NONE", "NONE"))
            stream.writeframes(array.array("h", [amplitude, -amplitude] * 8000).tobytes())

        self.clip["wavSha256"] = hashlib.sha256(self.wav.read_bytes()).hexdigest()

    def test_substituted_wav_rejected(self):
        self.wav.write_bytes(self.wav.read_bytes() + b"changed")
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            self.grade()

    def grade(self):
        return grade_clip(self.wav, "garden", self.clip, 3000)

    def test_receipt_time_includes_queue(self):
        self.assertEqual(self.grade()["elapsedMs"], 3000)
        self.clip["speech.synthesize/1"]["queueMs"] += 1
        with self.assertRaisesRegex(ValueError, "exceeds"):
            self.grade()

    def test_silence_and_clipping_fail_despite_claimed_pass(self):
        for value in (0, 32767):
            self.audio(value)
            with self.assertRaisesRegex(ValueError, "quiet or clipped"):
                self.grade()

    def test_agreement_alone_does_not_establish_correctness(self):
        for text in ("The garden is not open today.", "The garden is closed today."):
            self.clip.update(script=text, transcript=text)
            with self.assertRaises(ValueError):
                self.grade()

    def test_incorrect_transcript_rejected_even_with_required_words(self):
        self.clip["transcript"] = "Some garden somewhere else open today"
        with self.assertRaisesRegex(ValueError, "word error"):
            self.grade()

    def test_single_commit_required(self):
        history = [dict(jobId="x", state="FAILED", detail="PEER_DISCONNECTED"), dict(jobId="x", state="COMPLETED")]
        data = dict(attempt=2, jobId="x", location=MAC, peerId="m", history=history)
        self.assertEqual(recovery(data)["completions"], 1)
        history.append(history[-1])
        with self.assertRaisesRegex(ValueError, "exactly once"):
            recovery(data)

    def test_slow_or_pinned_selection_fails(self):
        estimates = {"litert-lm": 10, "llama.cpp": 8, "paired-mac": 3}
        data = dict(estimatedMs=estimates, fastestColdLocalMs=8, deadlineBudgetMs=6, deadlineMs=106,
                    gpuFailure="unsupported", trials=[dict(pluginId=p, jobId=f"{p}-{n}") for p in estimates for n in range(3)],
                    automaticLocal=dict(location=PHONE, pluginId="llama.cpp", actualBackend="CPU",
                                        placementReason="lowest expected time"),
                    automaticMac=dict(location=MAC, peerId="m", placementReason="deadline",
                                      completedAtMs=105, queueWaitMs=1, totalMs=4))
        self.assertEqual(placement(data, "m")["remoteMs"], 5)
        data["automaticMac"]["completedAtMs"] = 107
        with self.assertRaisesRegex(ValueError, "deadline"):
            placement(data, "m")
        data["automaticLocal"]["placementReason"] = "pinned by the caller"
        with self.assertRaisesRegex(ValueError, "local choice"):
            placement(data, "m")

    def test_partial_run_and_stale_reports_fail(self):
        (self.directory / "device.txt").write_text("emulator\nfingerprint\n1\n")
        (self.directory / "lifecycle.json").write_text('{"run": "other"}')
        report = verify(self.directory, 30000)
        self.assertTrue(report["emulator"])
        self.assertTrue(all(not gate["passed"] for gate in report["gates"].values()))
        self.assertIn("stale lifecycle report", report["gates"]["P0"]["errors"])
