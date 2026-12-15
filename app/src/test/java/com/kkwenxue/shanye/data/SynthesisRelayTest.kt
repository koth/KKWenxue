package com.kkwenxue.shanye.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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

    @Test
    fun positionsIncludeUnnumberedEntriesAndIgnoreHeadingNumbers() {
        val book = book()
        assertEquals(listOf(0), SynthesisPayload.resolve(book, "1"))
        assertEquals(listOf(1, 2), SynthesisPayload.resolve(book, "2-3"))
        assertThrows(IllegalArgumentException::class.java) { SynthesisPayload.resolve(book, "1273") }
    }

    @Test
    fun repeatedThirdChaptersStillResolveToOneDirectoryEntry() {
        val repeated = book().copy(chapters = List(5) { Chapter("id-$it", "第3章 卷${it + 1}", "正文") })
        assertEquals(listOf(2), SynthesisPayload.resolve(repeated, "3"))
        assertEquals(listOf(2, 3, 4), SynthesisPayload.resolve(repeated, "3-5"))
        assertEquals(listOf(0, 2, 3, 4), SynthesisPayload.resolve(repeated, "5，3-4,1 3-5"))
    }

    @Test
    fun invalidPositionsAndReversedRangesAreRejected() {
        for (expression in listOf("", "0", "2-1", "2-4", "1,5", "-1", "1-", "2147483648", "3章")) {
            assertThrows(expression, IllegalArgumentException::class.java) {
                SynthesisPayload.resolve(book(), expression)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SynthesisPayload.resolve(book().copy(chapters = emptyList()), "1")
        }
    }

    @Test
    fun limitCountsUniquePositions() {
        val longBook = book().copy(chapters = List(101) { Chapter("id-$it", "无题", "") })
        assertEquals((0..99).toList(), SynthesisPayload.resolve(longBook, "1-100,1"))
        assertThrows(IllegalArgumentException::class.java) { SynthesisPayload.resolve(longBook, "1-100,101") }
    }
}
