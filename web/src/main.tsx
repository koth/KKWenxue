import React, { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { api, mutate, pending, uploadReference } from "./api";
import { chapterArtifacts, completeArtifactIds, voxtreamRateLabel } from "./artifacts";
import "./style.css";

type Chapter = {
  id: string;
  title: string;
  chapter_number: number;
  chapter_index: number;
  current_revision: string;
  characters: number;
  segments: number;
  same_number_order: number;
  artifacts: any[];
};
type PreviewPassage = { id: string; number: number; estimated_seconds: number; text: string };
const previewLabel = (number?: number) => number ? `第 ${number} 段试听` : "开头试听";
const labels: Record<string, string> = {
  queued: "排队中",
  running: "合成中",
  exporting: "导出中",
  pausing: "正在暂停",
  paused: "已暂停",
  cancelling: "正在取消",
  cancelled: "已取消",
  succeeded: "已完成",
  partial_failed: "部分失败",
  failed: "失败",
};
const terminal = new Set([
  "succeeded",
  "partial_failed",
  "failed",
  "cancelled",
]);
const seconds = (ms: number) =>
  `${Math.floor(ms / 60000)
    .toString()
    .padStart(2, "0")}:${Math.floor((ms / 1000) % 60)
    .toString()
    .padStart(2, "0")}`;
  const presetIsReady = (item: any) =>
  item?.ready !== false && item?.voice?.ready !== false;
function presetsFromVoices(voices: any[]) {
  return voices
    .filter((voice) => voice?.ready !== false)
    .map((voice) => ({
      id: voice.preset_id || voice.id || voice.speaker,
      name: voice.label || voice.name || voice.speaker,
      speaker: voice.speaker,
      instruct: "",
      export: {
        speed: 1,
        pause_ms: 180,
        format: "m4a",
        normalize_loudness: false,
      },
      builtin: true,
      confirmed: 1,
      voice,
      local: voice.local === true,
      ready: voice.ready !== false,
    }));
}
function Icon({ name = "book", size = 20 }: { name?: string; size?: number }) {
  const paths: Record<string, React.ReactNode> = {
    book: (
      <>
        <path d="M12 6C8 3 4 4 3 5v14c3-1 6-1 9 1 3-2 6-2 9-1V5c-3-1-6-1-9 1Z" />
        <path d="M12 6v14" />
      </>
    ),
    wave: (
      <>
        <path d="M4 10v4m4-8v12m4-15v18m4-15v12m4-8v4" />
      </>
    ),
    play: <path d="m9 5 11 7-11 7Z" />,
    plus: <path d="M12 5v14M5 12h14" />,
    search: (
      <>
        <circle cx="10" cy="10" r="6" />
        <path d="m15 15 5 5" />
      </>
    ),
    download: (
      <>
        <path d="M12 3v12m-5-5 5 5 5-5M4 17v4h16v-4" />
      </>
    ),
    arrow: <path d="M4 12h16m-6-6 6 6-6 6" />,
    settings: (
      <>
        <path d="M4 7h16M4 17h16" />
        <circle cx="9" cy="7" r="2" />
        <circle cx="15" cy="17" r="2" />
      </>
    ),
  };
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.5"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      {paths[name] || paths.book}
    </svg>
  );
}

