import base64
import io
import tempfile
import unittest
import wave
from pathlib import Path

import numpy as np

from local.launcher import LocalVoiceCatalog
from local.voice_clone import LocalVoiceEncoder


class OfflineRemote:
    class Transport:
        online = False

    transport = Transport()


class OnlineRemote(OfflineRemote):
    class Transport:
        online = True

    transport = Transport()


class VoiceCatalogTests(unittest.TestCase):
    def test_scans_preencoded_sounds_and_supports_linchuan_alias(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "林川.mp3").write_bytes(b"reference")
            np.save(root / "LinChuan.codes.npy", np.zeros((4, 10), dtype=np.int32))
            (root / "林川.txt").write_text("这是林川的逐字稿", encoding="utf-8")
            (root / "未编码.mp3").write_bytes(b"reference")

            catalog = LocalVoiceCatalog(LocalVoiceEncoder(), root, custom_root=root / "custom")
            items = catalog.presets(OfflineRemote())["items"]

            self.assertEqual({"林川", "未编码"}, {item["name"] for item in items})
            ready = next(item for item in items if item["name"] == "林川")
            pending = next(item for item in items if item["name"] == "未编码")
            self.assertTrue(ready["ready"])
            self.assertTrue(ready["voice"]["transcript_available"])
            self.assertFalse(pending["ready"])
            self.assertIn("缺少", pending["voice"]["description"])

    def test_offline_catalog_returns_local_default_and_no_remote_dependency(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "说书先生.mp3").write_bytes(b"reference")
            np.save(root / "说书先生.codes.npy", np.zeros((4, 10), dtype=np.int32))

            catalog = LocalVoiceCatalog(LocalVoiceEncoder(), root, custom_root=root / "custom")
            voices = catalog.voices(OfflineRemote())

            self.assertEqual(1, len(voices["voices"]))
            self.assertEqual(
                voices["voices"][0]["preset_id"], voices["default_preset_id"]
            )
            self.assertTrue(voices["voices"][0]["ready"])

    def test_libra_builtin_voices_are_exposed_only_when_enabled(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            catalog = LocalVoiceCatalog(LocalVoiceEncoder(), root, custom_root=root / "custom")
            catalog.set_libra_available(True)

            voices = catalog.voices(OfflineRemote())["voices"]
            libra = next(item for item in voices if item["preset_id"] == "libra-bob")
            self.assertEqual(["libra"], libra["engines"])
            self.assertEqual("bob", libra["libra_voice"])
            self.assertTrue(catalog.entry("libra-bob")["libra_ready"])

    def test_invalid_codes_are_visible_but_cannot_be_published(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "坏音色.mp3").write_bytes(b"reference")
            (root / "坏音色.codes.npy").write_bytes(b"not a numpy file")

            catalog = LocalVoiceCatalog(LocalVoiceEncoder(), root, custom_root=root / "custom")
            item = catalog.presets(OfflineRemote())["items"][0]
            self.assertFalse(item["ready"])
            with self.assertRaisesRegex(ValueError, "预编码文件无效"):
                catalog.publish(item["id"], OnlineRemote())

    def test_offline_install_keeps_encoded_voice_in_local_catalog(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "sounds"
            custom = Path(temporary) / "local-voices"
            root.mkdir()
            audio = io.BytesIO()
            with wave.open(audio, "wb") as wav:
                wav.setnchannels(1)
                wav.setsampwidth(2)
                wav.setframerate(44100)
                wav.writeframes(b"\x01\x00" * (44100 * 3))
            codes = io.BytesIO()
            np.save(codes, np.zeros((4, 10), dtype=np.int32))

            catalog = LocalVoiceCatalog(
                LocalVoiceEncoder(), root, custom_root=custom
            )
            result = catalog.install_preencoded(
                {
                    "name": "我的离线音色",
                    "ref_text": "这是我的参考音频。",
                    "audio_base64": base64.b64encode(audio.getvalue()).decode(),
                    "codes_base64": base64.b64encode(codes.getvalue()).decode(),
                }
            )

            self.assertTrue(result["id"].startswith("local-"))
            entry = catalog.entry(result["id"])
            self.assertIsNotNone(entry)
            self.assertEqual("我的离线音色", entry["name"])
            self.assertTrue(entry["ready"])
            self.assertFalse(entry["builtin"])
            self.assertTrue(entry["text"].is_file())


if __name__ == "__main__":
    unittest.main()
