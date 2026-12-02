package com.kkwenxue.shanye.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningResumePolicyTest {
    @Test fun globalPlayerUsesSharedListeningProgress() {
        assertTrue(shouldUseSharedListeningResume(null, null))
    }

    @Test fun explicitReaderChapterAndPageIgnoreOlderListeningProgress() {
        assertFalse(shouldUseSharedListeningResume(99, null))
        assertFalse(shouldUseSharedListeningResume(0, null))
    }

    @Test fun readerCanExplicitlyOfferNewerListeningArtifact() {
        assertTrue(shouldUseSharedListeningResume(99, "artifact-1"))
    }
}
