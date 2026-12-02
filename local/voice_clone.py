"""Encode new MP3/WAV references locally and publish immutable server presets."""
import base64
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import wave

import numpy as np

from tts.common import digest, exclusive_file_lock, file_digest

ROOT=Path(__file__).resolve().parents[1]


class LocalVoiceEncoder:
    def __init__(self,root=None,cache=None):
        self.root=Path(root or os.environ.get('SHANYE_ZONOS_ENCODER_ROOT',ROOT/'tmp/zonos3-mini')).expanduser()
        self.cache=Path(cache or ROOT/'.workbench/reference-voices')
        layouts=(self.root,self.root/'ZONOS3-Mini-main'/'servers'/'ggml')
        self.binary=self._first_file(
            path
            for layout in layouts
            for path in (
                layout/'build-metal/zac-encoder-cli',
                layout/'build-metal/zac-encoder-cli.exe',
                layout/'build-local/zac-encoder-cli',
                layout/'build-local/zac-encoder-cli.exe',
            )
        )
        self.encoder=self._first_file(
            path
            for layout in layouts
            for path in (
                layout/'clone-models/zac-encoder.gguf',
                layout/'gguf/zac-encoder.gguf',
            )
        )
        self.teacher=self._first_file(
            path
            for layout in layouts
            for path in (
                layout/'clone-models/ssl-teacher.gguf',
                layout/'gguf/ssl-teacher.gguf',
            )
        )
        self.dll_dir=self._first_file(
            path
            for layout in layouts
            for path in (layout/'build-local'/'bin',layout/'build-metal'/'bin')
            if path.is_dir()
        )

    @staticmethod
    def _first_file(paths):
        for path in paths:
            if path.is_file() or path.is_dir():
                return path
        return next(iter(paths), Path(""))

    def _process_environment(self):
        environment=os.environ.copy()
        paths=[self.binary.parent]
        if self.dll_dir:
            paths.insert(0,self.dll_dir)
        environment["PATH"]=os.pathsep.join(str(path) for path in paths if path)+os.pathsep+environment.get("PATH","")
        return environment

    @property
    def ready(self):
        return all(p.is_file() for p in (self.binary,self.encoder,self.teacher)) and shutil.which('ffmpeg') is not None

    @staticmethod
    def _validate_codes(raw):
        try:
            values=np.load(io.BytesIO(raw),allow_pickle=False)
        except (OSError,ValueError,EOFError) as exc:
            raise ValueError('参考音色编码文件无效') from exc
        if (
            not isinstance(values,np.ndarray)
            or values.ndim!=2
            or values.shape[1]!=10
            or not 1<=values.shape[0]<=500
            or not np.issubdtype(values.dtype,np.integer)
            or values.min()<0
            or values.max()>4095
        ):
            raise ValueError('参考编码须为 [T,10] 且取值为 0–4095')

    def _wav_reference(self,data,cache_key):
        directory=self.cache/cache_key
        directory.mkdir(parents=True,exist_ok=True)
        audio=directory/'reference.wav'
        if not audio.is_file():
            original=directory/'input.media'
            original.write_bytes(data)
            try:
                subprocess.run(
                    ['ffmpeg','-v','error','-nostdin','-y','-i',str(original),
                     '-t','31','-ac','1','-ar','44100','-c:a','pcm_s16le',str(audio)],
                    check=True,capture_output=True,timeout=30,
                )
            except subprocess.CalledProcessError as exc:
                raise ValueError('参考音频无法解码，请选择有效 MP3、WAV 或 M4A') from exc
            except subprocess.TimeoutExpired as exc:
                raise ValueError('参考音频转换超时，请更换录音') from exc
        try:
            with wave.open(str(audio),'rb') as wav:
                duration=wav.getnframes()/wav.getframerate()
                frames=wav.readframes(wav.getnframes())
        except (OSError,wave.Error) as exc:
            raise ValueError('参考音频格式无效') from exc
        if not 3<=duration<=30 or not any(frames):
            raise ValueError('请选择 3–30 秒、非静音的单人参考录音')
        return directory,audio,duration

    def prepare_preencoded(self,audio_path,codes_path,transcript='',name=None):
        audio_path=Path(audio_path)
        codes_path=Path(codes_path)
        if not audio_path.is_file() or not codes_path.is_file():
            raise ValueError('本地音色缺少参考音频或预编码文件')
        data=audio_path.read_bytes()
        raw_codes=codes_path.read_bytes()
        self._validate_codes(raw_codes)
        directory,audio,duration=self._wav_reference(data,digest(data))
        return dict(
            name=(name or audio_path.stem).strip()[:100] or '本地参考音色',
            ref_text=transcript.strip(),
            audio_sha256=file_digest(audio),
            codes_sha256=file_digest(codes_path),
            duration_ms=round(duration*1000),
            audio_base64=base64.b64encode(audio.read_bytes()).decode(),
            codes_base64=base64.b64encode(raw_codes).decode(),
        )

    def prepare(self,data,filename,transcript=''):
        if not self.ready:
            raise ValueError('本机缺少 ZONOS3 参考音频编码器，请配置 SHANYE_ZONOS_ENCODER_ROOT')
        if not data or len(data)>20*1024*1024 or len(transcript)>3000:
            raise ValueError('参考音频须小于 20 MB，逐字稿最多 3000 字符')
        directory=self.cache/digest(data)
        directory.mkdir(parents=True,exist_ok=True)
        audio=directory/'reference.wav'
        codes=directory/'reference.codes.npy'
        metadata=directory/'encoded.json'
        with exclusive_file_lock(directory / ".encode.lock"):
            existing=json.loads(metadata.read_text()) if metadata.exists() else None
            if not (existing and audio.is_file() and codes.is_file() and
                file_digest(audio)==existing['audio_sha256'] and file_digest(codes)==existing['codes_sha256']):
                original=directory/'input.media'
                original.write_bytes(data)
                try:
                    subprocess.run(['ffmpeg','-v','error','-nostdin','-y','-i',str(original),'-t','31','-ac','1','-ar','44100','-c:a','pcm_s16le',str(audio)],
                        check=True,capture_output=True,timeout=30,env=self._process_environment())
                    with wave.open(str(audio),'rb') as wav:
                        duration=wav.getnframes()/wav.getframerate()
                        frames=wav.readframes(wav.getnframes())
                    if not 3<=duration<=30 or not any(frames):
                        raise ValueError('请选择 3–30 秒、非静音的单人参考录音')
                    result=subprocess.run([str(self.binary),str(self.encoder),str(self.teacher),'--audio',str(audio),str(codes),'--gpu'],
                        capture_output=True,timeout=240,env=self._process_environment())
                    if result.returncode or not codes.is_file():
                        raise ValueError('参考音频编码失败，请重试或更换录音')
                except subprocess.CalledProcessError as exc:
                    raise ValueError('参考音频无法解码，请选择有效 MP3、WAV 或 M4A') from exc
                except subprocess.TimeoutExpired as exc:
                    raise ValueError('参考音频编码超时，原有音色仍可使用') from exc
                existing=dict(audio_sha256=file_digest(audio),codes_sha256=file_digest(codes),duration_ms=round(duration*1000))
                metadata.write_text(json.dumps(existing))
            name=Path(filename).stem.strip()[:100] or '新参考音色'
            return dict(name=name,ref_text=transcript.strip(),**existing,
                audio_base64=base64.b64encode(audio.read_bytes()).decode(),codes_base64=base64.b64encode(codes.read_bytes()).decode())
