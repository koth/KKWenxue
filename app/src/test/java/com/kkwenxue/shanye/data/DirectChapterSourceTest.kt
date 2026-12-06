package com.kkwenxue.shanye.data

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread

class DirectChapterSourceTest {
    private val base = "https://www.suduguu.com/448/765"

    @Test fun joinsOnlyVerifiedChapterPagesUsingCatalogParagraphFormat() {
        val hits = mutableListOf<String>()
        val source = DirectChapterSource { url, _ ->
            hits += url
            when (url) {
                "$base.html" -> Jsoup.parse(page(next = "/448/765-2.html"))
                "$base-2.html" -> Jsoup.parse(page(title = "第1章（2）", text = "第二段。"))
                else -> error("Unexpected URL $url")
            }
        }
        assertEquals("第一 段。\n\n第二段。", download(source))
        assertEquals(listOf("$base.html", "$base-2.html"), hits)
    }

    @Test fun rejectsMismatchedIdentityMarkupAndPaginationWithoutFollowingIt() {
        val badPages = listOf(
            page(title = "别的章节"), page(book = "别的书"), page(bookHref = "/449/"),
            page(text = "记住我们网址"), page().replace("class='con'", "class='other'"),
            page(next = "https://www.google.com/448/765-2.html"),
            page(next = "http://www.suduguu.com/448/765-2.html"),
            page(next = "https://www.suduguu.com.evil.test/448/765-2.html"),
            page(next = "/448/765-3.html"), page(next = "/448/987-2.html"),
            page(next = "/448/765-2.html?different=true")
        )
        for (html in badPages) {
            var hits = 0
            val source = DirectChapterSource { _, _ -> hits++; Jsoup.parse(html) }
            assertThrows(IOException::class.java) { download(source) }
            assertEquals(1, hits)
        }
    }

    @Test fun stopsAtPageAndBodyBounds() {
        var pages = 0
        val many = DirectChapterSource { _, _ ->
            pages++
            Jsoup.parse(page(next = "/448/765-${pages + 1}.html"))
        }
        assertThrows(IOException::class.java) { download(many) }
        assertEquals(16, pages)
        assertThrows(IOException::class.java) {
            download(DirectChapterSource { _, _ -> Jsoup.parse(page(text = "字".repeat(700_000))) })
        }
    }

    @Test fun transportDisablesRedirectsAndBoundsStreamingBytes() {
        withResponse("HTTP/1.1 302 Found\r\nLocation: https://www.google.com/\r\nContent-Length: 0\r\n\r\n") { url ->
            assertEquals(302, ChapterDownloadBudget().get(url, "text/html", 32).status)
        }
        withResponse("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n${"x".repeat(33)}") { url ->
            assertThrows(IOException::class.java) { ChapterDownloadBudget().get(url, "text/html", 32) }
        }
    }

    private fun withResponse(response: String, run: (String) -> Unit) {
        ServerSocket(0).use { server ->
            val worker = thread(isDaemon = true) {
                server.accept().use { peer ->
                    val reader = peer.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    peer.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                }
            }
            run("http://127.0.0.1:${server.localPort}")
            worker.join(1000)
        }
    }

    private fun download(source: DirectChapterSource) =
        source.download("suduguu", "448", "765", "书名", "第1章", ChapterDownloadBudget())

    private fun page(
        title: String = "第1章", book: String = "书名", bookHref: String = "/448/",
        text: String = "第一 <b>段</b>。", next: String? = null
    ) = """<div class='submenu'><h1><a href='$bookHref'>$book</a> &gt; $title</h1></div>
        <div class='con'><p> $text </p><p>记住我们网址</p></div>
        <div class='prenext'><a href='/448/#dir'>目录</a>${next?.let { "<a href='$it'>下一页</a>" } ?: ""}</div>"""
}
