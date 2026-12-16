# 山页 · 精品小说阅读 Android 原型

暖纸色、原生中文排版、随时离线读。Kotlin + Jetpack Compose 构建界面，Android StaticLayout 实际测量并绘制正文。最低 Android 8.0。

## 运行

用 Android Studio 打开本目录，或安装 JDK 17+、Android SDK 35 后运行：

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.kkwenxue.shanye/.MainActivity
```

如果没有配置 Android SDK 环境变量，在未提交的 `local.properties` 中设置 `sdk.dir`。

### Release APK

```sh
./gradlew :app:distReleaseApk                               # 生成未签名的 Release APK
./gradlew :app:distReleaseApk -PsignReleaseForLocalInstall=true # 用本机调试密钥签名，仅供本地安装
```

两个包都输出到项目根目录的 `dist/`。正式分发前，请用正式发布密钥签署未签名包。

## 体验

- 书房：继续阅读、精选书籍、类型筛选。
- 书架：首次安装为空书架；搜索在线书库后先导入目录，章节正文在阅读时按需加载并缓存到本机。书籍只能从在线书库加入。
- 阅读：纸页翻动（折页、纸背透字、边缘阴影）与整页平移两种动画，也可关闭动画。支持跟手拖动、松手回弹、速度判定、点击翻页及跨章节连续动画。点击中央开关菜单。
- 文字：中央工具栏提供规则式简/繁切换，自动按书籍初始文本判断当前字形；切换只改变显示层，UTF-16 原文定位、评论、书签和后续 TTS 锚点保持一致，并按书籍记住选择。
- 菜单：返回、添加/取消书签、上一页/下一页、目录、夜读、排版与书签列表；在线书籍目录提供范围/全书后台缓存、进度、暂停、继续与失败章节重试。整本 ZIP 导出独立准备并支持下载续传，校验完成后保存到用户选择的位置；当前章节阅读优先。
- 听书：主页与阅读菜单提供入口，可导入工作台的听书 ZIP 包，目录标记「可听」。全屏播放器展示书封、章节和当前句子，支持 0.8×、0.9×、1×、1.1×、1.2× 倍速（保留音高并记住选择）、15/30/45/60 分钟或自定义 1–360 分钟定时、本章结束、拖动进度、前后 15 秒、上一/下一章及已导入音色版本切换；听书目录自动定位当前章节，播完自动续播紧邻下一章，优先保持相同音色；缺章提示合成或导入，「本章结束」定时会停止续播。完整音频、版本和播放进度存本机，支持离线播放、后台/锁屏控制、逐句高亮与原文定位。其他应用开始播放音频时，小说不会被自动暂停，会自动降低音量以便两路声音共存；手动翻页后停止跟随，点「定位原文」可重新开启。阅读页听书浮条右侧的关闭按钮会停止播放、取消跟踪并隐藏浮条，清除定时和媒体通知，保留当前阅读页与听书进度。
- 评论：长按正文中的一句，按 `。！？!?…` 分句，逐行贴合文字高亮，跳过换行、段间空白和首行缩进。选择“评论”写下想法；评论以作品、章节和句子 UTF-16 范围为锚点，换字号和主题后仍能找到原句。
- 排版：纸张/夜读/青苔主题、16–28 字号、宋体/黑体、两种行间距，翻页效果偏好自动保存。系统关闭动画时尊重系统设置。
- 我的：离线藏书数、累计向前翻页数、书签列表和评论列表；点击书签直接返回原文。
- 书籍目录、按章正文缓存、阅读进度、设置和书签保存在本机 SQLite；换字体、字号后会重新排版并定位原文。

书籍目录、按章正文缓存、阅读进度和听书音频保存在本机，未接入账号或阅读进度云同步。听书支持连接任务服务器，只在显式派发时上传所选章节；听书包导入要求对应在线书籍已经在书架中。字体为 Noto Serif SC，按 SIL Open Font License 1.1 分发，许可证位于 `licenses/NotoSerifSC-OFL.txt`。

## 验证

```sh
./gradlew :app:connectedDebugAndroidTest :app:lintDebug
```

仪器测试覆盖全新安装空书架、在线目录书籍的 SQLite 顺序、规则式简繁转换、页面高度、位置恢复、Unicode 边界、设置/书签/评论持久化、中文句子分割与长按选择、高亮排除段间空白/缩进/行间距与跨页裁剪，以及翻页中间帧、短拖回弹、系统取消、连续点击防跳页、跨章节往返、平移模式和动画期间切换外观。听书测试另覆盖 UTF-16 对齐、音频/清单哈希、原文版本校验、重复导入、版本及进度持久化、损坏包/试听拒绝与整包失败回滚，以及实际倍速、暂停时调整倍速、锁屏一分钟定时暂停、本章结束、后台/锁屏自动续播、缺章停止及连续播放时的界面同步；真实 984 章验收需显式提供 `audioBundle`，不把小说音频打进 APK。

## 本地有声书合成

本地 Web 工作台与服务器合成服务已实现，见 [操作文档](server/README.md)、[OpenSpec 设计](openspec/changes/add-tts-synthesis-workbench/design.md) 与 [实施任务](openspec/changes/add-tts-synthesis-workbench/tasks.md)。本地启动：

```sh
cd web && npm ci && npm run build
cd ..
uv venv --python 3.11 .venv
uv pip sync --python .venv/Scripts/python.exe server/requirements-dev-lock.txt
.venv/Scripts/python.exe -m local.launcher --open
```

只使用本机书库和离线试听时，加上 `--offline`，启动器不会建立或重试 SSH 连接：

```sh
.venv/bin/python -m local.launcher --offline --open
```

启动后本地下载书库为空时，会自动预置一本两章的「山页试音 · 雨后小镇」，可直接在网页里测试目录、正文预览和试听；已有本地书库时不会重复添加。也可以在左侧「书库 → 从服务器拉取」选择服务器已有原文的书籍，章号可留空拉取已有章节，也可只填 `984,986-988` 等测试范围。原文校验后保存到 `.workbench/server-library.sqlite`，可重复拉取补充章节；不会自动创建合成任务。无需先准备阅读器数据库。仍可用 `--library /path/to/shanye.db` 只读浏览包含 `body` 正文的阅读器 SQLite，服务器拉取内容单独保存。目录、检索和原文预览在本地完成，提交时只发送选中章节到 GPU 服务器。

命令行也可以拉取：`.venv/Scripts/python.exe -m local.pull_book` 列出服务器书籍，`.venv/Scripts/python.exe -m local.pull_book --book-id BOOK_ID --chapters 984-986` 拉取指定范围；省略 `--chapters` 拉取服务器保存的已有章节。开发模式 `cd web && npm run dev` 的 `http://127.0.0.1:5173` 通过本地启动器连接服务器。Linux/macOS 将 `Scripts/python.exe` 替换为 `.venv/bin/python`。

