import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch
import wave

import numpy as np

from local import fish_s1
from local.launcher import LocalVoiceCatalog
from local.library import LocalLibrary
from local.local_synthesis import FISH_S1_ENGINE, LocalSynthesisEngine, LocalSynthesisUnavailable


class FishS1PaceTests(unittest.TestCase):
    def test_reference_ignores_recording_padding_but_keeps_internal_pauses(self):
        rate = 16000
        speech = np.ones(rate, dtype=np.float32) * 0.1
        pause = np.zeros(rate // 2, dtype=np.float32)
        reference = np.concatenate([pause, speech, pause, speech, pause])
        pace = fish_s1.reference_pace(reference, rate, "雨停了，天晴了。")
        self.assertAlmostEqual(2.5 / 6, pace / rate)
        with self.assertRaisesRegex(ValueError, "逐字稿"):
            fish_s1.reference_pace(reference, rate, "……")

    @unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg required for tempo processing")
    def test_each_clip_tracks_reference_and_speed_without_changing_pitch(self):
        rate = 16000
        text = "雨后的清晨，街道上很安静。"
        tone = (0.2 * np.sin(2 * np.pi * 220 * np.arange(rate * 4) / rate)).astype(np.float32)
        pace = fish_s1.reference_pace(tone[:rate * 3], rate, text)
        for seconds in (2.4, 3.6):
            for speed in (0.75, 1.0, 1.25):
                with self.subTest(seconds=seconds, speed=speed):
                    clip = tone[:round(rate * seconds)]
                    result = fish_s1.match_pace([text], [clip], rate, pace, speed)
                    self.assertAlmostEqual(3 / speed, len(result) / rate, delta=0.05)
                    peak = np.argmax(np.abs(np.fft.rfft(result))) * rate / len(result)
                    self.assertAlmostEqual(220, peak, delta=1)
        # Two clips can average the right pace while one rushes and the other drags.
        clips = [tone[:round(rate * 2.4)], 0.25 * tone[:round(rate * 3.6)]]
        result = fish_s1.match_pace([text, text], clips, rate, pace, 1.0)
        boundary = np.flatnonzero(np.abs(result) > 0.1)[-1] / rate
        self.assertAlmostEqual(3.0, boundary, delta=0.05)
        self.assertAlmostEqual(6.0, len(result) / rate, delta=0.08)


class FishS1Tests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.model = self.root / "s1-mini"
        self.model.mkdir()
        for name in fish_s1.MODEL_FILES:
            (self.model / name).write_bytes(bytes(2048))
        self.enterContext(patch.dict(os.environ, SHANYE_FISH_S1_MODEL_DIR=str(self.model),
                                     SHANYE_LOCAL_TTS_ENGINE=FISH_S1_ENGINE, SHANYE_FISH_S1_DEVICE="cpu"))
        self.enterContext(patch("local.local_synthesis.shutil.which", return_value="ffmpeg"))
        with patch.object(LocalSynthesisEngine, "_python_has_packages", return_value=True):
            self.engine = LocalSynthesisEngine(output=self.root / "audio")
        self.audio = self.root / "青年说书人.wav"
        with wave.open(str(self.audio), "wb") as audio:
            audio.setparams((1, 2, 16000, 0, "NONE", ""))
            audio.writeframes(b"\x00\x10" * 48000)
        self.transcript = self.audio.with_suffix(".txt")
        self.transcript.write_text("雨后的清晨。", encoding="utf-8-sig")
        self.catalog = LocalVoiceCatalog(Mock(), root=self.root, custom_root=self.root / "custom")
        self.offline = Mock()
        self.offline.transport.online = False
        self.voice_id = next(iter(self.catalog.entries))
        self.payload = dict(book_id="studio-demo", chapter_ids=["rain-1"], local_engine=FISH_S1_ENGINE,
                            voice_preset_version_id=self.voice_id, export={"speed": 1.2})

    def test_model_and_runtime_are_required_without_fallback_or_download(self):
        self.assertEqual(FISH_S1_ENGINE, self.engine.default_engine)
        self.assertTrue(self.engine.status["engines"][FISH_S1_ENGINE]["available"])
        self.engine.fish_runtime_ready = False
        self.assertFalse(self.engine.fish_ready)
        self.engine.fish_runtime_ready = True
        (self.model / "codec.pth").unlink()
        self.assertFalse(self.engine.status["engines"][FISH_S1_ENGINE]["available"])
        with patch("local.local_synthesis.subprocess.run") as run:
            with self.assertRaisesRegex(LocalSynthesisUnavailable, "setup_fish_s1"):
                self.engine.submit_preview(self.payload, "missing", None, self.catalog)
            run.assert_not_called()
        self.assertEqual([], self.engine.list_jobs())

    def test_cache_discovery_skips_partial_downloads(self):
        snapshots = self.root / "models--fishaudio--s1-mini" / "snapshots"
        (snapshots / "z").mkdir(parents=True)
        (snapshots / "z" / "config.json").write_text("{}")
        self.model.rename(snapshots / "a")
        with patch.dict(os.environ, SHANYE_FISH_S1_MODEL_DIR="", HF_HUB_CACHE=str(self.root)), \
             patch.object(fish_s1, "DEFAULT_MODEL", self.root / "empty"), patch.object(fish_s1, "ROOT", self.root):
            self.assertEqual((snapshots / "a").resolve(), fish_s1.find_model())

    def test_voice_needs_transcript_but_no_zonos_codes(self):
        voices = self.catalog.voices(self.offline)
        self.assertEqual(self.voice_id, voices["default_preset_ids"][FISH_S1_ENGINE])
        voice, = voices["voices"]
        self.assertIn(FISH_S1_ENGINE, voice["engines"])
        self.assertNotIn("zonos3", voice["engines"])
        for content in (b" \n", b"\xff", None):
            if content is None:
                self.transcript.unlink()
            else:
                self.transcript.write_bytes(content)
            preset, = self.catalog.presets(self.offline)["items"]
            self.assertNotIn(FISH_S1_ENGINE, preset["voice"]["engines"])
            with self.assertRaisesRegex(ValueError, "逐字稿"):
                self.engine.submit_preview(self.payload, "voice", None, self.catalog)

    def test_preview_runs_offline_and_publishes_wav_with_matching_cues(self):
        path = self.root / "demo.sqlite"
        LocalLibrary.seed_demo_if_empty(path)
        library = LocalLibrary(path)
        choices = self.engine.preview_choices({**self.payload, "chapter_id": "rain-1"}, library, self.catalog)
        self.payload["preview_passage_id"] = choices["items"][0]["id"]
        with patch("local.local_synthesis.threading.Thread.start"):
            job = self.engine.submit_preview(self.payload, "preview", library, self.catalog)

        def infer(cmd, **kwargs):
            with wave.open(cmd[cmd.index("--output") + 1], "wb") as output:
                output.setparams((1, 2, 44100, 0, "NONE", ""))
                output.writeframes(bytes(88200))
            return subprocess.CompletedProcess(cmd, 0)

        with patch("local.local_synthesis.subprocess.run", side_effect=infer) as run:
            self.engine._run(job)
        info = self.engine.job(job)
        self.assertEqual("succeeded", info["state"], info.get("error"))
        cmd, = run.call_args.args
        self.assertEqual(["-m", "local.fish_s1"], cmd[1:3])
        for option, value in (("--model", str(self.model)), ("--ref-audio", str(self.audio)),
                              ("--ref-text", "雨后的清晨。"), ("--speed", "1.2"), ("--device", "cpu")):
            self.assertEqual(value, cmd[cmd.index(option) + 1])
        for key in ("HF_HUB_OFFLINE", "TRANSFORMERS_OFFLINE", "HF_DATASETS_OFFLINE"):
            self.assertEqual("1", run.call_args.kwargs["env"][key])
        self.assertFalse(Path(cmd[cmd.index("--output") + 1]).exists())
        artifact = self.engine.artifact(info["chapters"][0]["artifact_id"])
        manifest = json.loads(Path(artifact["manifest_path"]).read_text(encoding="utf-8"))
        self.assertEqual(FISH_S1_ENGINE, manifest["profile"]["engine"])
        self.assertEqual(cmd[cmd.index("--text") + 1], manifest["text"])
        self.assertEqual(1000, manifest["cues"][-1]["end_ms"])
        self.assertEqual(1.2, manifest["speed"])

    def test_preview_estimate_does_not_count_reference_pauses_twice(self):
        chapter = {"title": "", "segments": [
            {"id": "s", "sentence_index": 0, "spoken_text": "雨后的清晨。雨后的清晨。"},
        ]}
        entry = self.catalog.entry(self.voice_id)
        # 5 spoken characters in the 3 s reference, 10 in this preview.
        passage, = self.engine._passages(chapter, FISH_S1_ENGINE, entry, {"speed": 1.2})
        self.assertAlmostEqual(5, passage.seconds)

    def test_chunking_does_not_drop_text_at_sentence_or_hard_limit(self):
        text = "第一句。第二句！" + "山雨落下，" * 55 + "风" * 135 + "。第三句？"
        parts = list(fish_s1.chunks(text))
        self.assertEqual(text, "".join(parts))
        self.assertGreater(len(parts), 4)
        self.assertTrue(all(0 < len(part) <= 80 for part in parts))
        self.assertEqual([], list(fish_s1.chunks("……！")))
