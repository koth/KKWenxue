from __future__ import annotations

import json
import time
import uuid

from .catalog import DomainError
from .config import (ENGINE, MODEL, REVISION, NORMALIZATION, SEGMENTATION,
                     OMNIVOICE_ENGINE, OMNIVOICE_MODEL, OMNIVOICE_REVISION)
from .db import encoded
from .voices import REPLACED_PRESETS, available_voices, NARRATOR_INSTRUCTION, default_preset_for, is_clone_speaker
from .zonos_runtime import SPEECH_PLAN, VERIFICATION, INFERENCE_REVISION
from .zonos_voices import voice_manifest
from .narration import VERSION as NARRATION_VERSION
from .omnivoice_runtime import OMNIVOICE_SPEECH_PLAN


def capabilities(settings):
    engine=settings.active_engine
    omnivoice = engine == OMNIVOICE_ENGINE
    engines = [
        dict(id=ENGINE,label='ZONOS3-Mini',available=settings.zonos_ready),
        dict(id=OMNIVOICE_ENGINE,label='OmniVoice',available=settings.omnivoice_ready),
    ]
    return dict(engine=engine,model=OMNIVOICE_MODEL if omnivoice else MODEL,
        revision=OMNIVOICE_REVISION if omnivoice else REVISION,
        engines=engines,
        voices=available_voices(settings),default_preset_id=default_preset_for(engine),
        default_preset_ids={ENGINE: default_preset_for(ENGINE), OMNIVOICE_ENGINE: default_preset_for(OMNIVOICE_ENGINE)},
        languages=['Chinese'],instruction=False,voice_cloning=True,
        reference_upload=False,
        # OmniVoice estimates the target length from the reference transcript,
        # so a voice without one cannot be used with that engine at all.
        reference_text_required=omnivoice,
        preencoded_upload=True,
        speech_verification=VERIFICATION if settings.speech_verify else None,
        voice_clone_model=str(settings.omnivoice_model_path if omnivoice else settings.zonos_model_path),voice_design=False,
        source='published-preencoded-voices',speed_range=[.75,1.5],pause_ms_range=[0,2000])


def validate_export(value):
    if set(value) - {"speed", "pause_ms", "format", "normalize_loudness"}:
        raise DomainError("未知导出参数")
    speed = value.get("speed", 1.0)
    pause = value.get("pause_ms", 180)
    if (
        isinstance(speed, bool)
        or not isinstance(speed, (float, int))
        or not 0.75 <= speed <= 1.5
    ):
        raise DomainError("speed 必须在 0.75–1.5 之间", details={"field": "speed"})
    if type(pause) is not int or not 0 <= pause <= 2000:
        raise DomainError("pause_ms 必须为 0–2000 整数", details={"field": "pause_ms"})
    if value.get("format", "m4a") != "m4a":
        raise DomainError("首版仅支持 m4a 成品")
    # Preserve the model's natural dynamics by default.  Callers can still
    # opt into the EBU-R128 export pass explicitly with true.
    normalize = value.get("normalize_loudness", False)
    if type(normalize) is not bool:
        raise DomainError(
            "normalize_loudness 必须为布尔值", details={"field": "normalize_loudness"}
        )
    return {
        "speed": float(speed),
        "pause_ms": pause,
        "format": "m4a",
        "normalize_loudness": normalize,
    }


def create_preset(db, settings, name, speaker, instruct, export):
    if not is_clone_speaker(speaker):
        raise DomainError("请选择已发布的克隆音色", details={"field": "speaker"})
    if (
        not name.strip()
        or len(name) > 100
        or not instruct.strip()
        or len(instruct) > 2000
    ):
        raise DomainError("名称须为 1–100 字符，指令须为 1–2000 字符")
    voice_manifest(settings, speaker, require_codes=settings.active_engine == ENGINE)
    identifier = uuid.uuid4().hex
    db.execute(
        "INSERT INTO presets VALUES (?,?,?,?,?,?,0)",
        (
            identifier,
            name.strip(),
            speaker,
            instruct.strip(),
            encoded(validate_export(export)),
            time.time(),
        ),
    )
    return identifier