正式合成支持 ZONOS3-Mini 和 OmniVoice，提供林川、说书先生、青年说书人、利落说书人、干练说书人、新派说书人和说书人3音色。ZONOS3-Mini 默认使用新派说书人，OmniVoice 默认使用青年说书人（v4），成品默认 1.0 倍速和 180ms 额外句间停顿。工作台启动时会自动扫描项目根目录 `sounds/` 下的 MP3、WAV、M4A、FLAC 和 AAC；同时存在同名 `.codes.npy` 的音频会出现在「旁白预设」中，离线工作台的 ZONOS3-Mini 优先使用新派说书人，OmniVoice 优先使用青年说书人。没有预编码的音频会显示为未编码并禁止提交，避免点选后才报错。工作台也支持上传 3–30 秒 MP3/M4A/WAV/FLAC/AAC 录音创建新音色，首次在本机编码；联网时可发布到服务器，离线时保存在本机供试听，后续合成复用缓存。逐字稿可选。支持试听、持久任务、暂停/继续、失败重试、同步播放、M4A/JSON/ZIP 下载；旧任务及历史音频保留可播放。

服务器离线时，工作台不会再把「先试听一段」请求转发到失效的 SSH 隧道：只要本机已有 `zonos3-cli`、`backbone-ptq.gguf`、`zac-keep2.gguf` 和 `sounds/*.codes.npy`，会自动切换到本地 GGML CPU 推理，生成一段本地 WAV 试听。OmniVoice 也支持离线试听：Apple Silicon Mac 安装 `uv` 后运行 `bash local/setup_omnivoice.sh`，Windows 运行 `powershell -ExecutionPolicy Bypass -File local/setup_omnivoice.ps1`。首次安装需联网下载依赖和权重；完成后重启工作台，在「声音设置 → 离线试听引擎」选择 OmniVoice。Mac 优先使用 MPS，MPS 不可用时使用 CPU，也可在启动工作台前设置 `SHANYE_OMNIVOICE_DEVICE=cpu` 强制使用 CPU。音色需要 `sounds/` 下的参考音频及同名 `.txt` 逐字稿，无需预编码文件，试听不连接服务器。Apple Silicon 还可以执行 `bash local/setup_libra_tts.sh` 准备 [Ekam/Libra-TTS](https://huggingface.co/Ekam/Libra-TTS) 的 MLX 模型；完成后离线引擎列表会显示 Libra-TTS，并提供 Nina、Sofia、Aliya、Maya、Omar、Jon、Bob、Sam 八个内置音色。Libra-TTS 使用内置音色，不读取 ZONOS3/OmniVoice 的参考录音。离线试听限制为单章、单段预览，不创建服务器持久任务；完整章节合成仍需要服务器。ZONOS3 模型默认查找 `tmp/zonos3-mini/ZONOS3-Mini-main/servers/ggml/gguf`，OmniVoice 模型默认查找 `tmp/omnivoice-model`，Libra-TTS 模型默认查找 `.workbench/models/Libra-TTS`，也可用 `SHANYE_LOCAL_TTS_ROOT` / `SHANYE_LOCAL_TTS_MODEL_DIR` / `SHANYE_OMNIVOICE_MODEL_DIR` / `SHANYE_LIBRA_TTS_MODEL_DIR` 覆盖。

**VoXtream3 普通话离线试听** 需要 Git、`uv` 和 FFmpeg。首次安装时联网运行以下命令，安装脚本会创建独立的 Python 3.11 环境，将 [herimor/voxtream3](https://huggingface.co/herimor/voxtream3)、Mimi、声纹权重和词典下载到 `.workbench/models/voxtream3/`，共约 1.35 GB。启动和试听时只用本地文件。

```sh
.venv/Scripts/python.exe -m local.setup_voxtream3
npm --prefix web run build
.venv/Scripts/python.exe -m local.launcher --offline --open
```

VoXtream3 就绪后是离线试听的首选引擎，默认使用「青年说书人」。在「声音设置 → 离线试听引擎」可切换回其他引擎。显式设置的 `SHANYE_LOCAL_TTS_ENGINE` 优先。安装脚本在检测到 `nvidia-smi` 时安装 CUDA 12.8 版 PyTorch，可加 `--cpu` 安装 CPU 版。推理优先使用 CUDA，可通过 `SHANYE_VOXTREAM3_DEVICE`（`auto`、`cuda` 或 `cpu`）、`SHANYE_VOXTREAM3_PYTHON`、`SHANYE_VOXTREAM3_MODEL_DIR` 和 `SHANYE_VOXTREAM3_TIMEOUT`（默认 900 秒）覆盖设置。

在 `sounds/` 放入 3–30 秒的参考录音即可试听，无需预编码。模型最多用前 20 秒提取音色。「启用语速控制（Use speaking rate control）」默认勾选。

- **按参考录音估算**是工作台提供的选项。有同名 UTF-8 `.txt` 逐字稿时，默认根据逐字稿和去掉首尾静音的完整录音估算平均语速，乘以滑块倍速后传给模型，范围为每秒 2–6 个音节。
- **手动指定音节数（SPS）**与[官方演示](https://github.com/herimor/voxtream/blob/main/voxtream/utils/app_demo.py)一致。目标范围是每秒 2–6 个音节，步长为 0.1，初始值为 4.0。缺少有效逐字稿时默认使用此模式。生成中可在对应任务的「调整后续语音」处修改目标。每帧读取一次最新目标，已经生成的部分保持不变。多次调速后可在任务中查看模型实际采用的目标和时间点。
- **关闭语速控制**时，模型自行决定语速。以上模式都不做后期变速。目标值用于引导推理，实际发音和停顿随文本变化，播放器倍速独立生效。

**Fish Audio S1-mini 离线试听** 需要 Git、`uv` 和 FFmpeg。首次安装前，用自己的 Hugging Face 账号在 [fishaudio/s1-mini 模型页](https://huggingface.co/fishaudio/s1-mini) 确认访问条件。下列命令在仓库根目录运行，已登录且有下载权限可直接执行第三行。

```powershell
.venv/Scripts/python.exe -m local.setup_fish_s1 --runtime-only
.workbench/fish-s1/.venv/Scripts/hf.exe auth login
.venv/Scripts/python.exe -m local.setup_fish_s1
.venv/Scripts/python.exe -m local.launcher --offline --open
```

Linux/macOS 将 `Scripts/python.exe` 和 `Scripts/hf.exe` 分别换成 `bin/python` 和 `bin/hf`。安装脚本在 `.workbench/fish-s1/` 准备独立环境及[兼容 S1 的 Fish Speech 版本](https://github.com/fishaudio/fish-speech/tree/d3df50503b36314a964f66cac1af1e19e95bcfa3)，约 3.6 GB 的权重默认放在 `.workbench/models/s1-mini/`。已有模型可设置 `SHANYE_FISH_S1_MODEL_DIR` 指向包含 `model.pth`、`codec.pth`、`config.json`、`tokenizer.tiktoken` 和 `special_tokens.json` 的目录，或直接使用 Hugging Face 本地缓存。

重启工作台，在「声音设置 → 离线试听引擎」选择 **Fish Audio S1-mini**，默认使用「青年说书人」。也可在 `sounds/` 放入 3–30 秒的参考录音和同名 UTF-8 `.txt` 逐字稿，无需 `.codes.npy`。推理优先使用 CUDA，也支持 CPU。可用 `SHANYE_FISH_S1_DEVICE=cpu`、`SHANYE_FISH_S1_PYTHON`、`SHANYE_FISH_S1_TIMEOUT`（默认 900 秒）覆盖设置。试听时只读取本地文件，缺少模型时会禁用此选项。

S1-mini 的「成品语速」以参考录音的平均语速为基准。工作台根据逐字稿和录音时长估算语速，排除首尾静音，保留句中停顿。合成后分段校准并保持音高，1.0× 尽量贴近参考，0.9× 比参考慢约一成。为避免拉伸失真，自动校准有幅度限制。播放器倍速独立生效。

重新生成 App 预置音色的 `.codes.npy` 文件时，请按 [本地 TTS 音色编码文档](docs/local-tts-voice-encoding.md) 操作。Windows 下编码器的可执行文件和 `ggml` DLL 位于不同目录，且应先将参考音频转换为 ASCII 路径的 44.1kHz 单声道 WAV。

Android 0.9.52 可在「听书 → 合成与导入」中直接选择本地书籍、从 1 开始的目录序号或范围、合成引擎、音色与 0.8×–1.2×成品语速，派发到公网任务服务器。退出 App 后服务器继续执行。本机派发的任务完成后自动下载并导入，优先局域网直连，连接失败才申请中转上传；断网自动重试、保留断点，离开页面后由持久后台任务继续，导入后可离线播放。「服务器任务」展示合成、下载与重试进度；合成失败自动按预算重试，最终失败可点「重试并跳过内容校验」，仅本次人工重试跳过校验并复用已成功音频，其他新任务仍正常校验。支持分页、任务 ID 查找、派发状态核对、播放器五档倍速和按语音段进度跟踪原文自动翻页。服务器地址和中转凭据在「服务器」中填写或导入连接配置，凭据使用 Android Keystore 加密且不参与备份；手机不持有 GPU 服务的管理凭据。每批 1–100 章；多章节会按阅读顺序拆成独立的逐章任务，当前章成功或明确失败后自动继续下一章，单章失败不再堵塞整批，断网或进程重启后从持久化队列恢复。完整说明见 [App 云端合成](docs/android-cloud-synthesis.md)。

从阅读页点「听书」会选择当前章节，优先采用本章正在使用或已选择的音色版本；切换章节时按阅读页位置定位，不会跳回其他章节的旧会话。本章没有音频时显示「本章暂无听书内容」，「去合成本章」预选当前书和章号。书房或系统媒体通知的听书入口优先打开现有播放会话；没有活动会话时，恢复上次听的章节、音色和时间，但不会自动播放。后台听书也会记住对应的原文位置；再次阅读同一本书时，以最近的听书位置或手动阅读位置为准。

原有「导入听书包」入口继续支持工作台手动下载的 ZIP。书籍 ID、章节 ID、原文哈希、修订、UTF-16 定位、清单/音频哈希及容器时长均须匹配；每包最多 1,000 个版本、4 GB。

`tts/` 中原有本地 MLX 与 CUDA CLI 仅作为历史工具保留，正式服务不调用。服务未自动恢复清理前书库或批量任务。

外网异步接单使用独立的 [Rust 通用任务中转服务](relay/README.md)：按类型投递任务，worker 轮询领取、续租，完成时先发布结果元数据和直连地址。GPU 侧的 [TTS 适配器](server/README.md#外网任务中转) 复用现有合成队列，ZIP 留在 GPU 主机，客户端连不上局域网时才申请上传中转。中转包默认保留 24 小时；其他任务类型可接入各自的 worker。
