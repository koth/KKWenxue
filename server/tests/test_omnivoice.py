from contextlib import closing
from pathlib import Path
import sys
import tempfile
import unittest

from server.config import ENGINE, OMNIVOICE_ENGINE, OMNIVOICE_MODEL, OMNIVOICE_REVISION, Settings
from server.db import connect
from server.omnivoice_runtime import OmniVoiceEngine
from server.presets import snapshot
from server.tests.fixtures import install_test_voice
from server.voices import DEFAULT_PRESET_ID
from server.worker import Worker


class OmniVoiceConfigTests(unittest.TestCase):
    def test_server_snapshot_and_worker_select_offline_omnivoice(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            settings = Settings(
                state=root / "state",
                audio=root / "audio",
                min_free_bytes=0,
                tts_engine=OMNIVOICE_ENGINE,
                omnivoice_python=Path(sys.executable),
                omnivoice_model_path=root / "omnivoice-model",
            )
            install_test_voice(settings)
            model = settings.omnivoice_model_path
            (model / "audio_tokenizer").mkdir(parents=True)
            for path in (model / "config.json", model / "model.safetensors", model / "audio_tokenizer" / "model.safetensors"):
                path.touch()
            with closing(connect(settings)) as db:
                config = snapshot(db, settings, DEFAULT_PRESET_ID, None)["generation"]
            self.assertEqual(OMNIVOICE_ENGINE, config["engine"])
            self.assertEqual(OMNIVOICE_MODEL, config["model"])
            self.assertEqual(OMNIVOICE_REVISION, config["inference_revision"])
            self.assertEqual("voice-clone-prompt", config["inference_mode"])
            self.assertIsInstance(Worker(settings).engine, OmniVoiceEngine)

    def test_snapshot_can_select_omnivoice_without_changing_default_engine(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            settings = Settings(
                state=root / "state",
                audio=root / "audio",
                min_free_bytes=0,
                tts_engine=ENGINE,
                omnivoice_python=Path(sys.executable),
                omnivoice_model_path=root / "omnivoice-model",
            )
            install_test_voice(settings)
            model = settings.omnivoice_model_path
            (model / "audio_tokenizer").mkdir(parents=True)
            for path in (model / "config.json", model / "model.safetensors", model / "audio_tokenizer" / "model.safetensors"):
                path.touch()
            with closing(connect(settings)) as db:
                config = snapshot(db, settings, DEFAULT_PRESET_ID, None, OMNIVOICE_ENGINE)["generation"]
            self.assertEqual(ENGINE, settings.active_engine)
            self.assertEqual(OMNIVOICE_ENGINE, config["engine"])
            self.assertEqual("voice-clone-prompt", config["inference_mode"])
            self.assertEqual([16.0], config["cuda_graph_buckets"])
            self.assertEqual(1, config["batch_size"])

if __name__ == "__main__":
    unittest.main()