def snapshot(db, settings, preset_id, export, engine=None):
    preset_id = REPLACED_PRESETS.get(preset_id, preset_id)
    row=db.execute('SELECT * FROM presets WHERE id=?',(preset_id,)).fetchone()
    if not row:
        raise DomainError('预设版本不存在',details={'field':'voice_preset_version_id'})
    selected_engine = engine or settings.active_engine
    if selected_engine not in (ENGINE, OMNIVOICE_ENGINE):
        raise DomainError('不支持的合成引擎', details={'field': 'engine'})
    if selected_engine == ENGINE:
        if not settings.zonos_ready:
            raise DomainError('服务器尚未安装完整的 ZONOS3 原生引擎和模型',503)
        voice=voice_manifest(settings,row['speaker'])
        generation=dict(engine=ENGINE,model=MODEL,revision=REVISION,
            speaker=row['speaker'],voice_name=voice.get('name',row['name']),language='Chinese',inference_mode='reference-codes',
            inference_revision=INFERENCE_REVISION,speech_plan=SPEECH_PLAN,
            verification=VERIFICATION if settings.speech_verify else None,
            style_source='reference-audio',text_frontend=True,seed=42,dtype='gguf-ptq',
            temperature=.75,top_p=.69,top_k=80,laci=True,short_text='auto',
            native_voice_name=voice['native_name'],reference_codes_path=voice['codes_path'],
            reference_codes_sha256=voice['codes_sha256'],
            ref_audio_sha256=voice['audio_sha256'],ref_audio_path=voice['audio_path'],
            ref_text=voice.get('transcript',''),normalization=NORMALIZATION,segmentation=SEGMENTATION)
    else:
        if not settings.omnivoice_ready:
            raise DomainError('服务器尚未安装完整的 OmniVoice Python 环境和模型',503)
        voice=voice_manifest(settings,row['speaker'],require_codes=False)
        if not (voice.get('transcript') or '').strip():
            # OmniVoice derives the target length from the reference transcript;
            # without one it falls back to an unrelated English sentence and the
            # tail of every segment is dropped.
            raise DomainError('这个音色没有参考逐字稿，OmniVoice 无法合成；请选择带逐字稿的音色',
                              details={'field':'speaker'})
        generation=dict(engine=OMNIVOICE_ENGINE,model=OMNIVOICE_MODEL,revision=OMNIVOICE_REVISION,
            speaker=row['speaker'],voice_name=voice.get('name',row['name']),language='Chinese',inference_mode='voice-clone-prompt',
            inference_revision=OMNIVOICE_REVISION,speech_plan=OMNIVOICE_SPEECH_PLAN,
            verification=VERIFICATION if settings.speech_verify else None,
            style_source='reference-audio',text_frontend=True,seed=42,dtype='float16',
            steps=settings.omnivoice_steps,batch_size=settings.omnivoice_batch_size,
            flashinfer=settings.omnivoice_flashinfer,cuda_graph=settings.omnivoice_cuda_graph,
            cuda_graph_buckets=list(settings.omnivoice_cuda_graph_buckets),
            audio_tokenizer_device=settings.omnivoice_audio_tokenizer_device,
            speed=1.0,ref_audio_sha256=voice['audio_sha256'],ref_audio_path=voice['audio_path'],
            ref_text=voice.get('transcript','').strip(),normalization=NORMALIZATION,segmentation=SEGMENTATION)
    clone_id=row['speaker'][6:] if row['speaker'].startswith('clone:') else None
    if clone_id:generation['voice_clone_ref_id']=clone_id
    return dict(voice_preset_version_id=row['id'],preset_name=row['name'],generation=generation,
        narration=dict(version=NARRATION_VERSION,titles={}),
        export=validate_export(export if export is not None else json.loads(row['export_json'])))
