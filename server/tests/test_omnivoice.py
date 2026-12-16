"""Exercise the real OmniVoice process boundary, without GPU or downloaded weights."""
from contextlib import closing
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import numpy as np

from server import omnivoice_runtime
from server.config import ENGINE, OMNIVOICE_ENGINE, OMNIVOICE_MODEL, OMNIVOICE_REVISION, Settings
from server.db import connect
from server.omnivoice_runtime import OmniVoiceEngine
from server.omnivoice_service import generate_clips
from server.omnivoice_narration import (
    DEFAULT_JOIN_PAUSE_MS, GENERATION_MAX_CHARS, JOIN_PAUSE_MS,
    BOUNDED_PAUSES_SPEECH_PLAN, CLAUSE48_SPEECH_PLAN, COMMA200_SPEECH_PLAN, LEGACY_SPEECH_PLAN, OMNIVOICE_SPEECH_PLAN, SOFT64_SPEECH_PLAN,
    SENTENCE_SPEECH_PLAN, join_clips, join_pause_ms, narration_fragments,
)
from server.presets import capabilities, snapshot
from server.tests.fixtures import install_test_voice
from server.text_normalization import normalize_tts_text
from server.voices import (
    DEFAULT_PRESET_ID, GANLIAN_PRESET_ID, OMNIVOICE_DEFAULT_PRESET_ID, default_preset_for,
)
from server.worker import Worker

# Stands in for server/omnivoice_service.py: same JSONL protocol, real numpy
# clips, and a request log so the split/seed/ordering contract can be asserted.
FAKE = '''import json, pathlib, sys
import numpy as np

log = pathlib.Path(sys.argv[sys.argv.index("--model") + 1]).with_suffix(".requests")
print(json.dumps(dict(event="ready", device="cpu", flashinfer=False)), flush=True)
for line in sys.stdin:
    if not line.strip():
        continue
    request = json.loads(line)
    with log.open("a", encoding="utf-8") as handle:
        handle.write(json.dumps(request, ensure_ascii=False) + "\\n")
    if request.get("op") != "generate":
        print(json.dumps(dict(ok=False, error="unknown")), flush=True)
        continue
    if not (request.get("ref_text") or "").strip():
        print(json.dumps(dict(ok=False, error="需要逐字稿")), flush=True)
        continue
    files = []
    for path in request["outputs"]:
        # One second per clause, so the concatenation length proves the join.
        np.save(path, np.full(24000, 0.1, dtype=np.float32), allow_pickle=False)
        files.append(path)
    print(json.dumps(dict(ok=True, files=files, prompt_cache_hit=False)), flush=True)
'''

PASSED = dict(accepted=True, differences=[])
FAILED = dict(accepted=False, differences=[], gaps=[dict(text="木门")])


class OmniVoiceDecodeTests(unittest.TestCase):
    def test_variable_length_decode_restores_reference_tuning_after_failure(self):
        cudnn = SimpleNamespace(benchmark=True)
        torch = SimpleNamespace(backends=SimpleNamespace(cudnn=cudnn), cuda=Mock())
        model = Mock(device="cuda:0")

        def prompt(**kwargs):
            self.assertTrue(cudnn.benchmark)
            return SimpleNamespace(ref_text=kwargs["ref_text"])

        def fail(**kwargs):
            self.assertFalse(cudnn.benchmark)
            raise RuntimeError("decode failed")

        model.create_voice_clone_prompt.side_effect = prompt
        model.generate.side_effect = fail
        modules = {"torch": torch, "omnivoice.utils.text": SimpleNamespace(add_punctuation=str)}
        with patch.dict(sys.modules, modules), self.assertRaisesRegex(RuntimeError, "decode failed"):
            generate_clips(model, ["春风。"], ref_audio="ref.wav", ref_text="参考。",
                           speed=1, steps=32, seed=None, prompt_cache={})
        self.assertTrue(cudnn.benchmark)