function MiniMaxVoiceDesignPanel() {
  const [apiKey, setApiKey] = useState("");
  const [endpoint, setEndpoint] = useState("https://api.minimax.io");
  const [prompt, setPrompt] = useState(
    "沉稳的成年男声，低沉有磁性，语速中等，吐字清晰，适合长篇小说旁白，自然停顿，不要夸张表演",
  );
  const [previewText, setPreviewText] = useState(
    "夜色压过城墙，远处的钟声响了三下。谁也没有想到，故事会从这一刻开始改变。",
  );
  const [speechText, setSpeechText] = useState("");
  const [customVoiceId, setCustomVoiceId] = useState("");
  const [voiceId, setVoiceId] = useState("");
  const [model, setModel] = useState("speech-2.8-hd");
  const [generationSpeed, setGenerationSpeed] = useState(1);
  const [generationPitch, setGenerationPitch] = useState(0);
  const [audioUrl, setAudioUrl] = useState("");
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  const [playbackRate, setPlaybackRate] = useState(1);
  const [playbackVolume, setPlaybackVolume] = useState(1);
  const audio = useRef<HTMLAudioElement>(null);

  useEffect(() => {
    if (audio.current) {
      audio.current.playbackRate = playbackRate;
      audio.current.volume = playbackVolume;
    }
  }, [playbackRate, playbackVolume, audioUrl]);

  async function designVoice() {
    setBusy(true);
    setMessage("");
    try {
      const result = await api("/api/v1/minimax/voice-design", {
        api_key: apiKey,
        endpoint,
        prompt,
        preview_text: previewText,
        voice_id: customVoiceId,
      });
      setVoiceId(result.voice_id);
      setSpeechText(previewText);
      setAudioUrl(`data:${result.mime_type || "audio/mpeg"};base64,${result.audio_base64}`);
      setMessage("音色已生成，可以试听。通过一次 T2A 朗读后，MiniMax 才会长期保留这个音色。");
    } catch (e) {
      setMessage((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function synthesizeVoice() {
    setBusy(true);
    setMessage("");
    try {
      const result = await api("/api/v1/minimax/t2a", {
        api_key: apiKey,
        endpoint,
        voice_id: voiceId,
        text: speechText,
        model,
        speed: generationSpeed,
        pitch: generationPitch,
        volume: 1,
      });
      setAudioUrl(`data:${result.mime_type || "audio/mpeg"};base64,${result.audio_base64}`);
      setMessage("朗读音频已生成。下面的语速和音量只影响当前试听，也可以下载当前音频。");
    } catch (e) {
      setMessage((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="voice-design">
      <div className="voice-design-intro">
        <p className="eyebrow">MINIMAX / VOICE DESIGN</p>
        <h2>设计一个原创声音</h2>
        <p>用文字描述音色，先试听，再让它朗读一段正式文本。API Key 只从本地工作台转发，不会写入项目文件。</p>
      </div>
      <div className="voice-design-grid">
        <div className="voice-design-form">
          <label className="design-field">
            MiniMax API Key
            <input type="password" value={apiKey} onChange={(e) => setApiKey(e.target.value)} placeholder="粘贴 Bearer API Key" />
          </label>
          <label className="design-field">
            接口地址
            <input value={endpoint} onChange={(e) => setEndpoint(e.target.value)} placeholder="https://api.minimax.io" />
          </label>
          <label className="design-field">
            音色描述
            <textarea rows={4} value={prompt} onChange={(e) => setPrompt(e.target.value)} placeholder="年龄、音质、情绪、节奏、使用场景" />
          </label>
          <label className="design-field">
            试听文本 <small>{previewText.length}/500</small>
            <textarea rows={4} value={previewText} maxLength={500} onChange={(e) => setPreviewText(e.target.value)} placeholder="这段文字会直接生成试听音频" />
          </label>
          <label className="design-field">
            自定义 voice_id <small>可选</small>
            <input value={customVoiceId} onChange={(e) => setCustomVoiceId(e.target.value)} placeholder="留空则自动生成" />
          </label>
          <button className="primary design-submit" disabled={busy || !apiKey || !prompt || !previewText} onClick={designVoice}>
            {busy ? "正在请求 MiniMax…" : "设计音色并试听"}
          </button>
        </div>
        <div className="voice-design-result">
          {!voiceId ? (
            <div className="design-empty"><Icon name="wave" size={32} /><b>还没有音色</b><span>完成左侧描述后，这里会出现试听播放器。</span></div>
          ) : (
            <>
              <div className="design-result-head">
                <div><p className="eyebrow">GENERATED VOICE</p><h3>音色已生成</h3><code>{voiceId}</code></div>
                <span className="voice-status">MiniMax</span>
              </div>
              {audioUrl && <audio ref={audio} controls src={audioUrl} onLoadedMetadata={(e) => { e.currentTarget.playbackRate = playbackRate; e.currentTarget.volume = playbackVolume; }} />}
              <label className="design-field">
                继续朗读的文本 <small>{speechText.length}/10000</small>
                <textarea rows={6} value={speechText} maxLength={10000} onChange={(e) => setSpeechText(e.target.value)} placeholder="输入要让这个声音朗读的内容" />
              </label>
              <div className="design-options">
                <label className="design-field">模型<select value={model} onChange={(e) => setModel(e.target.value)}><option value="speech-2.8-hd">Speech 2.8 HD</option><option value="speech-2.8-turbo">Speech 2.8 Turbo</option></select></label>
                <label className="design-field">生成语速 <b>{generationSpeed.toFixed(1)}×</b><input type="range" min="0.5" max="2" step="0.1" value={generationSpeed} onChange={(e) => setGenerationSpeed(Number(e.target.value))} /></label>
                <label className="design-field">生成音调 <b>{generationPitch > 0 ? `+${generationPitch}` : generationPitch}</b><input type="range" min="-12" max="12" step="1" value={generationPitch} onChange={(e) => setGenerationPitch(Number(e.target.value))} /></label>
              </div>
              <button className="primary design-submit" disabled={busy || !speechText} onClick={synthesizeVoice}>{busy ? "正在生成朗读…" : "用这个音色生成声音"}</button>
              <div className="design-post">
                <div className="design-post-title"><b>后处理试听</b><span>不改动源文件</span></div>
                <label>试听语速 <select value={playbackRate} onChange={(e) => setPlaybackRate(Number(e.target.value))}>{[0.75, 1, 1.15, 1.25, 1.5, 2].map((value) => <option key={value} value={value}>{value}×</option>)}</select></label>
                <label>试听音量 <input type="range" min="0" max="1" step="0.05" value={playbackVolume} onChange={(e) => setPlaybackVolume(Number(e.target.value))} /></label>
                {audioUrl && <a className="download-audio" href={audioUrl} download={`minimax-${voiceId}.mp3`}><Icon name="download" size={15} /> 下载当前音频</a>}
              </div>
            </>
          )}
          {message && <p className="design-message" role="status">{message}</p>}
        </div>
      </div>
    </div>
  );
}

function LiveSpeakingRate({job, onError}: {job: any; onError: (message: string) => void}) {
  const [rate, setRate] = useState<number | null>(null);
  const value = rate ?? job.speaking_rate_sps;
  useEffect(() => {
    if (rate === null) return;
    let active = true;
    const timer = window.setTimeout(() => {
      api(`/api/v1/jobs/${job.id}/actions`, {
        action: "set-speaking-rate", speaking_rate_sps: rate,
      }).catch((e) => {
        if (active) {
          setRate(null);
          onError(e.message);
        }
      });
    }, 60);
    return () => { active = false; window.clearTimeout(timer); };
  }, [job.id, rate, onError]);
  return (
    <label className="live-speaking-rate">
      调整后续语音
      <input type="range" min="2" max="6" step="0.1" value={value}
        onChange={(event) => setRate(Number(event.target.value))} />
      <output>{value.toFixed(2)} 音节/秒</output>
    </label>
  );
}

function App() {
  const [books, setBooks] = useState<any[]>([]),
    [book, setBook] = useState(""),
    [catalogChapters, setChapters] = useState<Chapter[]>([]),
    [catalogTotal, setTotal] = useState(0),
    [page, setPage] = useState(0),
    [search, setSearch] = useState("");
  const [resolvedChapters, setResolvedChapters] = useState<Chapter[] | null>(null);
  const chapters = resolvedChapters
    ? resolvedChapters.slice(page * 80, (page + 1) * 80)
    : catalogChapters;
  const total = resolvedChapters?.length ?? catalogTotal;
  const [selected, setSelected] = useState<string[]>([]),
    [expression, setExpression] = useState(""),
    [ambiguous, setAmbiguous] = useState<any[]>([]),
    [current, setCurrent] = useState<Chapter | null>(null);
  const previewChapterId = current?.id || selected[0] || "";
  const [passageId, setPassageId] = useState("");
  const [passagePlan, setPassagePlan] = useState<{
    key: string; items: PreviewPassage[]; speakingRate?: number | null;
  } | null>(null);
  const [useSpeakingRateControl, setUseSpeakingRateControl] = useState(true);
  const [rateSource, setRateSource] = useState("reference");
  const [manualSps, setManualSps] = useState(4);
  const [presets, setPresets] = useState<any[]>([]),
    [preset, setPreset] = useState(""),
    [voices, setVoices] = useState<any[]>([]),
    [speaker, setSpeaker] = useState(""),
    [instruction, setInstruction] = useState(""),
    [name, setName] = useState(""),
    [speed, setSpeed] = useState(1),
    [pause, setPause] = useState(180);
  const [normalizeLoudness, setNormalizeLoudness] = useState(false);
  const [referenceFile, setReferenceFile] = useState<File | null>(null),
    [referenceText, setReferenceText] = useState(""),
    [cloneReady, setCloneReady] = useState(false);
  const [referenceUpload, setReferenceUpload] = useState(false);
  const [health, setHealth] = useState<any>(null),
    [connected, setConnected] = useState(false),
    [serverEngine, setServerEngine] = useState("zonos3-mini-ggml-cuda"),
    [serverEngineChoices, setServerEngineChoices] = useState<any[]>([]),
    [selectedServerEngine, setSelectedServerEngine] = useState(""),
    [serverPresetDefaults, setServerPresetDefaults] = useState<Record<string, string>>({}),
    [localEngine, setLocalEngine] = useState(""),
    [jobs, setJobs] = useState<any[]>([]),
    [estimate, setEstimate] = useState<any>(null),
    [mode, setMode] = useState("reuse");
  const [error, setError] = useState(""),
    [notice, setNotice] = useState(""),
    [busy, setBusy] = useState(false),
    [manifest, setManifest] = useState<any>(null),
    [revision, setRevision] = useState<any>(null),
    [artifact, setArtifact] = useState(""),
    [time, setTime] = useState(0),
    [playSpeed, setPlaySpeed] = useState(1),
    [tab, setTab] = useState("text");
  const audio = useRef<HTMLAudioElement>(null);
  const chapterList = useRef<HTMLDivElement>(null);
  const bookRef = useRef("");
  const [waiting, setWaiting] = useState(!!pending());
  const [serverLibraryOpen, setServerLibraryOpen] = useState(false);
  const [serverBooks, setServerBooks] = useState<any[]>([]);
  const [serverBook, setServerBook] = useState("");
  const [serverExpression, setServerExpression] = useState("");
  const [serverLoading, setServerLoading] = useState(false);
  const [serverPulling, setServerPulling] = useState(false);
  const [serverLibraryError, setServerLibraryError] = useState("");
  const [libraryVersion, setLibraryVersion] = useState(0);
  async function openServerLibrary() {
    setServerLibraryOpen(true);
    setServerLoading(true);
    setServerLibraryError("");
    try {
      const result = await api("/api/v1/server-library/books");
      setServerBooks(result.items);
      setServerBook((id) => result.items.some((item:any) => item.id === id) ? id : result.items[0]?.id || "");
    } catch (e) { setServerLibraryError((e as Error).message); }
    finally { setServerLoading(false); }
  }
  async function pullServerBook() {
    setServerPulling(true);
    setServerLibraryError("");
    try {
      const result = await api("/api/v1/server-library/pull", { book_id: serverBook, expression: serverExpression });
      const local = await api("/api/v1/books");
      setBooks(local.items);
      bookRef.current = result.book_id;
      setBook(result.book_id);
      setLibraryVersion((version) => version + 1);
      setSelected([]); setCurrent(null); setArtifact(""); setPage(0); setSearch(""); setExpression(""); setAmbiguous([]); setResolvedChapters(null);
      setServerLibraryOpen(false);
      setNotice(`已拉取《${result.title}》的 ${result.imported} 个章节，可在本地选择章节试听。`);
    } catch (e) { setServerLibraryError((e as Error).message); }
    finally { setServerPulling(false); }
  }
  async function run(work: () => Promise<void>) {
    setBusy(true);
    setError("");
    try {
      await work();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
      setWaiting(!!pending());
    }
  }
  const explicitPreset = useRef("");
  function choosePreset(id: string) {
    explicitPreset.current = id;
    setPreset(id);
  }
  function applyEngineDefault(engine: string) {
    if (serverPresetDefaults[engine]) {
      setPreset((current) => current && current === explicitPreset.current ? current : serverPresetDefaults[engine]);
    }
  }
  const localTts = health?.models?.local_tts;
  const localEngineChoices = Object.values(localTts?.engines || {}) as any[];
  const activeLocalEngine =
    localEngine || localTts?.engine || localEngineChoices.find((item) => item.available)?.id || "";
  const fishPreview = !connected && activeLocalEngine === "fishaudio/s1-mini";
  const voxPreview = !connected && activeLocalEngine === "herimor/voxtream3";
  function presetReadyForCurrentEngine(item: any) {
    const engines = item?.voice?.engines;
    if (connected) return engines?.includes(selectedServerEngine || serverEngine) ?? presetIsReady(item);
    if (fishPreview || voxPreview) return engines?.includes(activeLocalEngine) === true;
    if (activeLocalEngine === "omnivoice-0.2.1-offline") {
      return engines?.includes("omnivoice") ?? (item?.omnivoice_ready === true || item?.voice?.omnivoice_ready === true);
    }
    if (activeLocalEngine === "libra-tts-0.1.1-offline") return engines?.includes("libra") === true;
    return engines?.includes("zonos3") ?? presetIsReady(item);
  }
  async function refresh() {
    let localBooks: any;
    try {
      // The local catalogue must remain usable while the optional remote
      // synthesis server is down.
      localBooks = await api("/api/v1/books");
      setBooks(localBooks.items);
      if (!bookRef.current && localBooks.items.length) {
        setBook(localBooks.items[0].id);
        bookRef.current = localBooks.items[0].id;
      }
    } catch {
      setBooks([]);
    }
    try {
      const [h, j] = await Promise.all([
        api("/api/v1/health"),
        api("/api/v1/jobs"),
      ]);
      setHealth(h);
      setCloneReady(h.models?.voice_clone_ready ?? false);
      setJobs((previous) => {
        const incoming = Array.isArray(j.items) ? j.items : [];
        const incomingIds = new Set(incoming.map((item: any) => item.id));
        // Offline jobs live only in the current launcher process.  Do not
        // carry them across a launcher restart, otherwise the reader keeps
        // selecting an artifact that no longer exists (or an old broken
        // preview from a previous process).  We only retain local jobs while
        // the launcher is proxying the remote queue.
        if (h.remote_online === false) {
          return incoming.sort(
            (a: any, b: any) => (b.created || 0) - (a.created || 0),
          );
        }
        const stillLocal = previous.filter(
          (item: any) =>
            item.id?.startsWith("local-") && !incomingIds.has(item.id),
        );
        return [...incoming, ...stillLocal].sort(
          (a: any, b: any) => (b.created || 0) - (a.created || 0),
        );
      });
      // The local launcher exposes a health payload even when SSH is down.
      // Keep the badge honest: that is a usable offline mode, not a remote
      // server connection.
      setConnected(h.remote_online !== false);
    } catch {
      setHealth(null);
      setCloneReady(false);
      setJobs([]);
      setConnected(false);
    }
  }
  useEffect(() => {
    let alive = true;
    async function poll() {
      if (!alive) return;
      await refresh();
      if (alive)
        timer = window.setTimeout(poll, document.hidden ? 10000 : 2000);
    }
    let timer = window.setTimeout(poll, 0);
    return () => {
      alive = false;
      clearTimeout(timer);
    };
  }, []);
  useEffect(() => {
    let active = true;
    async function loadVoices() {
      const [presetResult, voiceResult] = await Promise.allSettled([
        api("/api/v1/presets"),
        api("/api/v1/voices"),
      ]);
      if (!active) return;
      const p =
        presetResult.status === "fulfilled" ? presetResult.value : { items: [] };
      const v =
        voiceResult.status === "fulfilled"
          ? voiceResult.value
          : { voices: [], default_preset_id: "", voice_cloning: false };
      if (typeof v.engine === "string") setServerEngine(v.engine);
      if (v.default_preset_ids && typeof v.default_preset_ids === "object") {
        setServerPresetDefaults(v.default_preset_ids);
      } else if (v.engine && v.default_preset_id) {
        setServerPresetDefaults((current) => ({ ...current, [v.engine]: v.default_preset_id }));
      }
      const engines = Array.isArray(v.engines) ? v.engines : [];
      setServerEngineChoices(engines);
      setSelectedServerEngine((current) => {
        if (current && engines.some((item: any) => item.id === current && item.available !== false)) {
          return current;
        }
        return engines.find((item: any) => item.id === v.engine && item.available !== false)?.id
          || engines.find((item: any) => item.available !== false)?.id
          || v.engine
          || "";
      });
      const items = Array.isArray(p.items) ? p.items.slice() : [];
      for (const fallback of presetsFromVoices(v.voices || [])) {
        if (!items.some((item: any) => item.id === fallback.id)) {
          items.push(fallback);
        }
      }
      if (!items.length && !v.voices?.length) return;
      setPresets(items);
      setVoices(Array.isArray(v.voices) ? v.voices : []);
      setCloneReady(v.voice_cloning === true);
      setReferenceUpload(v.reference_upload === true);
      setPreset((current) => {
        if (current === explicitPreset.current && items.some((item: any) => item.id === current && presetReadyForCurrentEngine(item))) {
          return current;
        }
        const engine = connected ? selectedServerEngine || v.engine : activeLocalEngine;
        const preferred = v.default_preset_ids?.[engine] || v.default_preset_id;
        if (preferred && items.some((item: any) => item.id === preferred && presetReadyForCurrentEngine(item))) {
          return preferred;
        }
        return items.find(presetReadyForCurrentEngine)?.id || "";
      });
    }
    loadVoices().catch(() => {});
    return () => {
      active = false;
    };
  }, [connected, activeLocalEngine, selectedServerEngine]);
  useEffect(() => {
    if (connected || !localTts?.engines) return;
    const choices = Object.values(localTts.engines) as any[];
    if (!choices.some((item) => item.id === localEngine && item.available)) {
      setLocalEngine(localTts.engine || choices.find((item) => item.available)?.id || "");
    }
  }, [connected, localTts?.engine, localTts?.engines, localEngine]);
  const completedKey = jobs
    .map((j) => j.chapters.map((c: any) => c.artifact_id || "").join())
    .join();
  useEffect(() => {
    if (!book || resolvedChapters !== null) return;
    let active = true;
    const timer = setTimeout(() => {
      api(
        `/api/v1/books/${book}/chapters?offset=${page * 80}&limit=80&q=${encodeURIComponent(search)}`,
      )
        .then((v) => {
          if (active) {
            setChapters(v.items);
            setTotal(v.total);
            setCurrent((c) =>
              c ? v.items.find((x: Chapter) => x.id === c.id) || c : null,
            );
          }
        })
        .catch((e) => setError(e.message));
    }, 180);
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [book, page, search, completedKey, resolvedChapters, libraryVersion]);
  useEffect(() => {
    if (chapterList.current) chapterList.current.scrollTop = 0;
  }, [book, page, search, resolvedChapters]);
  useEffect(() => {
    const p = presets.find((p) => p.id === preset);
    if (p) {
      setSpeaker(p.speaker);
      setInstruction(p.instruct);
      setName(p.name);
      setSpeed(p.export.speed);
      setPause(p.export.pause_ms);
      setNormalizeLoudness(p.export.normalize_loudness ?? false);
    }
  }, [preset, presets]);
  useEffect(() => {
    let active = true;
    setManifest(null);
    setTime(0);
    async function load() {
      if (artifact) {
        const m = await api(`/api/v1/artifacts/${artifact}/manifest`);
        const r = await api(`/api/v1/revisions/${m.source_revision}`);
        if (active) {
          setManifest(m);
          setRevision({ ...r, chapter_id: m.chapter_id });
        }
      } else if (current) {
        const r = await api(`/api/v1/revisions/${current.current_revision}`);
        if (active) setRevision({ ...r, chapter_id: current.id });
      } else if (active) setRevision(null);
    }
    load().catch((e) => {
      if (active) {
        if ((e as { status?: number }).status === 404) setArtifact("");
        setError(e.message);
      }
    });
    return () => {
      active = false;
    };
  }, [artifact, current?.current_revision]);
  const supportsSps = voxPreview && localTts?.engines?.[activeLocalEngine]?.supports_sps;
  const hasTranscript = presets.find((item) => item.id === preset)?.voice?.transcript_available;
  const useManualRate = supportsSps && (rateSource === "manual" || !hasTranscript);
  const previewSpeed = voxPreview
    ? {
        speed: useSpeakingRateControl && !useManualRate ? speed : 1,
        use_speaking_rate_control: useSpeakingRateControl,
        ...(useSpeakingRateControl && useManualRate ? {speaking_rate_sps: manualSps} : {}),
      }
    : { speed };
  const passageRequest = !connected && book && previewChapterId && preset && activeLocalEngine
    ? JSON.stringify({book_id: book, chapter_id: previewChapterId, local_engine: activeLocalEngine,
        voice_preset_version_id: preset, export: previewSpeed, revision_id: current?.current_revision})
    : "";
  useEffect(() => {
    if (!passageRequest) return;
    let active = true;
    const timer = window.setTimeout(() => {
      api("/api/v1/local-preview-passages", JSON.parse(passageRequest))
        .then(({items, speaking_rate_sps}) => {
          if (active) setPassagePlan({key: passageRequest, items, speakingRate: speaking_rate_sps});
        })
        .catch((e) => { if (active) setError(e.message); });
    }, 120);
    return () => { active = false; window.clearTimeout(timer); };
  }, [passageRequest]);
  const passages = passagePlan?.key === passageRequest ? passagePlan.items : null;
  const targetRate = passagePlan?.key === passageRequest ? passagePlan.speakingRate : null;
  const passage = passages?.find((part) => part.id === passageId) || passages?.[0];
  const isClone = speaker.startsWith("clone:");
  const currentVoice = voices.find((v) => v.speaker === speaker);
  const voxReferenceRate = voxPreview && hasTranscript && !useManualRate;
  const builtinPresets = presets.filter((p) => p.builtin);
  const savedPresets = presets.filter((p) => !p.builtin);
  const dirty =
    !!presets.find((p) => p.id === preset) &&
    (speaker !== presets.find((p) => p.id === preset)?.speaker ||
      instruction !== presets.find((p) => p.id === preset)?.instruct);
  const payload = {
    book_id: book,
    chapter_ids: selected,
    voice_preset_version_id: preset,
    ...(connected && selectedServerEngine ? { engine: selectedServerEngine } : {}),
    export: {
      speed, pause_ms: pause, format: "m4a",
      normalize_loudness: normalizeLoudness,
    },
    mode,
  };
  useEffect(() => {
    setEstimate(null);
    if (!book || !selected.length || dirty) return;
    const timer = setTimeout(
      () =>
        api("/api/v1/jobs/estimate", payload)
          .then(setEstimate)
          .catch(() => {}),
      300,
    );
    return () => clearTimeout(timer);
  }, [book, selected.join(), preset, selectedServerEngine, speed, pause, normalizeLoudness, mode, dirty]);
  const gpu = health?.workers?.gpu;
  const localOfflineReady =
    !connected && localTts?.engines?.[activeLocalEngine]?.available === true;
  const previewReady = connected || localOfflineReady;
  const activeCue = manifest?.cues.find(
    (c: any) => time * 1000 >= c.start_ms && time * 1000 < c.end_ms,
  );
  const activeSentence = activeCue?.sentence_index;
  const artifacts = chapterArtifacts(current, jobs);
  const artifactIsAvailable = artifacts.some((item) => item.id === artifact);
  useEffect(() => {
    if (artifact && !artifactIsAvailable) setArtifact("");
  }, [artifact, artifactIsAvailable]);
  useEffect(() => {
    if (!current || artifact) return;
    const available = chapterArtifacts(current, jobs);
    const next = available.find((item) => item.complete) || available[0];
    if (next) setArtifact(next.id);
  }, [current?.id, current?.current_revision, jobs, artifact]);
  function openChapter(c: Chapter) {
    setCurrent(c);
    const available = chapterArtifacts(c, jobs);
    setArtifact(available.find((a) => a.complete)?.id || available[0]?.id || "");
    setTab("text");
  }
  function toggle(id: string) {
    setSelected((old) =>
      old.includes(id) ? old.filter((x) => x !== id) : [...old, id],
    );
  }
  async function savePreset() {
    const v = await api("/api/v1/presets", {
      name: name || "自定义旁白",
      speaker,
      instruct: instruction,
      export: {
        speed, pause_ms: pause, format: "m4a",
        normalize_loudness: normalizeLoudness,
      },
    });
    const p = await api("/api/v1/presets");
    setPresets(p.items);
    choosePreset(v.id);
    setNotice("已保存为新的预设版本");
  }
  async function uploadVoiceClone() {
    if (!referenceFile) throw Error("请选择一个参考音频文件");
    if (!referenceUpload) {
      throw Error("本机 ZONOS3 音色编码器尚未就绪，暂时不能处理 MP3");
    }
    const result = await uploadReference(
      referenceFile,
      referenceText,
    );
    const p = await api("/api/v1/presets");
    setPresets(p.items);
    choosePreset(result.id);
    setNotice(result.message);
  }
  async function submit(preview = false) {
    if (dirty) throw Error("请先保存修改后的声音为新预设");
    const chosen = preview ? [previewChapterId].filter(Boolean) : selected;
    if (!chosen.length) throw Error("请先选择章节");
    const request = {
      ...payload,
      chapter_ids: chosen,
      ...(preview && localOfflineReady
        ? { local_only: true, local_engine: activeLocalEngine,
            export: { ...payload.export, ...previewSpeed },
            ...(passage ? { preview_passage_id: passage.id } : {}) }
        : {}),
    };
    const v = await mutate(preview ? "/api/v1/previews" : "/api/v1/jobs", request);
    const label = preview && localOfflineReady && passage
      ? previewLabel(passage.number)
      : preview ? "试听" : "合成";
    setNotice(`已提交${label} · ${v.id.slice(0, 8)}`);
    await refresh();
  }
  async function control(j: any, action: string) {
    if (action === "retry-failed")
      await mutate(`/api/v1/jobs/${j.id}/actions`, { action });
    else await api(`/api/v1/jobs/${j.id}/actions`, { action });
    await refresh();
  }
  async function bundle() {
    const selection = await api("/api/v1/chapter-selections/resolve", {
      book_id: book,
      chapter_ids: selected,
    });
    const ids: string[] = [];
    for (const c of selection.chapters) {
      const available = chapterArtifacts(c, jobs);
      const chosen =
        c.id === current?.id && artifact
          ? available.find((a: any) => a.id === artifact && a.complete)?.id
          : available.find((a: any) => a.complete)?.id;
      if (!chosen)
        throw Error(`${c.title} 尚无选中的完整成品，请先合成或切换到完整章节版本`);
      ids.push(chosen);
    }
    await mutate("/api/v1/download-bundles", { artifact_ids: ids });
    setNotice("听书包已排队，下载 ZIP 后可在 Android「听书 → 导入听书包」中离线播放");
    await refresh();
  }
  async function bundleJob(job: any) {
    const ids = completeArtifactIds(job);
    if (!ids.length) throw Error("这项任务还没有可打包的完整章节");
    await mutate("/api/v1/download-bundles", { artifact_ids: ids });
    setNotice(`已为 ${ids.length} 章生成 App 导入包；完成后在下方下载 ZIP`);
    await refresh();
  }
  function seek(sentence: number) {
    const cue = manifest?.cues.find((c: any) => c.sentence_index === sentence);
    if (cue) playAt(cue.start_ms);
  }
  function playAt(ms: number) {
    if (audio.current) {
      audio.current.currentTime = ms / 1000;
      void audio.current.play().catch(() => {});
    }
  }
  function textView() {
    if (!revision || revision.chapter_id !== current?.id) return null;
    if (manifest?.preview_segment_number) {
      const source = revision.canonical_text;
      let end = 0;
      const spans = manifest.cues.filter((cue: any) => cue.kind === "body").map((cue: any) => {
        const before = source.slice(end, cue.start_utf16);
        end = cue.end_utf16;
        return <React.Fragment key={cue.start_utf16}>
          {before}
          <span className={`seekable ${activeCue === cue ? "spoken" : ""}`}
            onClick={() => playAt(cue.start_ms)}>{source.slice(cue.start_utf16, end)}</span>
        </React.Fragment>;
      });
      return <>{spans}{source.slice(end)}</>;
    }
    const sentences = new Map<number, { start: number; end: number }>();
    revision.segments.forEach((s: any) =>
      sentences.set(s.sentence_index, {
        start: s.sentence_start_utf16,
        end: s.sentence_end_utf16,
      }),
    );
    return [...sentences.entries()].map(([i, r]) => (
      <span
        key={i}
        onClick={() => seek(i)}
        className={`${activeSentence === i ? "spoken" : ""} ${manifest ? "seekable" : ""}`}
      >
        {revision.canonical_text.slice(r.start, r.end)}
      </span>
    ));
  }

  return (
    <div className="app-shell">
      <header>
        <a className="brand" href="/" aria-label="山页语音工作台">
          <span className="brand-mark">
            <Icon name="book" size={23} />
          </span>
          <b>山页</b>
          <span className="brand-divider" /> <span>语音工作台</span>
        </a>
        <div className="header-right">
          <span className={`connection ${connected ? "online" : ""}`}>
            <i />
            {connected
              ? "服务器已连接"
              : health?.models?.local_tts?.available
                ? "本地离线合成"
                : "本地模式 · 等待服务器"}
          </span>
          <span className="header-note">让好故事，有一个好声音</span>
        </div>
      </header>
      <section className="intro">
        <div>
          <p className="eyebrow">SHANYE / AUDIO STUDIO</p>
          <h1>
            让文字，慢慢有声<span>。</span>
          </h1>
          <p className="intro-sub">
            从一句试听，到一整本故事。声音、节奏，由你来定。
          </p>
        </div>
        <div className="engine-badge">
          <Icon name="wave" size={30} />
          <div>
            <b>{connected
              ? (selectedServerEngine || serverEngine) === "omnivoice-0.2.1-cuda" ? "OmniVoice" : "ZONOS3-Mini"
              : (localTts?.engines?.[activeLocalEngine]?.label || "本地引擎")}</b>
            <small>
              {localOfflineReady
                ? `本地 ${localTts?.engines?.[activeLocalEngine]?.device || "离线"} 模型已就绪`
                : gpu?.alive
                ? gpu.model === "ready"
                  ? "模型已就绪"
                  : gpu.model === "loading"
                    ? "正在加载模型"
                    : gpu.state === "external-gpu-owner"
                      ? "GPU 被其他执行器占用"
                      : "等待合成任务"
                : "GPU worker 未连接"}{" "}
              · 参考音色
            </small>
          </div>
        </div>
      </section>
      {(error || notice || waiting) && (
        <div className={`message ${error ? "error" : ""}`} role="status">
          <span>
            {error || notice || "有一笔提交尚未确认，核对后可继续操作。"}
          </span>
          {waiting && (
            <button
              onClick={() =>
                run(async () => {
                  const p = pending();
                  if (p) {
                    await mutate(p.path, p.body);
                    setNotice("提交状态已核对");
                    await refresh();
                  }
                })
              }
            >
              核对提交
            </button>
          )}
          <button
            className="dismiss"
            onClick={() => {
              setError("");
              setNotice("");
            }}
            aria-label="关闭提示"
          >
            ×
          </button>
        </div>
      )}
      <main className="workspace">
        <aside className="catalog panel">
          <div className="panel-heading">
            <span>
              <Icon name="book" /> 书库
            </span>
            <small>{books.length.toString().padStart(2, "0")} 本</small>
          </div>
          <button className="server-library-button" onClick={openServerLibrary}>
            <Icon name="download" size={15} /> 从服务器拉取
          </button>
          {serverLibraryOpen && (
            <section className="server-library-import" aria-label="从服务器拉取书籍">
              <div className="server-library-title"><b>选择服务器已有原文</b><button aria-label="关闭服务器书库" disabled={serverPulling} onClick={() => setServerLibraryOpen(false)}>×</button></div>
              <p>可拉取服务器已保存的章节。测试时可以只填需要的章号。</p>
              {serverLoading ? <p role="status">正在读取服务器书库…</p> : <>
                <label>服务器书籍<select value={serverBook} disabled={serverPulling} onChange={(e) => {setServerBook(e.target.value);setServerExpression("");}}>
                  <option value="">请选择书籍</option>
                  {serverBooks.map((item) => <option key={item.id} value={item.id}>{item.title} · 已有 {item.chapters} 章</option>)}
                </select></label>
                {!serverBooks.length && <p>服务器还没有保存可拉取的原文。</p>}
                <label>章号 / 范围<input value={serverExpression} disabled={serverPulling} onChange={(e) => setServerExpression(e.target.value)} placeholder="留空拉取已有章节，如 984,986-988" /></label>
                <button className="pull-book" disabled={!serverBook || serverPulling} onClick={pullServerBook}>{serverPulling ? "正在拉取并校验原文…" : "拉到本地书库"}</button>
              </>}
              {serverLibraryError && <p className="server-library-error" role="alert">{serverLibraryError}</p>}
            </section>
          )}
          <select
            aria-label="选择书籍"
            value={book}
            onChange={(e) => {
              bookRef.current = e.target.value;
              setBook(e.target.value);
              setSelected([]);
              setCurrent(null);
              setArtifact("");
              setPage(0);
              setSearch("");
              setExpression("");
              setAmbiguous([]);
              setResolvedChapters(null);
            }}
          >
            <option value="">选择一本书</option>
            {books.map((b) => (
              <option key={b.id} value={b.id}>
                {b.title}
              </option>
            ))}
          </select>
          <div className="search">
            <Icon name="search" size={16} />
            <input
              placeholder="搜索章节或标题"
              value={search}
              onChange={(e) => {
                setSearch(e.target.value);
                setPage(0);
                setResolvedChapters(null);
                setAmbiguous([]);
              }}
              aria-label="搜索章节"
            />
          </div>
          <div className="range-input">
            <input
              placeholder="章号，如 914,916-919"
              value={expression}
              onChange={(e) => setExpression(e.target.value)}
              aria-label="章节范围"
            />
            <button
              disabled={!book || busy}
              onClick={() =>
                run(async () => {
                  const r = await api("/api/v1/chapter-selections/resolve", {
                    book_id: book,
                    expression,
                  });
                  // Ambiguous chapter numbers remain unselected, but their
                  // candidates still belong in the matching catalogue.
                  const matches = r.ambiguous.length
                    ? (await api("/api/v1/chapter-selections/resolve", {
                        book_id: book,
                        chapter_ids: [
                          ...new Set([
                            ...r.chapter_ids,
                            ...r.ambiguous.flatMap((a: any) =>
                              a.candidates.map((c: any) => c.id),
                            ),
                          ]),
                        ],
                      })).chapters
                    : r.chapters;
                  if (bookRef.current !== book) return;
                  setSelected(r.chapter_ids);
                  setAmbiguous(r.ambiguous);
                  setResolvedChapters(
                    matches.map((c: any, index: number) => ({
                      ...c,
                      characters: c.characters ?? c.canonical_text?.length ?? 0,
                      segments: Array.isArray(c.segments)
                        ? c.segments.length
                        : c.segments ?? 0,
                      same_number_order:
                        c.same_number_order ??
                        1 + matches.slice(0, index).filter(
                          (p: any) => p.chapter_number === c.chapter_number,
                        ).length,
                      artifacts: c.artifacts || [],
                    })),
                  );
                  setPage(0);
                  setSearch("");
                })
              }
            >
              解析
            </button>
          </div>
          {resolvedChapters !== null && (
            <div className="catalog-filter">
              <span>匹配 {total} 章</span>
              <button
                onClick={() => {
                  setResolvedChapters(null);
                  setExpression("");
                  setAmbiguous([]);
                  setPage(0);
                }}
              >
                显示全部
              </button>
            </div>
          )}
          {!!ambiguous.length && (
            <div className="ambiguities">
              同号章节，请选择：
              {ambiguous
                .flatMap((a) => a.candidates)
                .map((c: any) => (
                  <label key={c.id}>
                    <input
                      type="checkbox"
                      checked={selected.includes(c.id)}
                      onChange={() => toggle(c.id)}
                    />
                    {c.title} · 顺序 {c.chapter_index + 1}
                  </label>
                ))}
            </div>
          )}
          <div className="chapter-meta">
            <label>
              <input
                type="checkbox"
                checked={
                  !!chapters.length &&
                  chapters.every((c) => selected.includes(c.id))
                }
                onChange={(e) =>
                  setSelected((old) =>
                    e.target.checked
                      ? [...new Set([...old, ...chapters.map((c) => c.id)])]
                      : old.filter((id) => !chapters.some((c) => c.id === id)),
                  )
                }
              />{" "}
              本页全选
            </label>
            <small>{total} 章</small>
          </div>
          <div className="chapter-list" ref={chapterList}>
            {chapters.map((c) => (
              <div
                className={`chapter ${current?.id === c.id ? "current" : ""}`}
                key={c.id}
              >
                <input
                  type="checkbox"
                  aria-label={`选择 ${c.title}`}
                  checked={selected.includes(c.id)}
                  onChange={() => toggle(c.id)}
                />
                <button onClick={() => openChapter(c)}>
                  <b>{c.title}</b>
                  <small>
                    {c.characters.toLocaleString()} 字
                    {localOfflineReady
                      ? (c.id === previewChapterId && passages?.length ? ` · ${passages.length} 段试听` : "")
                      : ` · ${c.segments} 段`}
                    {c.same_number_order > 1
                      ? ` · 同号 ${c.same_number_order}`
                      : ""}
                  </small>
                </button>
                <span
                  className={`chapter-dot ${chapterArtifacts(c, jobs).some((a) => a.complete) ? "ready" : ""}`}
                  title={chapterArtifacts(c, jobs).length ? "有音频版本" : "待合成"}
                />
              </div>
            ))}
            {!chapters.length && (
              <div className="small-empty">
                <Icon size={30} />
                <p>{book ? "没有匹配章节" : "书库还空着"}</p>
                <small>
                  {book ? "试试其他章号或标题" : "导入一本书，开始制作有声故事"}
                </small>
              </div>
            )}
          </div>
          <div className="catalog-footer">
            <span>
              已选择 <b>{selected.length}</b> 章
            </span>
            <div>
              <button disabled={!page} onClick={() => setPage((p) => p - 1)}>
                ‹
              </button>
              <small>{page + 1}</small>
              <button
                disabled={(page + 1) * 80 >= total}
                onClick={() => setPage((p) => p + 1)}
              >
                ›
              </button>
            </div>
          </div>
        </aside>
        <section className="reader panel">
          <div className="reader-toolbar">
            <div className="tabs">
              <button
                className={tab === "text" ? "active" : ""}
                onClick={() => setTab("text")}
              >
                原文与试听
              </button>
              <button
                className={tab === "versions" ? "active" : ""}
                onClick={() => setTab("versions")}
              >
                音频版本 <small>{artifacts.length}</small>
              </button>
              <button
                className={tab === "voice-design" ? "active" : ""}
                onClick={() => setTab("voice-design")}
              >
                MiniMax 音色设计
              </button>
            </div>
            <span className="tiny-label">
              {tab === "voice-design"
                ? "Voice Design · T2A · 本地试听"
                : manifest
                ? manifest.complete
                  ? "完整章节"
                  : previewLabel(manifest.preview_segment_number)
                : "UTF-16 原文同步"}
            </span>
          </div>
          {tab === "voice-design" ? (
            <MiniMaxVoiceDesignPanel />
          ) : current ? (
            <>
              <div className="reader-body">
                {tab === "text" ? (
                  <>
                    <p className="eyebrow">
                      CHAPTER{" "}
                      {current.chapter_number.toString().padStart(3, "0")}
                    </p>
                    <h2>{current.title}</h2>
                    <p className="reading-info">
                      {manifest
                        ? `当前版本 ${artifact.slice(0, 8)} · ${presets.find((p) => p.speaker === manifest.profile?.speaker)?.name || "旁白"} · 成品 ${manifest.speed}×`
                        : localOfflineReady ? "选择音色和试听段落。" : "选择音色后，先听听这一章的开头。"}
                    </p>
                    <div className="novel-text">{textView()}</div>
                  </>
                ) : (
                  <div className="versions">
                    <h2>声音的不同版本</h2>
                    {artifacts.length ? (
                      artifacts.map((a) => (
                        <button
                          key={a.id}
                          className={artifact === a.id ? "chosen" : ""}
                          onClick={() => {
                            setArtifact(a.id);
                            setTab("text");
                          }}
                        >
                          <Icon name="wave" />
                          <span>
                            {a.complete ? "完整章节" : a.preview_segment_number ? previewLabel(a.preview_segment_number) : "试听片段"}
                            <small>
                              {a.rateLabel || a.id.slice(0, 12)}
                              {a.duration_ms
                                ? ` · ${seconds(a.duration_ms)}`
                                : ""}
                            </small>
                          </span>
                          <Icon name="play" size={16} />
                        </button>
                      ))
                    ) : (
                      <p>还没有音频版本，先生成一段试听吧。</p>
                    )}
                  </div>
                )}
              </div>
              <div className="player">
                {artifact ? (
                  <>
                    <audio
                      ref={audio}
                      key={artifact}
                      controls
                      src={`/api/v1/artifacts/${artifact}/audio`}
                      onTimeUpdate={(e) => setTime(e.currentTarget.currentTime)}
                      onLoadedMetadata={(e) => {
                        e.currentTarget.playbackRate = playSpeed;
                      }}
                    />
                    <div className="player-details">
                      <label>
                        播放{" "}
                        <select
                          aria-label="播放器倍速"
                          value={playSpeed}
                          onChange={(e) => {
                            const v = Number(e.target.value);
                            setPlaySpeed(v);
                            if (audio.current) audio.current.playbackRate = v;
                          }}
                        >
                          {[0.75, 1, 1.15, 1.25, 1.5, 2].map((n) => (
                            <option key={n} value={n}>
                              {n}×
                            </option>
                          ))}
                        </select>
                      </label>
                      <span>
                        {manifest ? seconds(manifest.duration_ms) : "加载中"} ·
                        点击原句定位
                      </span>
                      <a
                        href={`/api/v1/artifacts/${artifact}/manifest`}
                        download
                      >
                        时间索引
                      </a>
                      <a
                        href={`/api/v1/artifacts/${artifact}/audio?download=true`}
                        download
                      >
                        <Icon name="download" size={15} /> M4A
                      </a>
                    </div>
                  </>
                ) : (
                  <div className="player-placeholder">
                    <Icon name="wave" />
                    <span>试听就绪后，在这里听见故事</span>
                  </div>
                )}
              </div>
            </>
          ) : (
            <div className="reader-empty">
              <div className="book-art">
                <div className="book-spine" />
                <span>
                  山<br />页
                </span>
                <div className="book-lines" />
              </div>
              <p className="eyebrow">A STORY, WAITING TO BE HEARD</p>
              <h2>{books.length ? "挑一章，听见故事" : "故事，从这里开声"}</h2>
              <p>
                {books.length
                  ? "在左侧选择章节，再为文字挑一个声音。"
                  : "本地书库暂无内容，从服务器拉取已有原文后就能测试语音合成。"}
              </p>
              {!books.length && (
                <button className="empty-pull-book" onClick={openServerLibrary}>从服务器拉一本书 <Icon name="arrow" size={15} /></button>
              )}
            </div>
          )}
        </section>
        <aside className="settings panel">
          {tab === "voice-design" ? (
            <div className="design-side">
              <div className="panel-heading"><span><Icon name="wave" /> MiniMax</span><small>02</small></div>
              <h3>先设计，再合成</h3>
              <p>音色设计返回一个可复用的 voice_id。先试听，再用 Speech 2.8 生成正式朗读。</p>
              <p>试听语速和音量只作用于当前播放器。生成语速和音调会随 T2A 请求发送给 MiniMax。</p>
              <div className="design-side-rule" />
              <small>preview_text 最多 500 个字符<br />朗读文本最多 10000 个字符</small>
            </div>
          ) : (
          <>
          <div className="panel-heading">
            <span>
              <Icon name="settings" /> 声音设置
            </span>
            <small>01</small>
          </div>
          {!connected && localEngineChoices.length > 0 && (
            <label className="field-label">
              离线试听引擎
              <select
                aria-label="离线试听引擎"
                value={activeLocalEngine}
                onChange={(e) => {
                  applyEngineDefault(e.target.value);
                  setLocalEngine(e.target.value);
                }}
              >
                {localEngineChoices.map((engine) => (
                  <option key={engine.id} value={engine.id} disabled={!engine.available}>
                    {engine.label}{engine.available ? ` · ${engine.device}`
                      : engine.missing?.length ? ` · 缺少${engine.missing.join("、")}` : " · 未就绪"}
                  </option>
                ))}
              </select>
            </label>
          )}
          {connected && serverEngineChoices.length > 0 && (
            <label className="field-label">
              本次合成引擎
              <select
                aria-label="本次合成引擎"
                value={selectedServerEngine || serverEngine}
                onChange={(e) => {
                  const next = e.target.value;
                  applyEngineDefault(next);
                  setSelectedServerEngine(next);
                }}
              >
                {serverEngineChoices.map((engine) => (
                  <option key={engine.id} value={engine.id} disabled={engine.available === false}>
                    {engine.label}{engine.available === false ? " · 未就绪" : ""}
                  </option>
                ))}
              </select>
              <small>只影响本次试听或章节合成，不改变服务器默认引擎。</small>
            </label>
          )}
          <label className="field-label">
            旁白预设{" "}
            <select
              aria-label="旁白预设"
              value={preset}
              onChange={(e) => choosePreset(e.target.value)}
            >
              {!!builtinPresets.length && (
                <optgroup label={`默认音色 · ${builtinPresets.length} 种`}>
                  {builtinPresets.map((p) => (
                    <option key={p.id} value={p.id} disabled={!presetReadyForCurrentEngine(p)}>
                      {p.name}{presetReadyForCurrentEngine(p) ? "" : " · 当前引擎不可用"}
                    </option>
                  ))}
                </optgroup>
              )}
              {!!savedPresets.length && (
                <optgroup label="已保存的预设与克隆音色">
                  {savedPresets.map((p) => (
                    <option key={p.id} value={p.id} disabled={!presetReadyForCurrentEngine(p)}>
                      {p.name}{presetReadyForCurrentEngine(p) ? "" : " · 当前引擎不可用"}
                    </option>
                  ))}
                </optgroup>
              )}
            </select>
          </label>
          <div className="voice-card">
            <div className="voice-avatar">
              <Icon name="wave" size={28} />
            </div>
            <div>
              <b>
                {isClone ? presets.find((item) => item.id === preset)?.name || "参考音色" : currentVoice?.label?.split(" · ")[0] || speaker}
              </b>
              <small>
                {voxPreview ? "使用参考录音克隆音色 · 普通话"
                  : fishPreview ? "使用参考录音和同名 .txt 逐字稿" : isClone
                  ? "跟随参考音频 · 请先试听"
                  : currentVoice?.description || "参考音色 · 请先试听"}
              </small>
            </div>
            <span>ZH</span>
          </div>
          {fishPreview && !preset && (
            <p className="helper">请在 sounds/ 中放入 3–30 秒参考录音和同名 UTF-8 逐字稿，再刷新页面。</p>
          )}
          {voxPreview && !preset && (
            <p className="helper">请在 sounds/ 中放入 3–30 秒参考录音，再刷新页面。可选配同名 UTF-8 逐字稿。</p>
          )}
          {!isClone && currentVoice && (
            <p className="helper voice-origin">
              {currentVoice.native_language}原生音色 · 当前朗读普通话
              <br />
              切换旁白预设后，可直接试听当前章节。
            </p>
          )}
          <details className="clone-box">
            <summary>
              用参考音频创建 ZONOS3 音色
            </summary>
            <p className="helper">
              选择 3–30 秒干净的单人录音，支持
              MP3/M4A/WAV/FLAC/AAC。本机先编码参考音色；离线时保存到本机，联网后可再发布到服务器。逐字稿可选。
            </p>
            <input
              aria-label="参考音频"
              type="file"
              accept="audio/*,.m4a,.wav,.mp3,.flac,.aac"
              onChange={(e) => setReferenceFile(e.target.files?.[0] || null)}
            />
            <textarea
              aria-label="参考音频逐字稿"
              rows={3}
              placeholder="参考音频逐字稿（可选，填写时请与录音一致）"
              value={referenceText}
              onChange={(e) => setReferenceText(e.target.value)}
            />
            <button
              className="clone-upload"
              disabled={busy || !referenceFile || !referenceUpload}
              onClick={() => run(uploadVoiceClone)}
            >
              {busy ? "正在准备新音色…" : "使用这段 MP3 / 录音创建音色"}
            </button>
            <small>
              {!referenceUpload
                ? "本机编码器未就绪；已有 sounds/*.codes.npy 的预置音色仍可直接选择。"
                : cloneReady
                  ? "首次编码可能需要几十秒；离线编码完成后即可直接选择章节试听。"
                  : "服务器正在准备 ZONOS3 模型；请稍后重试。"}
            </small>
          </details>
              <p className="helper">
                林川和年轻说书人来自预置参考录音克隆。成品语速可在下方调整。
              </p>
          {dirty && (
            <div className="save-preset">
              <input
                aria-label="新预设名称"
                value={name}
                onChange={(e) => setName(e.target.value)}
                placeholder="新预设名称"
              />
              <button onClick={() => run(savePreset)} disabled={busy}>
                保存为新预设
              </button>
            </div>
          )}
          <div className="setting-divider" />
          {voxPreview && (
            <label className="clone-check">
              <input
                type="checkbox"
                checked={useSpeakingRateControl}
                onChange={(e) => setUseSpeakingRateControl(e.target.checked)}
              />
              <span>启用语速控制（Use speaking rate control）</span>
            </label>
          )}
          {supportsSps && useSpeakingRateControl && (
            <label className="field-label">
              语速来源
              <select aria-label="语速来源" value={useManualRate ? "manual" : "reference"}
                onChange={(e) => setRateSource(e.target.value)}>
                <option value="reference" disabled={!hasTranscript}>
                  {hasTranscript ? "按参考录音和逐字稿估算" : "参考语速 · 缺少逐字稿"}
                </option>
                <option value="manual">手动指定音节数（SPS）</option>
              </select>
            </label>
          )}
          <div className="slider-label">
            <span>{useManualRate ? "目标语速（SPS）" : voxPreview ? "生成语速" : "成品语速"}</span>
            <b>
              {voxPreview && !useSpeakingRateControl ? "模型自动"
                : useManualRate ? <>{manualSps.toFixed(1)}<small> 音节/秒</small></>
                : <>{speed.toFixed(2).replace(/0$/, "")}<small>×</small></>}
            </b>
          </div>
          <input
            type="range"
            aria-label={useManualRate ? "目标语速（SPS）" : voxPreview ? "生成语速" : "成品语速"}
            disabled={voxPreview && !useSpeakingRateControl}
            min={useManualRate ? 2 : 0.75}
            max={useManualRate ? 6 : 1.5}
            step={useManualRate ? 0.1 : 0.05}
            value={useManualRate ? manualSps : speed}
            onChange={(e) => (useManualRate ? setManualSps : setSpeed)(Number(e.target.value))}
          />
          <div className="range-labels">
            <span>{useManualRate ? "2.0" : "0.75×"}</span>
            <span>{useManualRate ? "4.0 默认" : fishPreview || voxReferenceRate ? "1.0× 参考语速" : "1.0× 自然"}</span>
            <span>{useManualRate ? "6.0" : "1.5×"}</span>
          </div>
          {!voxPreview && <label className="pause-setting">
            <span>句间停顿</span>
            <span>
              <input
                aria-label="句间停顿毫秒"
                type="number"
                min="0"
                max="2000"
                step="10"
                value={pause}
                onChange={(e) => setPause(Number(e.target.value))}
              />{" "}
              ms
            </span>
          </label>}
          <p className="helper">
            {voxPreview
              ? !useSpeakingRateControl
                ? "由 VoXtream3 自行决定语速。"
                : <>
                    {!useManualRate && targetRate != null && <strong>目标 {targetRate.toFixed(2)} 音节/秒。 </strong>}
                    {useManualRate ? "直接设置每秒音节数，参考录音用于克隆音色。"
                      : voxReferenceRate ? "1.0× 跟随参考录音的平均语速。" : "缺少逐字稿，1.0× 按每秒 4 个音节生成。"}
                    {supportsSps && "生成时可在任务列表调整后续语速。"}
                  </>
              : fishPreview
              ? "按参考录音和逐字稿估算平均语速，合成后分段校准，保留原音高。播放器倍速单独设置。"
              : "成品倍速通过 CPU 处理，保留原音高；播放器倍速单独设置。"}
          </p>
          <label className="clone-check">
            <input
              type="checkbox"
              checked={normalizeLoudness}
              onChange={(e) => setNormalizeLoudness(e.target.checked)}
            />
            统一成品音量
          </label>
          <p className="helper">
            提升偏轻的声音，限制过大峰值。可复用已有音频重新导出；关闭则保留原音量。
          </p>
          <div className="setting-divider" />
          <label className="field-label">
            生成方式
            <select
              aria-label="生成方式"
              value={mode}
              onChange={(e) => setMode(e.target.value)}
            >
              <option value="reuse">复用已有，只合成缺失</option>
              <option value="new-version">新建版本，重新合成</option>
            </select>
          </label>
          <div className="estimate">
            <span>
              本次选择 <b>{selected.length} 章</b>
            </span>
            <span>
              可复用 / 待合成{" "}
              <b>
                {estimate ? `${estimate.reused} / ${estimate.missing} 段${estimate.skipped ? ` · 跳过 ${estimate.skipped} 段纯符号` : ""}` : "—"}
              </b>
            </span>
            <span>
              预计合成时间{" "}
              <b>
                {estimate?.estimated_seconds != null
                  ? `约 ${Math.ceil(estimate.estimated_seconds / 60)} 分钟`
                  : "等待实测"}
              </b>
            </span>
          </div>
          {localOfflineReady && passages && passage && (
            <label className="field-label">
              试听段落 · 每段约 1 分钟
              <select aria-label="试听段落" value={passage.id}
                onChange={(event) => setPassageId(event.target.value)}>
                {passages.map((part) => (
                  <option key={part.id} value={part.id}>
                    第 {part.number} 段{part.number === 1 ? "（含章名）" : ""} · 约 {part.estimated_seconds} 秒 · {part.text.slice(0, 20)}{part.text.length > 20 ? "…" : ""}
                  </option>
                ))}
              </select>
              <span className="preview-excerpt">{passage.text}</span>
            </label>
          )}
          <button
            className="preview-button"
            disabled={
              busy ||
              !book ||
              dirty ||
              !previewReady ||
              (localOfflineReady && !passages) ||
              ((fishPreview || voxPreview) && !presetReadyForCurrentEngine(presets.find((p) => p.id === preset))) ||
              (!current && !selected.length)
            }
            onClick={() => run(() => submit(true))}
          >
            <Icon name="play" size={17} />
            {localOfflineReady ? passage ? `试听第 ${passage.number} 段` : "本地离线试听" : "先试听一段"}
          </button>
          <button
            className="primary"
            disabled={busy || !connected || !selected.length || dirty}
            onClick={() => run(() => submit())}
          >
            {connected ? "开始合成" : "完整合成需服务器"}{" "}
            {connected && <Icon name="arrow" size={18} />}
          </button>
          <button
            className="download-selected"
            disabled={busy || !selected.length}
            onClick={() => run(bundle)}
          >
            <Icon name="download" size={15} /> 打包听书包（App 导入）
          </button>
          </>
          )}
        </aside>
      </main>
      <section className="queue panel">
        <div className="queue-header">
          <div>
            <Icon name="wave" />
            <b>任务队列</b>
            <small>
              {jobs.filter((j) => !terminal.has(j.state)).length} 个进行中
            </small>
          </div>
          <span>任务留在服务器，关闭页面也会继续</span>
        </div>
        {!jobs.length ? (
          <div className="queue-empty">
            <span className="empty-line" /> 还没有任务，试着让一段文字开声。
            <span className="empty-line" />
          </div>
        ) : (
          jobs.map((j) => (
            <div className="job" key={j.id}>
              <span className={`status-dot ${j.state}`} />
              <div className="job-description">
                <b>
                  {j.kind === "bundle"
                    ? "章节下载包"
                    : j.kind === "preview"
                      ? previewLabel(j.preview_segment_number)
                      : `${j.chapters.length} 章合成`}
                  <small>
                    {j.config.preset_name || "ZIP"} · {voxtreamRateLabel(j.config) || j.id.slice(0, 8)}
                  </small>
                </b>
                {j.state === "running" && j.speaking_rate_sps != null && (
                  <LiveSpeakingRate job={j} onError={setError} />
                )}
                {j.config.speaking_rate_changes?.length > 1 && (
                  <details>
                    <summary>查看模型采用的语速</summary>
                    {j.config.speaking_rate_changes.map((change: {start_ms: number; sps: number}) => (
                      <p key={change.start_ms}>
                        从 {(change.start_ms / 1000).toFixed(2)} 秒起 · {change.sps.toFixed(2)} 音节/秒
                      </p>
                    ))}
                  </details>
                )}
                <span>
                  {j.error ||
                    j.errors[0]?.error ||
                    `${j.counts.completed + (j.counts.skipped || 0)} / ${j.counts.total} 段 · 复用 ${j.counts.reused} 段${j.counts.skipped ? ` · 跳过 ${j.counts.skipped} 段纯符号` : ""}`}
                </span>
                {!!j.errors.length && (
                  <details>
                    <summary>查看失败原文</summary>
                    {j.errors.map((e: any) => (
                      <p key={e.segment_id}>
                        {e.original_text}
                        <small>
                          {e.attempts_total ?? e.attempts} 次尝试
                          {e.split_attempts > 0 ? `（含子片段 ${e.split_attempts} 次）` : ""} · {e.error}
                        </small>
                      </p>
                    ))}
                  </details>
                )}
              </div>
              <div className="job-progress">
                <progress
                  value={j.counts.completed + (j.counts.skipped || 0)}
                  max={j.counts.total || 1}
                />
                <span>{labels[j.state] || j.state}</span>
              </div>
              <div className="job-actions">
                {!terminal.has(j.state) && (
                  <>
                    <button
                      disabled={
                        busy || ["pausing", "cancelling"].includes(j.state)
                      }
                      onClick={() =>
                        run(() =>
                          control(j, j.state === "paused" ? "resume" : "pause"),
                        )
                      }
                    >
                      {j.state === "paused" ? "继续" : "暂停"}
                    </button>
                    <button
                      disabled={busy || j.state === "cancelling"}
                      onClick={() => run(() => control(j, "cancel"))}
                    >
                      取消
                    </button>
                  </>
                )}
                {["partial_failed", "failed"].includes(j.state) &&
                  j.kind !== "bundle" && (
                    <button
                      disabled={busy}
                      onClick={() => run(() => control(j, "retry-failed"))}
                    >
                      重试失败项
                    </button>
                  )}
                {j.chapters
                  .filter((c: any) => c.artifact_id)
                  .map((c: any) => (
                    <button
                      key={c.artifact_id}
                      onClick={() => {
                        setArtifact(c.artifact_id);
                        setCurrent({
                          id: c.chapter_id,
                          title: c.title,
                          chapter_number: c.chapter_number,
                          current_revision: c.revision_id,
                          artifacts: [],
                          chapter_index: c.chapter_index,
                          characters: 0,
                          segments: 0,
                          same_number_order: 1,
                        });
                        setTab("text");
                      }}
                    >
                      播放{j.chapters.length > 1 ? ` ${c.chapter_number}` : ""}
                    </button>
                  ))}
                {j.kind === "bundle" && j.state === "succeeded" && (
                  <a href={`/api/v1/download-bundles/${j.id}/file`} download>
                    下载听书包 ZIP
                  </a>
                )}
                {j.kind === "synthesis" && j.state === "succeeded" && (
                  <button disabled={busy} onClick={() => run(() => bundleJob(j))}>
                    <Icon name="download" size={15} /> 下载 App 导入包
                  </button>
                )}
              </div>
            </div>
          ))
        )}
      </section>
      <footer>
        <span>山页 · 每一个故事，都值得被认真讲述。</span>
        <span>
          {health?.disks
            .map(
              (d: any) =>
                `${d.kind === "audio" ? "音频盘" : "数据盘"} ${(d.free_bytes / 2 ** 30).toFixed(1)} GiB 可用`,
            )
            .join(" / ") || "本地工作台 · SSH 连接"}
        </span>
      </footer>
    </div>
  );
}
createRoot(document.getElementById("root")!).render(<App />);
