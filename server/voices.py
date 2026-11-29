"""Published ZONOS3 voice versions shared by Android and the workbench."""

DEFAULT_CLONE_ID = "nianqingshuoshuren2-zonos3-v1"
DEFAULT_VOICE_NAME = "年轻说书人2"
DEFAULT_PRESET_ID = "clone-" + DEFAULT_CLONE_ID
# Kept as a legacy identifier for old snapshots; it is no longer published
# or returned by the capabilities endpoint.
HAORAN_PRESET_ID = 'zonos3-haoran-v1'

# These references are shipped as immutable, pre-encoded assets on the GPU
# host.  Their IDs are part of the task snapshot, so renaming the display
# label does not invalidate existing jobs.
BUILTIN_CLONE_PRESETS = (
    ("clone-linchuan-zonos3-v1", "林川", "linchuan-zonos3-v1"),
    ("clone-nianqingshuoshuren-zonos3-v1", "年轻说书人", "nianqingshuoshuren-zonos3-v1"),
    ("clone-nianqingshuoshuren2-zonos3-v1", "年轻说书人2", "nianqingshuoshuren2-zonos3-v1"),
    ("clone-shuoshuxiansheng-zonos3-v1", "说书先生", "shuoshuxiansheng-zonos3-v1"),
)
BUILTIN_PRESET_IDS: set[str] = {
    *(preset_id for preset_id, _name, _clone_id in BUILTIN_CLONE_PRESETS),
}

NARRATOR_INSTRUCTION = (
    "You are a helpful assistant. 用标准普通话，以平静自然的语气讲述故事，语速适中。<|endofprompt|>"
)

def available_voices(_settings):
    return [
        dict(preset_id='clone-linchuan-zonos3-v1', speaker='clone:linchuan-zonos3-v1',
             label='林川', description='中文男声 · 预置克隆', native_language='中文'),
        dict(preset_id='clone-nianqingshuoshuren-zonos3-v1', speaker='clone:nianqingshuoshuren-zonos3-v1',
             label='年轻说书人', description='中文男声 · 预置克隆', native_language='中文'),
        dict(preset_id='clone-nianqingshuoshuren2-zonos3-v1', speaker='clone:nianqingshuoshuren2-zonos3-v1',
             label='年轻说书人2', description='中文男声 · 预置克隆', native_language='中文'),
        dict(preset_id='clone-shuoshuxiansheng-zonos3-v1', speaker='clone:shuoshuxiansheng-zonos3-v1',
             label='说书先生', description='中文男声 · 预置克隆', native_language='中文'),
    ]


def is_clone_speaker(speaker: str) -> bool:
    return isinstance(speaker, str) and speaker.startswith("clone:")


def display_instruction(instruct: str) -> str:
    if instruct in {"参考音频克隆", ""}:
        instruct = NARRATOR_INSTRUCTION
    return instruct.removeprefix("You are a helpful assistant.").removesuffix("<|endofprompt|>").strip()
