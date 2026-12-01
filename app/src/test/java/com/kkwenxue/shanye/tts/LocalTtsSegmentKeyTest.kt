package com.kkwenxue.shanye.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LocalTtsSegmentKeyTest {
    private fun key(voiceRevision: String) = LocalTtsSegmentKey(
        bookId = "book",
        chapterId = "chapter",
        sourceRevision = "source-v1",
        segmentIndex = 3,
        text = "同一句正文。",
        voiceId = "clone-liluoshuoshuren-zonos3-v1",
        voiceRevision = voiceRevision,
        modelRevision = "model-v1",
        engineRevision = "engine-v1"
    )

    @Test fun changedVoiceCodesInvalidateCachedAudio() {
        assertNotEquals(key("codes-sha-a").id(), key("codes-sha-b").id())
    }

    @Test fun unchangedVoiceCodesKeepCacheStable() {
        assertEquals(key("codes-sha-a").id(), key("codes-sha-a").id())
    }

    @Test fun freshChapterAndModeStartsIgnoreOldPendingOffsets() {
        assertEquals(0, localTtsStartOffset(0, persisted = 500, recoverPending = false))
        assertEquals(80, localTtsStartOffset(80, persisted = 500, recoverPending = false))
    }

    @Test fun pendingRecoveryNeverMovesBackwards() {
        assertEquals(500, localTtsStartOffset(80, persisted = 500, recoverPending = true))
        assertEquals(600, localTtsStartOffset(600, persisted = 500, recoverPending = true))
    }
}
