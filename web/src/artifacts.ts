export type ChapterRef = { id: string; current_revision: string; artifacts: any[] };

export function voxtreamRateLabel(config: any): string {
  if (config?.engine !== "herimor/voxtream3") return "";
  if (config.export?.use_speaking_rate_control === false) return "VoXtream3 · 语速控制关闭";
  const changes = config.speaking_rate_changes ?? [];
  const rate = changes[0]?.sps ?? config.export?.speaking_rate_sps;
  if (changes.length > 1) return `VoXtream3 · 动态语速（${changes.length} 段）`;
  if (rate != null) return `VoXtream3 · ${rate.toFixed(2)} 音节/秒`;
  return `VoXtream3 · 语速控制 ${config.export?.speed ?? 1}×`;
}

export function completeArtifactIds(job: any): string[] {
  if (job?.kind !== "synthesis" || job?.state !== "succeeded") return [];
  return [...new Set<string>((job.chapters || []).map((chapter: any) => chapter.artifact_id).filter(Boolean))];
}

/** The local book catalogue has no server artifacts; join by immutable revision. */
export function chapterArtifacts(chapter: ChapterRef | null, jobs: any[]): any[] {
  if (!chapter) return [];
  const result: any[] = [];
  for (const job of jobs) {
    const rateLabel = voxtreamRateLabel(job.config);
    for (const item of job.chapters || []) {
      if (item.chapter_id !== chapter.id || item.revision_id !== chapter.current_revision || !item.artifact_id) continue;
      if (!result.some((a) => a.id === item.artifact_id))
        result.push({ id: item.artifact_id, complete: job.kind !== "preview",
          ...(rateLabel ? { rateLabel } : {}),
          ...(job.preview_segment_number ? { preview_segment_number: job.preview_segment_number } : {}) });
    }
  }
  for (const artifact of chapter.artifacts || [])
    if (!result.some((a) => a.id === artifact.id)) result.push(artifact);
  return result;
}