class OmniVoiceConfigTests(unittest.TestCase):
    def settings_for(self, root, engine):
        settings = Settings(
            state=root / "state",
            audio=root / "audio",
            min_free_bytes=0,
            tts_engine=engine,
            omnivoice_python=Path(sys.executable),
            omnivoice_model_path=root / "omnivoice-model",
        )
        install_test_voice(settings)
        model = settings.omnivoice_model_path
        (model / "audio_tokenizer").mkdir(parents=True, exist_ok=True)
        for path in (model / "config.json", model / "model.safetensors",
                     model / "audio_tokenizer" / "model.safetensors"):
            path.touch()
        return settings

    def test_engine_specific_defaults_and_ganlian_builtin_registry(self):
        with tempfile.TemporaryDirectory() as root:
            zonos = self.settings_for(Path(root), ENGINE)
            capabilities_zonos = capabilities(zonos)
            self.assertEqual("clone-xinpaishuoshuren-zonos3-v2", OMNIVOICE_DEFAULT_PRESET_ID)
            self.assertEqual(DEFAULT_PRESET_ID, OMNIVOICE_DEFAULT_PRESET_ID)
            self.assertEqual(DEFAULT_PRESET_ID, capabilities_zonos["default_preset_id"])
            self.assertEqual(OMNIVOICE_DEFAULT_PRESET_ID,
                             capabilities_zonos["default_preset_ids"][OMNIVOICE_ENGINE])
            self.assertTrue(any(voice["preset_id"] == GANLIAN_PRESET_ID
                                for voice in capabilities_zonos["voices"]))
            omni = self.settings_for(Path(root), OMNIVOICE_ENGINE)
            self.assertEqual(OMNIVOICE_DEFAULT_PRESET_ID, capabilities(omni)["default_preset_id"])
            with closing(connect(omni)) as db:
                for engine in (ENGINE, OMNIVOICE_ENGINE):
                    xin_pai = snapshot(db, omni, "clone-xinpaishuoshuren-zonos3-v1", None, engine)
                    self.assertEqual(DEFAULT_PRESET_ID, xin_pai["voice_preset_version_id"])
                    self.assertEqual("clone:xinpaishuoshuren-zonos3-v2", xin_pai["generation"]["speaker"])
                migrated = snapshot(db, omni, "clone-nianqingshuoshuren-zonos3-v2", None)
                self.assertEqual(migrated, snapshot(db, omni, "clone-nianqingshuoshuren-zonos3-v3", None))
                liluo = snapshot(db, omni, "clone-liluoshuoshuren-zonos3-v1", None)
            self.assertEqual("clone-nianqingshuoshuren-zonos3-v4", migrated["voice_preset_version_id"])
            self.assertEqual("clone:nianqingshuoshuren-zonos3-v4", migrated["generation"]["speaker"])
            self.assertEqual("clone-liluoshuoshuren-zonos3-v2", liluo["voice_preset_version_id"])
            self.assertEqual("clone:liluoshuoshuren-zonos3-v2", liluo["generation"]["speaker"])
            self.assertEqual(DEFAULT_PRESET_ID, default_preset_for(ENGINE))
            self.assertEqual(OMNIVOICE_DEFAULT_PRESET_ID, default_preset_for(OMNIVOICE_ENGINE))

    def test_server_snapshot_and_worker_select_offline_omnivoice(self):
        with tempfile.TemporaryDirectory() as root:
            settings = self.settings_for(Path(root), OMNIVOICE_ENGINE)
            with closing(connect(settings)) as db:
                config = snapshot(db, settings, DEFAULT_PRESET_ID, None)["generation"]
            self.assertEqual(OMNIVOICE_ENGINE, config["engine"])
            self.assertEqual(OMNIVOICE_MODEL, config["model"])
            self.assertEqual(OMNIVOICE_REVISION, config["inference_revision"])
            self.assertEqual("voice-clone-prompt", config["inference_mode"])
            self.assertEqual(OMNIVOICE_SPEECH_PLAN, config["speech_plan"])
            self.assertTrue(config["ref_text"])
            self.assertIsInstance(Worker(settings).engine, OmniVoiceEngine)

    def test_snapshot_can_select_omnivoice_without_changing_default_engine(self):
        with tempfile.TemporaryDirectory() as root:
            settings = self.settings_for(Path(root), ENGINE)
            with closing(connect(settings)) as db:
                config = snapshot(db, settings, DEFAULT_PRESET_ID, None, OMNIVOICE_ENGINE)["generation"]
            self.assertEqual(ENGINE, settings.active_engine)
            self.assertEqual(OMNIVOICE_ENGINE, config["engine"])
            self.assertEqual("voice-clone-prompt", config["inference_mode"])
            self.assertEqual([16.0], config["cuda_graph_buckets"])
            self.assertEqual(1, config["batch_size"])

    def test_capabilities_require_a_reference_transcript_only_for_omnivoice(self):
        with tempfile.TemporaryDirectory() as root:
            settings = self.settings_for(Path(root), ENGINE)
            self.assertFalse(capabilities(settings)["reference_text_required"])
            settings.tts_engine = OMNIVOICE_ENGINE
            self.assertTrue(capabilities(settings)["reference_text_required"])

    def test_snapshot_rejects_a_voice_without_a_reference_transcript(self):
        from server.catalog import DomainError
        with tempfile.TemporaryDirectory() as root:
            settings = self.settings_for(Path(root), OMNIVOICE_ENGINE)
            manifest = settings.zonos_voice_path / "voices.json"
            voices = json.loads(manifest.read_text(encoding="utf-8"))
            for voice in voices["voices"]:
                voice["transcript"] = "   "
            manifest.write_text(json.dumps(voices), encoding="utf-8")
            with closing(connect(settings)) as db:
                with self.assertRaises(DomainError) as caught:
                    snapshot(db, settings, DEFAULT_PRESET_ID, None, OMNIVOICE_ENGINE)
            self.assertEqual("speaker", caught.exception.details["field"])


class OmniVoiceEngineTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        root = Path(self.temp.name)
        self.settings = Settings(
            state=root / "state", audio=root / "audio", min_free_bytes=0,
            tts_engine=OMNIVOICE_ENGINE,
            omnivoice_python=Path(sys.executable),
            omnivoice_model_path=root / "fake-model",
            omnivoice_flashinfer=False,
        )
        install_test_voice(self.settings)
        model = self.settings.omnivoice_model_path
        model.mkdir(parents=True, exist_ok=True)
        for path in (model / "config.json", model / "model.safetensors"):
            path.touch()
        (model / "audio_tokenizer").mkdir(exist_ok=True)
        (model / "audio_tokenizer" / "model.safetensors").touch()
        fake_service = root / "fake_service.py"
        fake_service.write_text(FAKE, encoding="utf-8")
        patcher = patch.object(omnivoice_runtime, "SERVICE_SCRIPT", fake_service)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.engine = OmniVoiceEngine(self.settings, {})
        self.addCleanup(self.engine.close)
        with closing(connect(self.settings)) as db:
            self.config = snapshot(db, self.settings, DEFAULT_PRESET_ID, None)["generation"]
        self.log = model.with_suffix(".requests")

    def requests(self):
        if not self.log.is_file():
            return []
        return [json.loads(line) for line in self.log.read_text(encoding="utf-8").splitlines()]

    def row(self, text="林川推开木门。", segment_index=3):
        return dict(id="sentence", chapter_index=2, segment_index=segment_index,
                    spoken_text=text, attempt_number=1)

    def generate(self, rows, config=None, verify=PASSED):
        with patch.object(self.engine.verifier, "verify", return_value=verify):
            return self.engine.generate(rows, config or self.config)

    def test_long_segment_is_split_into_lossless_bounded_clauses(self):
        text = "林川推开木门，看着屋内的摆设。" * 8
        row = self.row(text)
        samples = self.generate([row])[0]
        request = self.requests()[-1]
        self.assertGreater(len(request["texts"]), 1)
        self.assertTrue(all(len(t) <= GENERATION_MAX_CHARS for t in request["texts"]))
        # Nothing may be dropped or reordered by the inference-only boundary.
        self.assertEqual(normalize_tts_text(text), "".join(request["texts"]))
        execution = self.engine.last_execution[row["id"]]
        self.assertEqual(request["texts"], [p["text"] for p in execution["parts"]])
        # The fake service returns solid tone, so every join is topped up in full.
        expected = len(request["texts"]) * 24000 + sum(
            j["inserted_ms"] * 24 for j in execution["joins"]
        )
        self.assertEqual(expected, len(samples))

    def test_long_sentence_with_no_safe_pause_stays_whole(self):
        clause = "春风拂过河岸" * 12
        for text in (clause, clause + "1,000元", clause + "12:30分"):
            self.assertEqual([text], narration_fragments(text))
        self.assertEqual([clause + "，", "河对岸也亮起了灯。"],
                         narration_fragments(clause + "，河对岸也亮起了灯。"))

    def test_only_new_jobs_break_up_medium_length_sentences(self):
        text = "春风拂过河岸" * 6 + "，" + "雨点落在石桥" * 6 + "。"
        row = self.row(text)
        self.generate([row], {**self.config, "speech_plan": LEGACY_SPEECH_PLAN})
        self.assertEqual([text], self.requests()[-1]["texts"])
        self.assertEqual(LEGACY_SPEECH_PLAN, self.engine.last_execution[row["id"]]["speech_plan"])
        self.generate([row])
        self.assertEqual(narration_fragments(text), self.requests()[-1]["texts"])
        self.assertEqual(2, len(self.requests()[-1]["texts"]))

    def test_frozen_v3_medium_sentence_keeps_its_context(self):
        text = "实际上，河上为了通行的确是有大量浮桥的，但对于一个只有几升小米的过客来说，却不可能靠着自己渡过去。"
        self.assertGreater(len(text), GENERATION_MAX_CHARS)
        self.assertEqual([text], narration_fragments(text, SOFT64_SPEECH_PLAN))

    def test_join_pause_follows_the_punctuation_it_was_cut_at(self):
        # Each case is the clause that ENDS at the join, so the pause is owed
        # by its own trailing mark, not by the sentence the segment belongs to.
        cases = {
            "门外雨停了，": "，",
            "他说：": "：",
            "雨停了；": "；",
            "林川来了。": "。",
            "林川来了！": "！",
            "他来了？": "？",
            "他来了……": "…",
        }
        for text, mark in cases.items():
            expected = next(p for group, p in JOIN_PAUSE_MS.items() if mark in group)
            self.assertEqual(expected, join_pause_ms(text, SOFT64_SPEECH_PLAN), text)

    def test_join_pause_looks_past_closing_quotes_and_falls_back(self):
        # The cut may land after a closer, so the mark it belongs to is the one
        # before it. An unpunctuated cut keeps the weakest boundary.
        self.assertEqual(join_pause_ms("他说：“林川来了。”"), 500)
        self.assertEqual(join_pause_ms("林川来了"), DEFAULT_JOIN_PAUSE_MS)
        self.assertEqual(join_pause_ms("林川来了 "), DEFAULT_JOIN_PAUSE_MS)

    def test_frozen_v4_comma_keeps_longer_natural_silence(self):
        text = "林川迎着山风推开记忆中那扇斑驳掉漆的木门听见里面传来响声，看着屋内那些被经年的灰尘遮盖却依然熟悉的摆设。"
        row = self.row(text)
        # A clip that already ends in silence must not gain a whole extra pause.
        loud = np.full(24000, 0.1, dtype=np.float32)
        quiet = np.zeros(12000, dtype=np.float32)
        clips = [np.concatenate([loud, quiet[:4800]]), np.concatenate([quiet[:7200], loud])]

        def fake_request(request):
            return dict(ok=True, files=request["outputs"], prompt_cache_hit=False)

        def fake_load(path, **_):
            return clips[int(Path(path).stem.split("-")[1])]

        with patch.object(self.engine, "_request", side_effect=fake_request), \
             patch.object(self.engine.verifier, "verify", return_value=PASSED), \
             patch("server.omnivoice_runtime.np.load", side_effect=fake_load):
            samples = self.engine.generate([row], {**self.config, "speech_plan": COMMA200_SPEECH_PLAN})[0]
        joins = self.engine.last_execution[row["id"]]["joins"]
        self.assertEqual(1, len(joins))
        self.assertEqual(200, joins[0]["target_ms"])
        self.assertEqual(500, joins[0]["existing_ms"])
        self.assertEqual(0, joins[0]["inserted_ms"])
        self.assertEqual(60000, len(samples))

    def test_frozen_v3_short_segment_stays_a_single_take(self):
        row = self.row("门外雨停了，林川放下书。")
        samples = self.generate([row], {**self.config, "speech_plan": SOFT64_SPEECH_PLAN})[0]
        self.assertEqual(["门外雨停了，林川放下书。"], self.requests()[-1]["texts"])
        self.assertEqual(24000, len(samples))
        self.assertEqual([], self.engine.last_execution[row["id"]]["joins"])

    def test_frozen_v5_short_chinese_commas_keep_two_real_gaps(self):
        row = self.row("永和五年，时值七月，正当初秋。")
        samples = self.generate([row], {**self.config, "speech_plan": BOUNDED_PAUSES_SPEECH_PLAN})[0]
        self.assertEqual(["永和五年，", "时值七月，", "正当初秋。"], self.requests()[0]["texts"])
        self.assertEqual(3 * 24000 + 2 * 4800, len(samples))
        joins = self.engine.last_execution[row["id"]]["joins"]
        self.assertEqual([200, 200], [join["inserted_ms"] for join in joins])
        for frozen in (CLAUSE48_SPEECH_PLAN, SOFT64_SPEECH_PLAN):
            self.assertEqual([row["spoken_text"]], narration_fragments(row["spoken_text"], frozen))

    def test_short_sentence_preserves_commas_in_a_single_model_take(self):
        row = self.row("永和五年，时值七月，正当初秋。")
        self.generate([row])
        self.assertEqual([row["spoken_text"]], self.requests()[0]["texts"])
        self.assertEqual([], self.engine.last_execution[row["id"]]["joins"])

    def test_dialogue_transition_is_explicit_even_when_the_catalogue_ends_mid_quote(self):
        first = "他开口问小姑娘：“小妹妹，你是谁？"
        passage = first + "我怎么在这里？这里是长乐帮吗？”"
        self.generate([self.row(first)])
        self.assertEqual([first + "”"], self.requests()[0]["texts"])
        self.assertEqual([], self.engine.last_execution["sentence"]["joins"])
        self.assertEqual([first + "”", "我怎么在这里？", "这里是长乐帮吗？"],
                         narration_fragments(passage))
        self.assertEqual(["他开口问小姑娘：小妹妹，你是谁？"],
                         narration_fragments(first, SENTENCE_SPEECH_PLAN))
        clips = [np.ones(2400, dtype=np.float32)] * 3
        _, joins = join_clips(narration_fragments(passage), clips)
        self.assertEqual([("？", 500)] * 2, [(j["reason"], j["target_ms"]) for j in joins])

    def test_dialogue_cues_are_limited_to_direct_speech_in_the_same_take(self):
        for text in ('她问：「你读过《山海经》吗？！」', '她问： "你读过山海经吗？"'):
            self.assertEqual(["她问：“你读过山海经吗？”"], narration_fragments(text))
        for text in ("他问：风停了吗？", "时间是12:30。", "他写道：“好”，接着放下笔。", "“走吧！”"):
            self.assertEqual([normalize_tts_text(text)], narration_fragments(text))
        lead = "他走到门前问道："
        speech = "雨点落在石桥" * 8 + "吗？"
        self.assertEqual([lead, speech], narration_fragments(lead + "“" + speech + "”"))

    def test_long_sentence_keeps_enumerations_and_short_tail_in_context(self):
        names = "大晋征讨大都督青、徐、兖、豫、扬诸军事，"
        text = "八月秋后，" + names + "太后亲父褚裒兴师北伐，不过一月有余，遇前锋青州代陂一败而狼狈归于广陵。"
        parts = narration_fragments(text)
        self.assertEqual(text, "".join(parts))
        self.assertEqual(2, len(parts))
        self.assertTrue(any(names in part for part in parts))
        self.assertTrue(parts[0].endswith("，"))

    def test_comma_counts_quiet_edges_without_cutting_syllables(self):
        loud = np.full(12000, .1, dtype=np.float32)
        # Quiet model tails are audible samples and must be retained verbatim.
        quiet = np.full(1200, .003, dtype=np.float32)
        left, right = np.r_[loud, quiet], np.r_[quiet, loud]
        samples, joins = join_clips(["春风，", "秋雨。"], [left, right])
        self.assertEqual((100, 100), (joins[0]["existing_ms"], joins[0]["inserted_ms"]))
        np.testing.assert_array_equal(samples, np.r_[left, np.zeros(2400), right])

    def test_only_excess_silent_edges_are_trimmed_at_consecutive_joins(self):
        tone = np.full(9600, .15, dtype=np.float32)
        gap = np.zeros(12000, dtype=np.float32)
        clips = [np.r_[tone, gap], np.r_[gap, tone, gap], np.r_[gap, tone]]
        samples, joins = join_clips(["春风，", "夜雨。", "明月。"], clips)
        self.assertEqual([650, 350], [j["trimmed_ms"] for j in joins])
        np.testing.assert_array_equal(samples, np.r_[tone, np.zeros(8400), tone, np.zeros(15600), tone])

    def test_breath_and_whisper_are_protected_even_beyond_the_pause_ceiling(self):
        tone = np.full(24000, .1, dtype=np.float32)
        breath = np.full(9000, .0045, dtype=np.float32)
        clips = [np.r_[tone, breath], np.full(24000, .001, dtype=np.float32)]
        samples, joins = join_clips(["风起，", "夜静。"], clips)
        self.assertEqual(0, joins[0]["trimmed_ms"])
        np.testing.assert_array_equal(samples, np.concatenate(clips))

    def test_internal_comma_shortens_only_the_middle_of_a_long_silent_hold(self):
        tone = np.full(7200, .1, dtype=np.float32)
        silence = np.zeros(14400, dtype=np.float32)
        # Speech edges, a brief word-internal closure and an audible breath
        # must survive even when the comma pause is shortened.
        first = np.r_[silence, tone, silence[:1200], tone]
        second = np.r_[tone, np.full_like(silence, .006), tone, silence]
        original = np.r_[first, silence, second]
        text = ["风停了，她继续往前走。"]
        joined, joins = join_clips(text, [original])
        np.testing.assert_array_equal(joined, np.r_[first, silence[:6720], second])
        self.assertEqual([], joins)
        for unchanged in (["她继续往前走。"], ["他问：风停了吗？"], ["一共1,000元。"]):
            np.testing.assert_array_equal(original, join_clips(unchanged, [original])[0])
        np.testing.assert_array_equal(original, join_clips(text, [original], BOUNDED_PAUSES_SPEECH_PLAN)[0])

    def test_sentence_gap_already_present_in_quiet_room_tone_is_not_padded_again(self):
        tone = np.full(24000, .1, dtype=np.float32)
        quiet = np.full(6000, .001, dtype=np.float32)
        clips = [np.r_[tone, quiet], np.r_[quiet, tone]]
        samples, joins = join_clips(["天晴了。", "她推开门。"], clips)
        self.assertEqual(0, joins[0]["inserted_ms"])
        np.testing.assert_array_equal(samples, np.concatenate(clips))

    def test_comma_planning_protects_numbers_and_never_sends_punctuation_alone(self):
        self.assertEqual(
            ["在12:30核对1,000、3.14和2,000，再登记。"],
            narration_fragments("在12:30核对1,000、3.14和2，000，，再登记。"),
        )
        self.assertEqual([], narration_fragments("“，。”"))
        self.assertEqual(["天胡开局。", "永和五年，时值七月。"],
                         narration_fragments("天胡开局。永和五年，时值七月。"))

    def test_segment_without_spoken_content_is_skipped_without_a_request(self):
        result = self.engine.generate([self.row("……")], self.config)[0]
        self.assertIsInstance(result, ValueError)
        self.assertEqual([], self.requests())
        self.assertEqual("skipped", self.engine.last_execution["sentence"]["state"])

    def test_missing_reference_transcript_is_refused_before_any_request(self):
        with self.assertRaisesRegex(RuntimeError, "逐字稿"):
            self.engine.generate([self.row()], {**self.config, "ref_text": "  "})
        self.assertEqual([], self.requests())

    def test_manual_retry_override_skips_only_verification(self):
        with patch.object(self.engine.verifier, "verify") as verify:
            samples = self.engine.generate([self.row()], {
                **self.config, "verification_override": "manual-retry",
            })[0]
        self.assertEqual(24000, len(samples))
        verify.assert_not_called()
        self.assertEqual("manual-retry",
                         self.engine.last_execution["sentence"]["verification_overridden"])

    def test_unknown_speech_plan_and_stale_revision_are_refused(self):
        with self.assertRaisesRegex(RuntimeError, "朗读策略"):
            self.engine.generate([self.row()], {**self.config, "speech_plan": "other"})
        with self.assertRaisesRegex(RuntimeError, "旧合成配置"):
            self.engine.generate([self.row()], {**self.config, "inference_revision": "old"})

    def test_changed_reference_audio_is_refused(self):
        (self.settings.audio / self.config["ref_audio_path"]).write_bytes(b"changed")
        with self.assertRaisesRegex(RuntimeError, "缓存已变更"):
            self.engine.generate([self.row()], self.config)

    def test_real_omission_is_rejected_and_not_published(self):
        row = self.row()
        result = self.generate([row], verify=FAILED)[0]
        self.assertIsInstance(result, ValueError)
        execution = self.engine.last_execution[row["id"]]
        self.assertEqual("rejected-content", execution["state"])
        self.assertEqual(["rejected-content"], [p["state"] for p in execution["parts"]])

    def test_per_fragment_fallback_accepts_a_whole_segment_misalignment(self):
        text = "林川迎着山风推开记忆中那扇斑驳掉漆的木门听见里面传来响声，看着屋内那些被经年的灰尘遮盖却依然熟悉的摆设。"
        row = self.row(text)
        # One ASR pass over joined clauses can misalign at the artificial
        # boundary; every clause on its own still reads completely.
        with patch.object(self.engine.verifier, "verify",
                          side_effect=[FAILED, PASSED, PASSED]):
            samples = self.engine.generate([row], self.config)[0]
        self.assertNotIsInstance(samples, Exception)
        execution = self.engine.last_execution[row["id"]]
        self.assertTrue(execution["content_verified"])
        self.assertEqual("per-fragment-coverage",
                         execution["verification_checks"][0]["fallback"])

    def test_real_omission_in_one_clause_survives_the_fallback(self):
        text = "林川迎着山风推开记忆中那扇斑驳掉漆的木门听见里面传来响声，看着屋内那些被经年的灰尘遮盖却依然熟悉的摆设。"
        row = self.row(text)
        with patch.object(self.engine.verifier, "verify",
                          side_effect=[FAILED, FAILED, PASSED]):
            result = self.engine.generate([row], self.config)[0]
        self.assertIsInstance(result, ValueError)
        self.assertEqual("rejected-content", self.engine.last_execution[row["id"]]["state"])

    def test_clauses_of_one_segment_share_a_single_resident_request(self):
        # omnivoice_batch_size defaults to 1, so each segment is its own
        # request, but all of its clauses must travel together in it.
        row = self.row("林川迎着山风推开记忆中那扇斑驳掉漆的木门听见里面传来响声，看着屋内那些被经年的灰尘遮盖却依然熟悉的摆设。")
        self.generate([row])
        self.assertEqual(1, len(self.requests()))
        self.assertEqual(2, len(self.requests()[0]["texts"]))

    def test_several_segments_batch_their_clauses_into_one_request(self):
        self.settings.omnivoice_batch_size = 2
        rows = [self.row("林川推开了那扇木门。", 3),
                self.row("门外雨停了，林川放下书。", 4)]
        results = self.generate(rows)
        self.assertEqual(1, len(self.requests()))
        self.assertEqual([r["spoken_text"] for r in rows], self.requests()[0]["texts"])
        self.assertFalse(any(isinstance(r, Exception) for r in results))


if __name__ == "__main__":
    unittest.main()
