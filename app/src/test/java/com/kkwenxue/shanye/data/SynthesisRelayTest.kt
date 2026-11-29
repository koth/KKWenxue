package com.kkwenxue.shanye.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SynthesisRelayTest {
    private fun book() = Book(
        id = "book",
        title = "测试书",
        author = "作者",
        genre = "测试",
        subtitle = "",
        description = "",
        cover = 0,
        chapters = listOf(
            Chapter("note", "想和大家请个假", "说明"),
            Chapter("1273", "第1273章 晋升", "正文"),
            Chapter("1274", "第1274章 计划", "正文")
        )
    )

    private fun bookWithDuplicateNumber() = Book(
        id = "book-duplicate",
        title = "重复章号测试书",
        author = "作者",
        genre = "测试",
        subtitle = "",
        description = "",
        cover = 0,
        chapters = listOf(
            Chapter("first", "第1290章 鬼灯笼完全形态", "正文一"),
            Chapter("second", "第1291章 九宝之下当属第一", "正文二"),
            Chapter("duplicate", "第1290章：访客", "正文三")
        )
    )

    @Test
    fun unnumberedAuthorNoteDoesNotCollideWithNumberedChapter() {
        val selected = SynthesisPayload.resolve(book(), "1273")
        assertEquals(listOf(1), selected)
    }

    @Test
    fun rangeSelectsNumberedChaptersOnly() {
        val selected = SynthesisPayload.resolve(book(), "1273-1274")
        assertEquals(listOf(1, 2), selected)
    }

    @Test
    fun duplicateNumberCandidatesCanBeShownAndSelectedIndividually() {
        val duplicateBook = bookWithDuplicateNumber()
        assertEquals(listOf(0, 2), SynthesisPayload.resolveCandidates(duplicateBook, "1290"))
        assertEquals(listOf(0, 1, 2), SynthesisPayload.resolveCandidates(duplicateBook, "1290-1291"))
        // Keep the strict resolver available for callers that require a
        // single unambiguous chapter.
        assert(runCatching { SynthesisPayload.resolve(duplicateBook, "1290") }.isFailure)
    }
}
