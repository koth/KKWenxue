# 本地 TTS 音色编码

本文记录 Windows 环境下重新生成 `sounds/*.codes.npy` 的固定流程，避免再次遇到
`ggml*.dll` 找不到、中文路径导致编码器异常退出或采样率不匹配的问题。

## 文件约定

一个本地预置音色通常包含：

```text
sounds/声音名.mp3
sounds/声音名.txt
sounds/声音名.codes.npy
```

其中 `.codes.npy` 是 App 和 ZONOS3 运行时真正使用的预编码结果，格式必须是
`int32`、二维数组 `[帧数, 10]`。音频和逐字稿用于重新生成或服务端音色管理。

## Windows 固定流程

在项目根目录 `D:\work\KKWenxue` 打开 PowerShell。

### 1. 准备模型和编码器路径

当前本地构建的布局如下：

```text
tmp/zonos3-mini/ZONOS3-Mini-main/servers/ggml/
├─ build-local/
│  └─ zac-encoder-cli.exe
└─ build-local/bin/
   ├─ ggml.dll
   ├─ ggml-base.dll
   └─ ggml-cpu.dll
```

编码器可执行文件不在 `bin` 目录，但运行时 DLL 在 `bin` 目录。因此每次运行前必须
把 DLL 目录加入当前 PowerShell 会话的 `PATH`：

```powershell
$ggmlBuild = (Resolve-Path "tmp/zonos3-mini/ZONOS3-Mini-main/servers/ggml/build-local").Path
$env:PATH = "$ggmlBuild\bin;$env:PATH"
$encoder = Join-Path $ggmlBuild "zac-encoder-cli.exe"

Test-Path $encoder
Test-Path "$ggmlBuild\bin\ggml.dll"
Test-Path "tmp/zonos3-mini/ZONOS3-Mini-main/servers/ggml/gguf/zac-encoder.gguf"
Test-Path "tmp/zonos3-mini/ZONOS3-Mini-main/servers/ggml/gguf/ssl-teacher.gguf"
```

如果出现 `0xc0000135` 或提示找不到 `ggml.dll`，通常就是没有设置这段
`PATH`，或者从新的 PowerShell 窗口运行时没有重新设置。

### 2. 先把音频转成临时 WAV

不要直接把中文文件名作为 `--audio` 输入。当前 Windows 编码器在中文路径下曾出现
`0xc0000409` 异常退出；同时，编码器要求参考音频为 44.1kHz、单声道。统一先转成
ASCII 文件名的 PCM WAV：

```powershell
ffmpeg -hide_banner -loglevel error -y `
  -i "sounds/青年说书人1.mp3" `
  -ar 44100 -ac 1 -c:a pcm_s16le `
  "tmp/voice-ref-44100-mono.wav"
```

建议参考音频控制在 3–30 秒，并确认转换结果：

```powershell
ffprobe -v error -select_streams a:0 `
  -show_entries stream=sample_rate,channels,duration `
  -of default=noprint_wrappers=1 `
  "tmp/voice-ref-44100-mono.wav"
```

应看到：

```text
sample_rate=44100
channels=1
```

### 3. 运行预编码

```powershell
& $encoder `
  "tmp/zonos3-mini/ZONOS3-Mini-main/servers/ggml/gguf/zac-encoder.gguf" `
  "tmp/zonos3-mini/ZONOS3-Mini-main/servers/ggml/gguf/ssl-teacher.gguf" `
  --audio "tmp/voice-ref-44100-mono.wav" `
  "sounds/青年说书人1.codes.npy" `
  --cpu
```

成功时会输出类似：

```text
encoded 1200955 samples -> 409 frames x 10 ordinary codes in ...s
```

### 4. 验证输出

```powershell
python -c "import numpy as np; p=r'sounds/青年说书人1.codes.npy'; a=np.load(p); assert a.dtype==np.int32 and a.ndim==2 and a.shape[1]==10; print(a.shape, a.dtype, int(a.min()), int(a.max()))"
```

编码结果的数值范围应在 `0..4095` 内。不要手动修改 `.npy` 文件，也不要把
延迟矩阵或其他模型的 embedding 文件改名冒充 `.codes.npy`。

## 重新打包 APK

确认 `app/build.gradle.kts` 的 `localTtsVoiceCodeAssets` 已包含目标文件后执行：

```powershell
./gradlew.bat :app:distReleaseApk -PsignReleaseForLocalInstall=true --rerun-tasks
```

输出位置：

```text
dist/ShanYe-<版本号>-release-local.apk
```

可检查 APK 是否包含新编码：

```powershell
tar -tf "dist/ShanYe-0.9.35-release-local.apk" |
  Select-String "assets/voices/青年说书人1.codes.npy"
```

## 常见错误

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 找不到 `ggml.dll`、`ggml-cpu.dll` | DLL 目录未加入 `PATH` | 重新执行第 1 步 |
| `0xc0000409` 异常退出 | 中文输入路径或音频格式/采样率触发 Windows 编码器问题 | 按第 2 步转成 ASCII 文件名的 44.1kHz 单声道 WAV |
| 只生成很小的旧文件 | 编码器实际没有成功完成 | 检查退出码和 `encoded ...` 输出，不要只看文件是否存在 |
| APK 中没有新声线 | Gradle 资产同步任务没有重新执行，或 `localTtsVoiceCodeAssets` 未登记 | 使用 `--rerun-tasks` 重新执行 `distReleaseApk`，并检查 APK 内容 |

