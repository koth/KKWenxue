from contextlib import closing
import io
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import Mock, PropertyMock, patch
import wave

from local.library import LocalLibrary
from local.local_synthesis import LocalSynthesisEngine, LOCAL_ENGINE, OMNIVOICE_ENGINE
from local.preview_passages import preview_passages


class LocalPreviewSegmentTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        db = LocalLibrary.initialize_downloads(root / "books.sqlite")
        self.library = LocalLibrary(db)
        with closing(sqlite3.connect(db)) as connection, connection:
            connection.execute("INSERT INTO books VALUES (?, ?)", ("book", "书"))
            connection.execute("INSERT INTO chapters (id,book_id,title,chapter_index,chapter_number,body) VALUES (?,?,?,?,?,?)",
                               ("chapter", "book", "章节名", 0, 1,
                                "第一句。\n\n" + ("雨落在湖面上，" * 5 + "夜色已深。") * 20 + "\n\n🌙最后一段。"))
        self.segments = self.library.payload("book", ["chapter"])[0]["segments"]
        self.engine = LocalSynthesisEngine(output=root / "audio")
        ready = patch.object(LocalSynthesisEngine, "zonos_ready", new_callable=PropertyMock, return_value=True)
        ready.start()
        self.addCleanup(ready.stop)
        self.voices = Mock()
        self.voices.entry.return_value = {"name": "旁白", "speaker": "voice", "ready": True}
        self.payload = dict(book_id="book", chapter_ids=["chapter"], voice_preset_version_id="voice",
                            local_engine=LOCAL_ENGINE)

    def render(self, payload):
        audio = io.BytesIO()
        with wave.open(audio, "wb") as wav:
            wav.setparams((1, 2, 24000, 0, "NONE", ""))
            wav.writeframes(bytes(48000))
        with patch("local.local_synthesis.threading.Thread.start"):
            job = self.engine.submit_preview(payload, "key", self.library, self.voices)
        with patch.object(self.engine, "_generate_wav", return_value=audio.getvalue()) as generate:
            self.engine._run(job)
        info = self.engine.job(job)
        self.assertEqual("succeeded", info["state"], info.get("error"))
        artifact = self.engine.artifact(info["chapters"][0]["artifact_id"])
        manifest = json.loads(Path(artifact["manifest_path"]).read_text())
        self.assertEqual(generate.call_args.args[0], manifest["text"])
        return info, manifest

    def test_selected_last_segment_is_the_only_audio_and_retains_its_source_offset(self):
        last = self.segments[-1]
        job, manifest = self.render({**self.payload, "preview_segment_id": last["id"]})
        self.assertEqual(last["spoken_text"], manifest["text"])
        number = last["segment_index"] + 1
        self.assertEqual(number, job["preview_segment_number"])
        self.assertEqual(number, manifest["preview_segment_number"])
        self.assertFalse(manifest["complete"])
        self.assertEqual([], manifest["title_cues"])
        cue, = manifest["cues"]
        self.assertEqual((0, 1000), (cue["start_ms"], cue["end_ms"]))
        for field in ("start_utf16", "end_utf16", "sentence_index", "original_text"):
            self.assertEqual(last[field], cue[field])

    def test_default_opening_cues_cover_exactly_the_text_sent_to_synthesis(self):
        _, manifest = self.render(self.payload)
        self.assertTrue(manifest["text"].startswith("章节名。第一句。"))
        self.assertNotIn("最后一段", manifest["text"])
        self.assertEqual(1, len(manifest["title_cues"]))
        included = [cue["original_text"].strip() for cue in manifest["cues"] if cue["kind"] == "body"]
        self.assertEqual("章节名。" + "".join(included), manifest["text"])

    def test_omnivoice_preview_keeps_dialogue_marks_until_model_planning(self):
        from server.omnivoice_narration import narration_fragments

        text = "他开口问小姑娘：“小妹妹，你是谁？我怎么在这里？这里是长乐帮吗？”"
        chapter = self.library._chapter(dict(id="chapter", title="章节名", chapter_index=0,
                                             chapter_number=1, book_id="book", body=text), "书")
        self.voices.entry.return_value["omnivoice_ready"] = True
        with patch.object(self.library, "payload", return_value=[chapter]), \
             patch.object(LocalSynthesisEngine, "omnivoice_ready", new_callable=PropertyMock, return_value=True), \
             patch("local.local_synthesis.threading.Thread.start"):
            job = self.engine.submit_preview({**self.payload, "local_engine": OMNIVOICE_ENGINE},
                                             "dialogue", self.library, self.voices)
        self.assertEqual(["章节名。", "他开口问小姑娘：“小妹妹，你是谁？”", "我怎么在这里？", "这里是长乐帮吗？"],
                         narration_fragments(self.engine.jobs[job]["_text"]))

    def test_minute_passages_cover_the_chapter_and_match_the_submitted_audio(self):
        options = self.engine.preview_choices({**self.payload, "chapter_id": "chapter"}, self.library, self.voices)["items"]
        self.assertGreater(len(options), 2)
        self.assertEqual("".join(s["spoken_text"] for s in self.segments), "".join(p["text"] for p in options))
        self.assertTrue(all(45 <= p["estimated_seconds"] <= 75 for p in options))
        last = options[-1]
        job, manifest = self.render({**self.payload, "preview_passage_id": last["id"]})
        self.assertEqual(last["number"], job["preview_segment_number"])
        self.assertEqual(last["text"], manifest["text"])
        self.assertEqual([], manifest["title_cues"])
        self.assertGreater(len(manifest["cues"]), 1)
        self.assertEqual(self.segments[-1]["end_utf16"], manifest["cues"][-1]["end_utf16"])
        self.assertEqual(1000, manifest["cues"][-1]["end_ms"])

    def test_shorter_recording_at_faster_speed_groups_more_text(self):
        chapter = self.library.payload("book", ["chapter"])[0]
        normal = self.engine._passages(chapter, OMNIVOICE_ENGINE, {}, {"speed": 1})
        fast = self.engine._passages(chapter, OMNIVOICE_ENGINE, {}, {"speed": 1.5})
        self.assertLess(len(fast), len(normal))
        self.assertGreater(len(fast[0].items), len(normal[0].items))

    def test_old_passage_cannot_play_an_unrelated_range(self):
        with self.assertRaisesRegex(ValueError, "重新选择"):
            self.engine.submit_preview({**self.payload, "preview_passage_id": "wrong-range"},
                                       "key", self.library, self.voices)
        self.assertFalse(self.engine.list_jobs())

    def test_unsplittable_sentence_and_short_chapter_stay_whole(self):
        chapter = self.library.payload("book", ["chapter"])[0]
        for text in ("早。", "春风" * 160 + "。"):
            chapter["segments"] = [
                {**self.segments[0], "spoken_text": text[i:i+100], "segment_index": i}
                for i in range(0, len(text), 100)
            ]
            groups = preview_passages(chapter, units_per_second=3)
            self.assertEqual([text], [g.summary(1)["text"] for g in groups])

    def test_stale_or_unknown_id_cannot_fall_back_to_opening(self):
        with self.assertRaisesRegex(ValueError, "重新选择"):
            self.engine.submit_preview({**self.payload, "preview_segment_id": "other"}, "key",
                                       self.library, self.voices)
        self.assertEqual([], self.engine.list_jobs())
