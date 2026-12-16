"""Published ZONOS3 voice versions shared by Android and the workbench."""

DEFAULT_CLONE_ID = "xinpaishuoshuren-zonos3-v2"
DEFAULT_VOICE_NAME = "新派说书人"
DEFAULT_PRESET_ID = "clone-" + DEFAULT_CLONE_ID
SHUOSHUREN3_CLONE_ID = "shuoshuren3-zonos3-v1"
LILUO_CLONE_ID = "liluoshuoshuren-zonos3-v2"
LILUO_PRESET_ID = "clone-" + LILUO_CLONE_ID
OLD_LILUO_CLONE_ID = "liluoshuoshuren-zonos3-v1"
OLD_LILUO_PRESET_ID = "clone-" + OLD_LILUO_CLONE_ID
QINGNIAN_CLONE_ID = "nianqingshuoshuren-zonos3-v4"
QINGNIAN_PRESET_ID = "clone-" + QINGNIAN_CLONE_ID
QINGNIAN_VOICE_NAME = "青年说书人"
OMNIVOICE_DEFAULT_PRESET_ID = DEFAULT_PRESET_ID
# Resolve older client selections only when a new snapshot is created.
REPLACED_PRESETS = {
    "clone-xinpaishuoshuren-zonos3-v1": DEFAULT_PRESET_ID,
    OLD_LILUO_PRESET_ID: LILUO_PRESET_ID,
    "clone-nianqingshuoshuren-zonos3-v2": QINGNIAN_PRESET_ID,
    "clone-nianqingshuoshuren-zonos3-v3": QINGNIAN_PRESET_ID,
}
GANLIAN_PRESET_ID = "clone-upload-74aafeb754c30a3bdb9a0f0c"


def default_preset_for(engine: str) -> str:
    return OMNIVOICE_DEFAULT_PRESET_ID if engine == "omnivoice-0.2.1-cuda" else DEFAULT_PRESET_ID

# Kept as a legacy identifier for old snapshots; it is no longer published
# or returned by the capabilities endpoint.
HAORAN_PRESET_ID = 'zonos3-haoran-v1'

# These references are shipped as immutable, pre-encoded assets on the GPU
# host.  Their IDs are part of the task snapshot, so renaming the display
# label does not invalidate existing jobs.
BUILTIN_CLONE_PRESETS = (
    ("clone-linchuan-zonos3-v1", "林川", "linchuan-zonos3-v1"),
    ("clone-shuoshuxiansheng-zonos3-v2", "说书先生", "shuoshuxiansheng-zonos3-v2"),
    (QINGNIAN_PRESET_ID, QINGNIAN_VOICE_NAME, QINGNIAN_CLONE_ID),
    (LILUO_PRESET_ID, "利落说书人", LILUO_CLONE_ID),
    (GANLIAN_PRESET_ID, "干练说书人", "upload-74aafeb754c30a3bdb9a0f0c"),
    (DEFAULT_PRESET_ID, DEFAULT_VOICE_NAME, DEFAULT_CLONE_ID),
    ("clone-" + SHUOSHUREN3_CLONE_ID, "说书人3", SHUOSHUREN3_CLONE_ID),
)
BUILTIN_PRESET_IDS: set[str] = {
    *(preset_id for preset_id, _name, _clone_id in BUILTIN_CLONE_PRESETS),
}

NARRATOR_INSTRUCTION = (
    "You are a helpful assistant. 用标准普通话，以平静自然的语气讲述故事，语速适中。<|endofprompt|>"
)

def available_voices(_settings):
    return [
        dict(preset_id=preset_id, speaker='clone:' + clone_id, label=name,
             description='中文男声 · 预置克隆', native_language='中文')
        for preset_id, name, clone_id in BUILTIN_CLONE_PRESETS
    ]


def is_clone_speaker(speaker: str) -> bool:
    return isinstance(speaker, str) and speaker.startswith("clone:")


def display_instruction(instruct: str) -> str:
    if instruct in {"参考音频克隆", ""}:
        instruct = NARRATOR_INSTRUCTION
    return instruct.removeprefix("You are a helpful assistant.").removesuffix("<|endofprompt|>").strip()
