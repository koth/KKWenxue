package com.kkwenxue.shanye.ui

/**
 * A reader chapter/page entry is explicit user navigation. Only a global
 * player entry, an explicit mode switch, or ReaderScreen's newer-listening
 * artifact may replace it with the shared audio/local-TTS checkpoint.
 */
internal fun shouldUseSharedListeningResume(
    initialChapterIndex: Int?,
    resumeArtifactId: String?
): Boolean = initialChapterIndex == null || resumeArtifactId != null
