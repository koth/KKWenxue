import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import numpy as np

from local import voxtream3 as vox
from local.launcher import LocalVoiceCatalog
from local.local_synthesis import FISH_S1_ENGINE, VOXTREAM_ENGINE, LocalSynthesisEngine, LocalSynthesisUnavailable


class VoXtreamPreviewTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.model = root / "model"
        for name in vox.MODEL_FILES:
            path = self.model / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(bytes(2048))
        self.enterContext(patch.dict(os.environ, SHANYE_LOCAL_TTS_ENGINE="",
                                     SHANYE_VOXTREAM3_MODEL_DIR=str(self.model), SHANYE_VOXTREAM3_DEVICE="cuda"))
        self.enterContext(patch.object(vox, "encoder_ready", return_value=True))
        self.enterContext(patch("local.local_synthesis.shutil.which", return_value="ffmpeg"))
        with patch.object(LocalSynthesisEngine, "_python_has_packages", return_value=True):
            self.engine = LocalSynthesisEngine(output=root / "output")
        self.audio = root / "青年说书人.wav"
        self.audio.touch()
        self.catalog = LocalVoiceCatalog(Mock(), root=root, custom_root=root / "custom")
        self.identifier = next(iter(self.catalog.entries))
        self.payload = dict(book_id="studio-demo", chapter_id="rain-1", chapter_ids=["rain-1"],
                            local_engine=VOXTREAM_ENGINE, voice_preset_version_id=self.identifier)
        self.library = Mock()
        self.library.payload.return_value = [{"title": "", "segments": [
            {"id": "row", "sentence_index": 0, "spoken_text": "雨后天晴了，树梢上的小鸟在唱歌。"}
        ]}]

    def test_default_and_missing_resources(self):
        self.assertEqual(VOXTREAM_ENGINE, self.engine.default_engine)
        self.assertTrue(self.engine.status["engines"][VOXTREAM_ENGINE]["available"])
        with patch.dict(os.environ, SHANYE_LOCAL_TTS_ENGINE=FISH_S1_ENGINE), \
             patch("local.fish_s1.model_ready", return_value=True):
            self.assertEqual(FISH_S1_ENGINE, self.engine.default_engine)
        for name in (vox.MIMI, vox.SPEAKER, *vox.NLTK_FILES):
            path = self.model / name
            path.write_bytes(b"partial")
            self.assertFalse(self.engine.vox_ready)
            with self.assertRaisesRegex(LocalSynthesisUnavailable, "setup_voxtream3"):
                self.engine.submit_preview(self.payload, "", self.library, self.catalog)
            path.write_bytes(bytes(2048))
        self.assertEqual([], self.engine.list_jobs())

    def test_voice_without_codes_or_transcript_uses_default_rate(self):
        remote = Mock()
        remote.transport.online = False
        voice, = self.catalog.voices(remote)["voices"]
        self.assertIn(VOXTREAM_ENGINE, voice["engines"])
        self.assertNotIn(FISH_S1_ENGINE, voice["engines"])
        self.assertFalse(voice["transcript_available"])
        result = self.engine.preview_choices(self.payload, self.library, self.catalog)
        self.assertEqual(4, result["speaking_rate_sps"])
        self.assertEqual(6, vox.preview_rate({}, {"speed": 2}))
        self.assertEqual(2, vox.preview_rate({}, {"speed": 0.2}))
        with self.assertRaises(ValueError):
            vox.preview_rate({}, {"use_speaking_rate_control": "false"})

    def test_manual_sps_is_absolute_and_only_applies_when_enabled(self):
        export = {"speed": 1.5, "speaking_rate_sps": 3.1}
        with patch.object(vox, "read_reference") as decode:
            choice = self.engine.preview_choices({**self.payload, "export": export}, self.library, self.catalog)
            self.assertEqual(3.1, choice["speaking_rate_sps"])
            self.assertIsNone(vox.preview_rate({}, {**export, "use_speaking_rate_control": False}))
            decode.assert_not_called()
        for value in [True, "3", 1.9, 6.1, float("nan"), None]:
            with self.assertRaises(ValueError):
                vox.preview_rate({}, {"speaking_rate_sps": value})

    def test_live_rate_is_scoped_to_job_and_records_only_consumed_values(self):
        entry = self.catalog.entry(self.identifier)
        job = {"state": "running", "config": {}}
        self.engine.jobs.update({"one": job, "other": {"state": "running"}})
        generator = Mock()
        generator.config.mimi_frame_ms = 80

        def stream(**kwargs):
            rates = kwargs["speaking_rate"]
            self.assertTrue(kwargs["return_progress"])
            yield b"a", 0, {"speaking_rate": next(rates)}
            with self.assertRaises(ValueError):
                self.engine.action("other", "set-speaking-rate", speaking_rate_sps=3)
            with self.assertRaises(ValueError):
                self.engine.action("one", "set-speaking-rate", speaking_rate_sps=9)
            for value in (4.0, 4.5):
                self.engine.action("one", "set-speaking-rate", speaking_rate_sps=value)
            for _ in range(2):
                yield b"b", 0, {"speaking_rate": next(rates)}

        generator.generate_stream.side_effect = stream

        def run(label, command, timeout):
            path = Path(command[command.index("--rate-control") + 1])
            rate = float(command[command.index("--speaking-rate") + 1])
            frames, changes = vox.generate_frames(generator, self.audio, "天晴了。", rate, path)
            path.with_suffix(".json").write_text(json.dumps(changes), encoding="utf-8")
            return b"".join(frames)

        with patch.object(self.engine, "_run_python_wav", side_effect=run):
            result = self.engine._generate_reference_wav(
                VOXTREAM_ENGINE, "天晴了。", entry, {"speaking_rate_sps": 3}, job=job
            )
        self.assertEqual(b"abb", result)
        self.assertEqual([{"start_ms": 0, "sps": 3}, {"start_ms": 80, "sps": 4.5}],
                         job["config"]["speaking_rate_changes"])
        self.assertNotIn("speaking_rate_sps", job)
        self.assertFalse(list(self.engine.output.iterdir()))
        with self.assertRaises(ValueError):
            self.engine.action("one", "set-speaking-rate", speaking_rate_sps=3.5)

    def test_control_off_passes_none_to_model(self):
        generator = Mock()
        generator.generate_stream.return_value = [(b"a", 0, {"speaking_rate": None})]
        frames, changes = vox.generate_frames(generator, self.audio, "天晴了。", None, None)
        self.assertIsNone(generator.generate_stream.call_args.kwargs["speaking_rate"])
        self.assertEqual(([b"a"], []), (frames, changes))

    def test_native_rate_matches_plan_and_is_omitted_when_off(self):
        self.audio.with_suffix(".txt").write_text("雨后的清晨，街道上很安静。", encoding="utf-8")
        entry = self.catalog.entry(self.identifier)
        # Eleven spoken characters over four seconds, excluding padding.
        audio = np.pad(np.ones(4 * vox.SAMPLE_RATE, dtype=np.float32) * 0.1, vox.SAMPLE_RATE)
        with patch.object(vox, "read_reference", return_value=audio) as decode, \
             patch.object(self.engine, "_run_python_wav") as run:
            for enabled, speed, expected in [(True, 1, 2.75), (True, 1.2, 3.3), (False, 1.2, None)]:
                export = {"speed": speed, "use_speaking_rate_control": enabled}
                result = self.engine.preview_choices({**self.payload, "export": export}, self.library, self.catalog)
                self.assertEqual(expected, result["speaking_rate_sps"])
                self.engine._generate_reference_wav(VOXTREAM_ENGINE, "天晴了。", entry, export)
                label, command, _ = run.call_args.args
                self.assertEqual("VoXtream3", label)
                self.assertEqual(["-m", "local.voxtream3"], command[1:3])
                self.assertEqual(str(self.audio), command[command.index("--ref-audio") + 1])
                self.assertEqual("cuda", command[command.index("--device") + 1])
                self.assertNotIn("--speed", command)
                if enabled:
                    self.assertAlmostEqual(expected, float(command[command.index("--speaking-rate") + 1]))
                else:
                    self.assertNotIn("--speaking-rate", command)
            decode.assert_called_once()
