import { test } from "node:test";
import assert from "node:assert/strict";
import { chapterArtifacts, completeArtifactIds, voxtreamRateLabel } from "../src/artifacts.ts";

test("VoXtream3 labels use applied targets in preference to the requested rate", () => {
  const config = {engine: "herimor/voxtream3", export: {speaking_rate_sps: 4}};
  assert.equal(voxtreamRateLabel(config), "VoXtream3 · 4.00 音节/秒");
  const changes = [{start_ms: 0, sps: 3.41887}];
  assert.equal(voxtreamRateLabel({...config, speaking_rate_changes: changes}), "VoXtream3 · 3.42 音节/秒");
  changes.push({start_ms: 2000, sps: 4});
  assert.equal(voxtreamRateLabel({...config, speaking_rate_changes: changes}), "VoXtream3 · 动态语速（2 段）");
});

test("VoXtream3 previews keep their own speaking rate setting in the audio list", () => {
  const chapter = { id: "984", current_revision: "v2", artifacts: [] };
  const jobs = [true, false].map((enabled) => ({
    kind: "preview",
    config: {engine: "herimor/voxtream3", export: {speed: 0.9, use_speaking_rate_control: enabled}},
    chapters: [{chapter_id: "984", revision_id: "v2", artifact_id: String(enabled)}],
  }));
  assert.deepEqual(chapterArtifacts(chapter, jobs).map((a) => a.rateLabel),
    ["VoXtream3 · 语速控制 0.9×", "VoXtream3 · 语速控制关闭"]);
});

test("completed synthesis jobs expose their immutable artifacts for an App bundle", () => {
  assert.deepEqual(
    completeArtifactIds({kind:"synthesis", state:"succeeded", chapters:[{artifact_id:"a"},{artifact_id:"b"},{artifact_id:"a"}]}),
    ["a", "b"],
  );
  assert.deepEqual(completeArtifactIds({kind:"synthesis", state:"partial_failed", chapters:[{artifact_id:"a"}]}), []);
  assert.deepEqual(completeArtifactIds({kind:"preview", state:"succeeded", chapters:[{artifact_id:"a"}]}), []);
});

test("local chapters join completed artifacts by chapter and exact source revision", () => {
  const chapter = { id: "984", current_revision: "v2", artifacts: [] };
  const jobs = [
    { kind: "synthesis", chapters: [{chapter_id:"984", revision_id:"v2", artifact_id:"new"}] },
    { kind: "preview", chapters: [{chapter_id:"984", revision_id:"v2", artifact_id:"preview"}] },
    { kind: "synthesis", chapters: [{chapter_id:"984", revision_id:"v1", artifact_id:"old"}] },
    { kind: "synthesis", chapters: [{chapter_id:"985", revision_id:"v2", artifact_id:"other"}] },
    { kind: "synthesis", chapters: [{chapter_id:"984", revision_id:"v2", artifact_id:"new"}] },
  ];
  assert.deepEqual(chapterArtifacts(chapter, jobs), [{id:"new",complete:true},{id:"preview",complete:false}]);
  assert.deepEqual(chapterArtifacts(null,jobs), []);
});
