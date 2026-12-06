package com.kkwenxue.shanye.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.util.concurrent.TimeUnit

/** One deadline and an aggregate decoded-byte limit for metadata and original-source pages. */
internal class ChapterDownloadBudget {
    private val started = System.nanoTime()
    private var remainingBytes = 4 * 1024 * 1024

    fun checkTime(): Long {
        val remaining = TimeUnit.SECONDS.toNanos(20) - (System.nanoTime() - started)
        if (Thread.currentThread().isInterrupted || remaining <= 0) {
            throw InterruptedIOException("书源直连下载超时或已取消")
        }
        return remaining
    }

    fun get(url: String, accept: String, maxBytes: Int): ChapterDownloadResponse {
        val call = client.newCall(Request.Builder().url(url).header("Accept", accept).build())
        call.timeout().timeout(checkTime(), TimeUnit.NANOSECONDS)
        return call.execute().use { response ->
            val body = response.body ?: throw IOException("书源直连未返回数据")
            val limit = minOf(maxBytes, remainingBytes)
            if (body.contentLength() > limit) throw IOException("书源直连数据超过大小限制")
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val input = body.byteStream()
            while (true) {
                checkTime()
                val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
                if (count < 0) break
                if (output.size() + count > limit) throw IOException("书源直连数据超过大小限制")
                output.write(buffer, 0, count)
            }
            remainingBytes -= output.size()
            ChapterDownloadResponse(response.code, body.contentType()?.subtype,
                body.contentType()?.charset()?.name(), output.toByteArray())
        }
    }

    private companion object {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }
}

internal data class ChapterDownloadResponse(
    val status: Int,
    val subtype: String?,
    val charset: String?,
    val bytes: ByteArray
)

internal class DirectChapterSource(
    private val getPage: (String, ChapterDownloadBudget) -> Document = { url, budget ->
        val response = budget.get(url, "text/html, application/xhtml+xml", MAX_PAGE_BYTES)
        if (response.status != 200 || response.subtype !in setOf("html", "xhtml+xml")) {
            throw IOException("书源直连未返回章节页面（HTTP ${response.status}）")
        }
        Jsoup.parse(response.bytes.inputStream(), response.charset, url)
    }
) {
    fun download(
        sourceKey: String,
        externalBookId: String,
        externalChapterId: String,
        bookTitle: String,
        chapterTitle: String,
        budget: ChapterDownloadBudget
    ): String {
        val host = hosts[sourceKey] ?: throw IOException("当前书源不支持直连")
        if (!validId(externalBookId) || !validId(externalChapterId)) throw IOException("书源直连章节身份无效")
        val base = "https://$host"
        val bookPath = "/$externalBookId/"
        val chapterPath = "$bookPath$externalChapterId"
        val body = StringBuilder()
        var bodyBytes = 0
        for (page in 1..MAX_PAGES) {
            budget.checkTime()
            val url = "$base$chapterPath${if (page == 1) "" else "-$page"}.html"
            val doc = getPage(url, budget)
            val heading = doc.select(".submenu h1").singleOrNull() ?: invalidPage()
            val book = heading.children().singleOrNull { it.normalName() == "a" && it.hasAttr("href") }
                ?: invalidPage()
            if (normalized(book.text()) != normalized(bookTitle) || !matchesPath(url, book.attr("href"), bookPath)) {
                invalidPage()
            }
            val headingText = normalized(heading.ownText()).removePrefix(">").trim()
            val expectedTitle = normalized(chapterTitle)
            if (headingText != expectedTitle && (page == 1 || headingText != "$expectedTitle($page)")) invalidPage()

            val content = doc.select("div.con").singleOrNull() ?: invalidPage()
            val lines = content.select("p").map(::paragraphText).filter {
                it.isNotEmpty() && !it.startsWith("记住我们网") && !it.startsWith("記住我們網")
            }
            if (lines.isEmpty()) invalidPage()
            for (line in lines) {
                bodyBytes += line.toByteArray(Charsets.UTF_8).size + if (body.isEmpty()) 0 else 2
                if (bodyBytes > MAX_BODY_BYTES) throw IOException("章节正文超过大小限制")
                if (body.isNotEmpty()) body.append("\n\n")
                body.append(line)
            }

            val navigation = doc.select(".prenext a[href]")
            if (navigation.isEmpty()) invalidPage()
            val next = navigation.filter { normalized(it.text()) in setOf("下一页", "下一頁") }
            if (next.isEmpty()) {
                budget.checkTime()
                return body.toString()
            }
            if (next.size != 1 || !matchesPath(url, next.single().attr("href"), "$chapterPath-${page + 1}.html")) {
                invalidPage()
            }
        }
        throw IOException("书源直连章节分页超过限制")
    }

    private fun matchesPath(current: String, href: String, path: String): Boolean {
        val expected = URI(current)
        val link = runCatching { expected.resolve(href) }.getOrNull() ?: return false
        return link.scheme == "https" && link.host == expected.host && link.port == -1 &&
            link.rawUserInfo == null && link.rawQuery == null && link.rawFragment == null && link.rawPath == path
    }

    // Match the catalog parser's concatenation of descendant text nodes and paragraph breaks.
    private fun paragraphText(paragraph: Element): String = buildString {
        NodeTraversor.traverse({ node, _ -> if (node is TextNode) append(node.wholeText) }, paragraph)
    }.trim().replace("\r", "")

    private fun normalized(text: String): String = text.replace('（', '(').replace('）', ')')
        .replace(Regex("[\\s\\p{Z}]+"), " ").trim()

    private fun invalidPage(): Nothing = throw IOException("书源直连页面与当前章节不匹配或无法解析")

    companion object {
        internal const val MAX_BODY_BYTES = 2 * 1024 * 1024
        private const val MAX_PAGE_BYTES = 1024 * 1024
        private const val MAX_PAGES = 16
        private val hosts = mapOf("suduguu" to "www.suduguu.com", "sudugu520" to "www.sudugu520.com")
        private val numericId = Regex("[1-9][0-9]{0,18}")

        fun supports(sourceKey: String?): Boolean = sourceKey in hosts
        fun validId(value: String): Boolean = value.matches(numericId) && value.toLongOrNull() != null
    }
}
