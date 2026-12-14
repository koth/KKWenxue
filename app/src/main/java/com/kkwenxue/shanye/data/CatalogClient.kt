package com.kkwenxue.shanye.data

import org.json.JSONObject
import org.json.JSONArray
import java.io.InterruptedIOException
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Public catalog client. The prototype intentionally uses HTTP: the relay has no public CA certificate yet. */
data class CatalogBook(
    val id: Long,
    val title: String,
    val author: String,
    val category: String,
    val status: String,
    val words: Long,
    val chapterNo: Long,
    val lastUpdate: String,
    val latestChapter: String,
    val latestChapterId: Long = 0,
    val sourceKey: String? = null,
    val matchState: String? = null,
    val sources: List<CatalogSource> = emptyList()
) {
    val catalogBookId: Long get() = id
    val wordsLabel: String get() = when {
        words >= 10_000_000 -> "${words / 10_000_000.0}千万字".trimEnd('0').trimEnd('.')
        words >= 10_000 -> "${words / 10_000.0}万字".trimEnd('0').trimEnd('.')
        else -> "${words}字"
    }
}

data class CatalogSource(
    val sourceKey: String,
    val externalBookId: String,
    val title: String,
    val author: String,
    val state: String,
    val preferred: Boolean,
    val lastUpdateAt: String? = null,
    val displayName: String = sourceKey,
    val available: Boolean = state == "confirmed",
    val enabled: Boolean = true,
)

data class CatalogRegisteredSource(
    val sourceKey: String,
    val displayName: String,
    val baseUrl: String,
    val enabled: Boolean,
    val priority: Int,
)

data class CatalogSources(
    val bookId: Long,
    val items: List<CatalogSource>,
    val message: String? = null,
)

data class CatalogChapterRef(
    val sourceId: Long,
    val index: Int,
    val title: String,
    val bodySha256: String? = null,
    val chapterId: Long = sourceId,
    val externalChapterId: String? = null,
)

data class CatalogManifest(
    val bookId: Long,
    val revision: String,
    val chapterCount: Int,
    val chapters: List<CatalogChapterRef>,
    val nextCursor: Int?,
    val sourceKey: String? = null,
    val externalBookId: String? = null,
)

data class CatalogChapterContent(
    val bookId: Long,
    val sourceId: Long,
    val chapterId: String,
    val revision: String,
    val body: String,
    val bytes: Long,
    val sha256: String,
    val etag: String? = null,
    val sourceKey: String? = null,
)

data class CatalogPrefetchTask(
    val taskId: String,
    val bookId: Long,
    val sourceKey: String? = null,
    val state: String,
    val total: Int,
    val completed: Int,
    val failed: Int,
)

data class CatalogContentTask(
    val taskId: String,
    val state: String,
    val message: String? = null,
    val downloadUrl: String? = null,
    val kind: String? = null,
    val plan: JSONObject? = null,
    val sha256: String? = null,
    val bytes: Long? = null,
    val expiresAt: Long = 0,
    val phase: String? = null
) {
    val done get() = state == "completed" && downloadUrl != null
    internal val failureMessage: String?
        get() = when (state) {
            "expired" -> "正文任务已过期，请重新导入"
            "cancelled" -> "正文导入任务已取消，请重新导入"
            "failed" -> when (kind) {
                "content.fetch" -> if (message?.contains("connection reset", ignoreCase = true) == true) {
                    "服务器下载书源正文时连接中断，请稍后重试"
                } else "服务器未能从书源下载正文，请稍后重试"
                "content.update" -> message ?: "服务器未能生成正文更新包，请稍后重试"
                "content.serve" -> "服务器未能打包正文，请稍后重试"
                else -> "服务器未能准备正文，请稍后重试"
            }
            else -> null
        }
}

data class OnlineUpdatePlan(
    val bookId: Long,
    val fromRevision: String,
    val toRevision: String,
    val remoteRevision: String,
    val appendOnly: Boolean,
    val added: List<String>,
    val modified: List<String>,
    val deleted: List<String>,
    val reordered: Boolean,
    val bytes: Long,
    val expiresAt: Long
) {
    companion object {
        internal fun parse(task: CatalogContentTask, book: Book, version: CatalogVersion): OnlineUpdatePlan {
            val json = task.plan ?: error("目录服务未返回更新计划")
            fun titles(key: String): List<String> = json.getJSONArray(key).let { values ->
                require(values.length() <= 2000) { "更新计划章节过多" }
                List(values.length()) { values.getString(it) }
            }
            val plan = OnlineUpdatePlan(json.getLong("bookId"), json.getString("fromRevision"),
                json.getString("toRevision"), json.getString("remoteRevision"), json.getBoolean("appendOnly"),
                titles("addedTitles"), titles("modifiedTitles"), titles("deletedTitles"), json.getBoolean("reordered"),
                task.bytes ?: 0L, task.expiresAt)
            require(plan.bookId == book.catalogBookId && plan.bookId == version.bookId &&
                plan.fromRevision == book.activeRevision && plan.remoteRevision == version.remoteRevision &&
                plan.toRevision.matches(Regex("[a-f0-9]{64}")) &&
                plan.bytes in 1L..CatalogClient.MAX_PACKAGE.toLong() &&
                plan.expiresAt > System.currentTimeMillis() / 1000 &&
                (!plan.appendOnly || (plan.modified.isEmpty() && plan.deleted.isEmpty() && !plan.reordered))) {
                "更新计划与本地版本不匹配或已过期，请重新检查"
            }
            return plan
        }
    }
}

internal class CatalogHttpException(val status: Int, val code: String?, message: String) : IOException(message) {
    val permitsDirectChapterSource: Boolean get() = code == "source_google_redirect"
    val isUpstreamFailure: Boolean
        get() = permitsDirectChapterSource || status == 502 || code == "source_unavailable" ||
            code == "source_rejected" || code == "source_http"
}

class CatalogClient(private val baseUrl: String = BASE_URL) {
    internal val endpointKey: String get() = baseUrl.trimEnd('/')
    fun search(query: String, limit: Int = 20): List<CatalogBook> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val value = request("/v1/catalog/search?q=$encoded&limit=${limit.coerceIn(1, 200)}")
        val items = value.optJSONArray("items") ?: org.json.JSONArray()
        val result = buildList { for (i in 0 until items.length()) add(parseBook(items.getJSONObject(i))) }
        return result
    }

    fun book(id: Long): CatalogBook = parseBook(request("/v1/catalog/books/$id"))

    /** Source sites are configured by catalog; the app only renders this data. */
    fun sourceRegistry(): List<CatalogRegisteredSource> {
        val items = request("/v1/catalog/sources").optJSONArray("items") ?: JSONArray()
        return List(items.length()) { index ->
            val item = items.getJSONObject(index)
            CatalogRegisteredSource(
                sourceKey = item.optString("sourceKey"),
                displayName = item.optString("displayName", item.optString("sourceKey")),
                baseUrl = item.optString("baseUrl"),
                enabled = item.optBoolean("enabled", true),
                priority = item.optInt("priority", Int.MAX_VALUE)
            )
        }
    }

    /**
     * Returns the canonical catalog ID together with its bound sources.
     *
     * Books imported before the multi-source migration stored the source
     * site's external ID (for example 448) as catalogBookId.  The new
     * `/books/{id}/sources` endpoint only accepts the canonical internal ID,
     * so resolve the old ID through the compatibility route when necessary.
     */
    fun sources(
        id: Long,
        legacySourceKey: String? = null,
        expectedTitle: String? = null,
        expectedAuthor: String? = null
    ): CatalogSources {
        val value = try {
            request("/v1/catalog/books/$id/sources")
        } catch (canonicalError: Exception) {
            val source = legacySourceKey
                ?.takeIf { it.isNotBlank() && it != "catalog" }
                ?: "suduguu"
            runCatching {
                request(
                    "/v1/catalog/legacy/books/$id?source=" +
                        URLEncoder.encode(source, "UTF-8")
                )
            }.getOrElse { throw canonicalError }
        }
        val items = value.optJSONArray("items") ?: JSONArray()
        val sources = buildList {
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val sourceTitle = item.optString("sourceTitle")
                val sourceAuthor = item.optString("sourceAuthor")
                val titleMatches = expectedTitle.isNullOrBlank() ||
                    normalizeCatalogText(sourceTitle) == normalizeCatalogText(expectedTitle)
                val authorMatches = expectedAuthor.isNullOrBlank() ||
                    normalizeCatalogText(sourceAuthor) == normalizeCatalogText(expectedAuthor)
                val metadataMatches = titleMatches && authorMatches
                add(CatalogSource(
                    item.optString("sourceKey"),
                    item.optString("externalBookId"),
                    sourceTitle,
                    sourceAuthor,
                    item.optString("bindingState", "candidate")
                        .let { state -> if (!metadataMatches && state == "confirmed") "mismatch" else state },
                    item.optBoolean("isPreferred"),
                    item.optString("lastUpdateAt").takeIf { it.isNotBlank() },
                    item.optString("displayName").takeIf { it.isNotBlank() }
                        ?: item.optString("sourceKey"),
                    item.optBoolean("available", item.optString("bindingState") == "confirmed") &&
                        metadataMatches,
                    item.optBoolean("enabled", true)
                ))
            }
        }
        return CatalogSources(
            bookId = value.optLong("bookId", value.optLong("id", id)),
            items = sources
        )
    }

    private fun normalizeCatalogText(value: String?): String =
        value.orEmpty()
            .replace('　', ' ')
            .replace(Regex("[《》「」【】（）()]"), " ")
            .trim()
            .split(Regex("\\s+"))
            .joinToString(" ")
            .lowercase()

    /** Ask catalog to probe an unbound source and attach a verified match. */
    fun checkSource(id: Long, sourceKey: String): CatalogSources {
        val value = request(
            "/v1/catalog/books/$id/sources/check",
            "POST",
            JSONObject().put("source", sourceKey)
        )
        val items = value.optJSONArray("items") ?: JSONArray()
        val sources = buildList {
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                add(CatalogSource(
                    item.optString("sourceKey"),
                    item.optString("externalBookId"),
                    item.optString("sourceTitle"),
                    item.optString("sourceAuthor"),
                    item.optString("bindingState", "candidate"),
                    item.optBoolean("isPreferred"),
                    item.optString("lastUpdateAt").takeIf { it.isNotBlank() },
                    item.optString("displayName").takeIf { it.isNotBlank() }
                        ?: item.optString("sourceKey"),
                    item.optBoolean("available", item.optString("bindingState") == "confirmed"),
                    item.optBoolean("enabled", true)
                ))
            }
        }
        return CatalogSources(
            bookId = value.optLong("bookId", id),
            items = sources,
            message = value.optString("message").takeIf { it.isNotBlank() }
        )
    }

    fun manifest(id: Long, cursor: Int? = null, limit: Int = 500, revision: String? = null, sourceKey: String? = null): CatalogManifest {
        val suffix = buildString {
            append("/v1/catalog/books/$id/manifest?limit=${limit.coerceIn(1, 500)}")
            cursor?.let { append("&cursor=$it") }
            revision?.let { append("&revision=" + URLEncoder.encode(it,"UTF-8")) }
            sourceKey?.takeIf { it.isNotBlank() && it != "catalog" }?.let {
                append("&source=" + URLEncoder.encode(it, "UTF-8"))
            }
        }
        val value = request(suffix)
        val items = value.optJSONArray("items") ?: JSONArray()
        val chapters = buildList {
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val chapterId = item.optLong("chapterId", item.optLong("source_id"))
                val externalId = item.optString("externalChapterId").takeIf { it.isNotBlank() }
                    ?: item.optString("source_id").takeIf { it.isNotBlank() }
                val sourceId = item.optLong("sourceId", item.optLong("source_id", chapterId))
                add(CatalogChapterRef(sourceId, item.optInt("index", item.optInt("chapter_index")),
                    item.getString("title"),
                    item.optString("bodySha256", item.optString("body_sha256"))
                        .takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) },
                    chapterId, externalId))
            }
        }
        return CatalogManifest(value.getLong("bookId"), value.getString("revision"),
            value.optInt("chapterCount", chapters.size), chapters,
            value.optInt("nextCursor").takeIf { value.has("nextCursor") && !value.isNull("nextCursor") },
            (value.opt("sourceKey") as? String)?.takeIf { it.isNotBlank() },
            (value.opt("externalBookId") as? String)?.takeIf { it.isNotBlank() })
    }

    fun completeManifest(id: Long, sourceKey: String? = null, expected: CatalogVersion? = null): CatalogManifest {
        var cursor: Int?=null
        var first: CatalogManifest?=null
        val refs=mutableListOf<CatalogChapterRef>()
        val cursors=mutableSetOf<Int>()
        do {
            val page = manifest(id, cursor, 500, first?.revision ?: expected?.remoteRevision, sourceKey)
            if(first==null)first=page
            require(page.bookId == id && page.revision.isNotBlank() && page.chapterCount in 1..100000 &&
                page.sourceKey == first.sourceKey && page.externalBookId == first.externalBookId &&
                (sourceKey == null || page.sourceKey == null || page.sourceKey == sourceKey) &&
                (expected?.externalBookId == null || page.externalBookId == null ||
                    expected.externalBookId == page.externalBookId)) { "章节目录与所选书源不匹配" }
            if (page.revision != first.revision || page.chapterCount != first.chapterCount ||
                (expected != null && (page.revision != expected.remoteRevision ||
                    page.chapterCount.toLong() != expected.chapterCount))) {
                throw ChapterManifestChanged("章节目录在下载时变化，请重试")
            }
            require(page.chapters.all {
                it.chapterId > 0 && it.sourceId > 0 && it.title.isNotBlank()
            }) { "章节目录格式无效" }
            refs+=page.chapters
            require(refs.size<=100000 && refs.size<=page.chapterCount) { "目录数量超过限制" }
            cursor=page.nextCursor
            require(cursor==null || cursors.add(cursor)) { "目录分页重复" }
        } while(cursor!=null)
        val manifest = first ?: error("章节目录为空")
        val rawIndexes = refs.map { it.index }
        val oneBased = rawIndexes.size == manifest.chapterCount &&
            rawIndexes.toSet().size == manifest.chapterCount &&
            rawIndexes.all { it in 1..manifest.chapterCount }
        val normalized = if (oneBased) {
            refs.map { it.copy(index = it.index - 1) }
        } else {
            refs
        }
        val ordered = normalized.sortedBy { it.index }
        val indexes = ordered.map { it.index }
        val expectedIndexes = 0 until manifest.chapterCount
        val uniqueIndexes = indexes.toHashSet()
        val missingIndex = expectedIndexes.firstOrNull { it !in uniqueIndexes }
        val duplicateIndex = indexes.groupingBy { it }.eachCount()
            .entries.firstOrNull { it.value > 1 }?.key
        require(ordered.isNotEmpty() && ordered.size == manifest.chapterCount) {
            "章节目录数量不一致：期望 ${manifest.chapterCount}，实际 ${ordered.size}"
        }
        require(
            indexes.all { it in expectedIndexes } &&
                missingIndex == null &&
                duplicateIndex == null
        ) {
            when {
                duplicateIndex != null -> "章节目录存在重复索引：$duplicateIndex"
                missingIndex != null -> "章节目录缺少第 ${missingIndex + 1} 项"
                else -> "章节目录索引无效"
            }
        }
        val duplicateChapterId = ordered.groupingBy { it.chapterId }.eachCount()
            .entries.firstOrNull { it.value > 1 }?.key
        require(duplicateChapterId == null) {
            "章节目录存在重复章节身份：$duplicateChapterId"
        }
        return manifest.copy(chapters=ordered,nextCursor=null)
    }

    internal data class DirectChapterRef(
        val externalBookId: String,
        val externalChapterId: String,
        val bodySha256: String?
    )

    /** The source manifest endpoint only returns rows for a confirmed, unambiguous binding. */
    internal fun directChapterRef(
        book: Book,
        chapter: Chapter,
        chapterId: Long,
        chapterIndex: Int,
        sourceKey: String,
        budget: ChapterDownloadBudget
    ): DirectChapterRef {
        val bookId = requireNotNull(book.catalogBookId)
        val revision = requireNotNull(book.activeRevision)
        val cursor = if (chapterIndex == 0) "" else "&cursor=${chapterIndex - 1}"
        val url = "$endpointKey/v1/catalog/books/$bookId/manifest?limit=1$cursor" +
            "&revision=${URLEncoder.encode(revision, "UTF-8")}&source=${URLEncoder.encode(sourceKey, "UTF-8")}"
        val response = budget.get(url, "application/json", 64 * 1024)
        val detail = response.bytes.toString(Charsets.UTF_8)
        if (response.status != 200) throw httpError(response.status, "章节目录", detail)
        val manifest = JSONObject(detail)
        val items = manifest.getJSONArray("items")
        if (manifest.getLong("bookId") != bookId || manifest.opt("sourceKey") != sourceKey ||
            manifest.getString("revision") != revision || manifest.getInt("chapterCount") != book.chapters.size ||
            items.length() != 1
        ) throw ChapterManifestChanged("书源直连章节目录已变化")

        val item = items.getJSONObject(0)
        val hash = item.opt("bodySha256") as? String
        if (item.getLong("chapterId") != chapterId || item.getInt("index") != chapterIndex ||
            item.getString("title") != chapter.title ||
            (chapter.bodySha256 != null && chapter.bodySha256 != hash)
        ) throw ChapterManifestChanged("书源直连章节目录身份不匹配")

        val externalBookId = manifest.opt("externalBookId") as? String
        val externalChapterId = item.opt("externalChapterId") as? String
        if (externalBookId == null || !DirectChapterSource.validId(externalBookId) ||
            externalChapterId == null || !DirectChapterSource.validId(externalChapterId) ||
            (hash != null && !hash.matches(Regex("[a-f0-9]{64}")))
        ) throw IOException("书源直连章节目录缺少有效书源身份")
        return DirectChapterRef(externalBookId, externalChapterId, hash)
    }

    fun chapter(bookId: Long, sourceId: Long, etag: String? = null, revision: String? = null, sourceKey: String? = null): CatalogChapterContent? {
        val suffix = buildString {
            val params = mutableListOf<String>()
            revision?.let { params += "revision=" + URLEncoder.encode(it, "UTF-8") }
            sourceKey?.takeIf { it.isNotBlank() && it != "catalog" }?.let {
                params += "source=" + URLEncoder.encode(it, "UTF-8")
            }
            if (params.isNotEmpty()) append("?${params.joinToString("&")}")
        }
        val connection = (URL("${baseUrl.trimEnd('/')}/v1/catalog/books/$bookId/chapters/$sourceId$suffix").openConnection() as HttpURLConnection).apply {
            // A cache request may make the catalog server fetch a missing
            // chapter from the source site first. Keep the client from
            // giving up while that bounded server-side fetch is in progress.
            connectTimeout = 20_000; readTimeout = 180_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            etag?.let { setRequestProperty("If-None-Match", it) }
        }
        return try {
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_NOT_MODIFIED) return null
            if (status !in 200..299) throw httpError(connection, status, "章节正文")
            val value = connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            CatalogChapterContent(value.getLong("bookId"), value.optLong("sourceId", value.optLong("index", sourceId)), value.getString("chapterId"),
                value.getString("revision"), value.getString("body"), value.getLong("bytes"), value.getString("sha256"),
                connection.getHeaderField("ETag"), value.optString("sourceKey").takeIf { it.isNotBlank() })
        } finally { connection.disconnect() }
    }

    fun prefetch(bookId: Long, sourceIds: List<Long>, sourceKey: String? = null, priority: Int = 50): CatalogPrefetchTask {
        require(sourceIds.isNotEmpty() && sourceIds.size <= 2000) { "预取章节数量应为 1–2000" }
        val ids = JSONArray().apply { sourceIds.distinct().forEach { put(it) } }
        val body = JSONObject()
            .put("chapterIds", ids)
            .put("priority", priority.coerceIn(0, 100))
        sourceKey?.takeIf { it.isNotBlank() && it != "catalog" }?.let { body.put("sourceKey", it) }
        return parsePrefetch(request("/v1/catalog/books/$bookId/prefetch", "POST", body))
    }

    fun prefetchStatus(taskId: String): CatalogPrefetchTask = parsePrefetch(request("/v1/catalog/prefetch/${URLEncoder.encode(taskId, "UTF-8")}"))

    fun version(id: Long, sourceKey: String? = null): CatalogVersion {
        val suffix = sourceKey?.takeIf { it.isNotBlank() && it != "catalog" }?.let {
            "?source=" + URLEncoder.encode(it, "UTF-8")
        }.orEmpty()
        val item = request("/v1/catalog/books/$id/version$suffix")
        return CatalogVersion(
            bookId = item.getLong("bookId"),
            latestChapterId = item.optLong("latestChapterId"),
            chapterCount = item.optLong("chapterCount"),
            remoteRevision = (item.opt("remoteRevision") as? String).orEmpty(),
            lastUpdate = item.optString("lastUpdateAt"),
            latestChapter = item.optString("latestChapter"),
            sourceKey = item.opt("sourceKey") as? String,
            externalBookId = item.opt("externalBookId") as? String
        )
    }

    fun startUpdate(book: Book, target: CatalogVersion? = null): CatalogContentTask {
        val chapters = JSONArray()
        book.chapters.forEachIndexed { index, chapter ->
            chapters.put(JSONObject()
                .put("chapterId", chapter.id)
                .put("index", index)
                .put("title", chapter.title)
                .put("bodySha256", syncSha256(BookImporter.normalizeChapterBody(chapter.body))))
        }
        val body = JSONObject()
            .put("fromRevision", book.activeRevision ?: "")
            .put("targetRevision", target?.remoteRevision ?: book.remoteLatestVersion ?: "")
            .put("chapters", chapters)
        val source = book.catalogSourceKey?.let { "?source=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
        return parseTask(request("/v1/catalog/books/${book.catalogBookId}/update-plan$source", "POST", body))
    }

    fun startBundle(id: Long, sourceKey: String? = null): CatalogContentTask {
        val suffix = sourceKey?.takeIf { it.isNotBlank() && it != "catalog" }?.let {
            "?source=" + URLEncoder.encode(it, "UTF-8")
        }.orEmpty()
        return parseTask(request("/v1/catalog/books/$id/bundle$suffix", "POST"))
    }

    fun startContent(id: Long, sourceKey: String? = null): CatalogContentTask {
        val suffix = sourceKey?.takeIf { it.isNotBlank() && it != "catalog" }?.let {
            "?source=" + URLEncoder.encode(it, "UTF-8")
        }.orEmpty()
        val value = request("/v1/catalog/books/$id/content$suffix", "POST")
        val task = parseTask(value)
        // Older catalog servers omit the failure details in POST responses.
        return if (task.state == "failed" && task.kind == null) status(task.taskId) else task
    }

    fun status(taskId: String): CatalogContentTask = parseTask(request("/v1/catalog/content/$taskId"))

    /** Returns false while the relay is preparing the ZIP (HTTP 202). */
    fun download(task: CatalogContentTask, target: File, onBytes: (Long) -> Unit = {}): Boolean {
        require(task.done) { "正文尚未打包" }
        if (task.kind == "content.update") {
            require(task.expiresAt > System.currentTimeMillis() / 1000) { "更新任务已过期，请重新检查" }
            require(task.sha256?.matches(Regex("[a-fA-F0-9]{64}")) == true &&
                task.bytes != null && task.bytes in 1L..MAX_PACKAGE.toLong()) { "目录服务未返回有效的更新包校验信息" }
        }
        if(task.bytes!=null && target.length()>task.bytes)target.delete()
        var offset=if(task.sha256!=null && task.bytes!=null)target.length() else 0L
        fun hashFile():String {
            val digest=MessageDigest.getInstance("SHA-256")
            target.inputStream().use{input->val buffer=ByteArray(65536);while(true){val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)}}
            return digest.digest().joinToString(""){"%02x".format(it)}
        }
        if(offset>0 && offset==task.bytes) {
            if(hashFile().equals(task.sha256,true)){onBytes(offset);return true}
            target.delete();offset=0
        }
        val connection=(URL("${baseUrl.trimEnd('/')}/v1/catalog/content/${task.taskId}/download").openConnection() as HttpURLConnection).apply {
            connectTimeout=10000;readTimeout=30000;instanceFollowRedirects=false
            setRequestProperty("Accept","application/zip");setRequestProperty("Accept-Encoding","identity")
            if(offset>0){setRequestProperty("Range","bytes=$offset-");setRequestProperty("If-Range","\"${task.sha256}\"")}
        }
        try {
            val status=connection.responseCode
            if(status==202)return false
            if(status !in listOf(200,206))throw httpError(connection,status,"正文下载")
            val append=status==206
            if(append) {
                val expected="bytes $offset-${(task.bytes ?: 0)-1}/${task.bytes}"
                require(connection.getHeaderField("Content-Range")==expected){"导出包断点范围不匹配"}
            } else offset=0
            val length=connection.contentLengthLong
            require(length<=MAX_PACKAGE){"正文包过大"}
            var total=offset
            connection.inputStream.use{input->java.io.FileOutputStream(target,append).use{output->
                val buffer=ByteArray(65536)
                while(true){
                    if(Thread.currentThread().isInterrupted)throw InterruptedIOException("下载已暂停")
                    val read=input.read(buffer);if(read<0)break;total+=read
                    require(total<=MAX_PACKAGE){"正文包过大"}
                    output.write(buffer,0,read);onBytes(total)
                }
                output.fd.sync()
            }}
            if(total==0L || (length>=0 && total-offset!=length) || (task.bytes!=null && total!=task.bytes))throw IOException("导出包下载中断，将继续下载")
            task.sha256?.let { expected ->
                if(!hashFile().equals(expected,true)){target.delete();throw IOException("导出包校验失败，将重新下载")}
            }
            return true
        } finally {connection.disconnect()}
    }

    private fun request(path: String, method: String = "GET", body: JSONObject? = null): JSONObject {
        val url = baseUrl.trimEnd('/') + path
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 15_000; readTimeout = 180_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            if (method == "POST") {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                val bytes = (body?.toString() ?: "").toByteArray(Charsets.UTF_8)
                setRequestProperty("Content-Length", bytes.size.toString())
                outputStream.use { it.write(bytes) }
            }
        }
        return try {
            val c = connection
            val status = c.responseCode
            if (status !in 200..299) throw httpError(c, status, "目录服务")
            c.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally { connection.disconnect() }
    }

    private fun httpError(connection: HttpURLConnection, status: Int, stage: String): CatalogHttpException {
        val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
            val buffer = CharArray(4096)
            var length = 0
            while (length < buffer.size) {
                val read = reader.read(buffer, length, buffer.size - length)
                if (read <= 0) break
                length += read
            }
            String(buffer, 0, length).trim()
        }.orEmpty()
        return httpError(status, stage, detail)
    }

    private fun httpError(status: Int, stage: String, detail: String): CatalogHttpException {
        val json = if (detail.startsWith("{")) runCatching { JSONObject(detail) }.getOrNull() else null
        val code = (json?.opt("code") as? String)?.takeIf { it.isNotBlank() }
        val safeDetail = when (code) {
            "manifest_unavailable" -> "章节目录暂不可用，请稍后重试"
            "book_not_found" -> "在线书籍不存在"
            "chapter_not_found" -> "章节不在当前目录中"
            "body_too_large" -> "章节正文超过大小限制"
            "parse_failed" -> "章节正文解析失败"
            "source_rejected", "source_google_redirect" -> "当前书源未向中转提供正文。可在书架的书籍菜单中选择「切换来源」。"
            "source_unavailable", "source_http" -> "书源暂时未能返回正文，请稍后重试。"
            else -> json?.optString("error") ?: detail.takeUnless { it.startsWith("{") }.orEmpty()
        }.take(240)
        val message = "$stage HTTP $status" + if (safeDetail.isBlank() || safeDetail.startsWith("<")) "" else "：$safeDetail"
        return CatalogHttpException(status, code, message)
    }

    private fun parsePrefetch(value: JSONObject): CatalogPrefetchTask = CatalogPrefetchTask(
        taskId = value.getString("taskId"), bookId = value.getLong("bookId"),
        sourceKey = value.optString("sourceKey").takeIf { it.isNotBlank() },
        state = value.optString("state", "queued"),
        total = value.optInt("total"), completed = value.optInt("completed"), failed = value.optInt("failed")
    )

    companion object {
        const val BASE_URL = "http://120.48.49.190"
        const val MAX_PACKAGE = 64 * 1024 * 1024
        fun parseBook(item: JSONObject) = CatalogBook(
            id = item.optLong("bookId", item.optLong("id")), title = item.optString("title"), author = item.optString("author", "未知作者"),
            category = item.optString("category", "未分类"), status = item.optString("status", ""),
            words = item.optLong("words"), chapterNo = item.optLong("chapter_no"),
            lastUpdate = item.optString("last_update_at"), latestChapter = item.optString("latest_chapter"),
            latestChapterId = item.optLong("latest_chapter_id"),
            // The selected source belongs to the local book record. Search
            // results never import a catalog-side source choice.
            sourceKey = null,
            matchState = item.optString("matchState").takeIf { it.isNotBlank() },
            sources = item.optJSONArray("sources")?.let { values ->
                List(values.length()) { index ->
                    val source = values.getJSONObject(index)
                    CatalogSource(
                        source.optString("sourceKey"),
                        source.optString("externalBookId"),
                        source.optString("sourceTitle"),
                        source.optString("sourceAuthor"),
                        source.optString("bindingState", "candidate"),
                        source.optBoolean("isPreferred"),
                        source.optString("lastUpdateAt").takeIf { it.isNotBlank() },
                        source.optString("displayName").takeIf { it.isNotBlank() }
                            ?: source.optString("sourceKey"),
                        source.optBoolean("available", source.optString("bindingState") == "confirmed"),
                        source.optBoolean("enabled", true)
                    )
                }
            }.orEmpty()
        )
        fun parseTask(item: JSONObject) = CatalogContentTask(
            taskId = item.optString("taskId", item.optString("id")).also {
                require(it.matches(Regex("[A-Za-z0-9-]{1,80}"))) { "目录服务未返回有效任务编号" }
            },
            state = item.optString("state", "queued"), message = item.opt("error") as? String,
            downloadUrl = item.opt("downloadUrl") as? String,
            kind = item.opt("kind") as? String,
            plan = item.optJSONObject("plan"),
            sha256 = item.optString("sha256").takeIf { it.isNotBlank() },
            bytes = item.optLong("bytes").takeIf { it > 0L },
            expiresAt = item.optLong("expiresAt"),
            phase = item.opt("phase") as? String
        )
    }
}

/** Validates the relay ZIP before passing server-split TXT to the reader. */
object ContentPackageImporter {
    fun import(packageFile: File, source: CatalogBook): Book = ZipFile(packageFile).use { zip ->
        fun read(name: String, limit: Int): ByteArray {
            val entry = zip.getEntry(name) ?: error("正文包缺少 $name")
            require(!entry.isDirectory) { "正文包内文件无效" }
            return zip.getInputStream(entry).use { BookImporter.readLimited(it, limit) }
        }
        val manifest = JSONObject(read("manifest.json", 32 * 1024).toString(Charsets.UTF_8))
        require(manifest.getLong("bookId") == source.id) { "正文包与所选书籍不匹配" }
        val text = read("book.txt", CatalogClient.MAX_PACKAGE)
        val digest = MessageDigest.getInstance("SHA-256").digest(text).joinToString("") { "%02x".format(it) }
        require(digest.equals(manifest.getString("sha256"), ignoreCase = true)) { "正文校验失败，请重新下载" }
        val book = BookImporter.parseCatalogText(source, text)
        require(book.chapters.size == manifest.getInt("chapters")) { "正文包的章节数量不匹配" }
        val revision = manifest.optString("version").takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: digest
        require(revision == digest) { "正文版本与校验值不匹配" }
        book.copy(activeRevision = revision,
            remoteLatestVersion = (manifest.opt("catalogRevision") as? String)?.takeIf { it.startsWith("catalog-v1:${source.id}:") },
            remoteLatestChapterId = manifest.optLong("latestChapterId", source.latestChapterId))
    }

    fun importUpdate(packageFile: File, current: Book, plan: OnlineUpdatePlan): Book = ZipFile(packageFile).use { zip ->
        val manifest = JSONObject(read(zip, "manifest.json", 2 * 1024 * 1024).toString(Charsets.UTF_8))
        require(manifest.getInt("schema_version") == 2 && manifest.getString("kind") == "content.update") { "不是在线书籍更新包" }
        require(manifest.getLong("bookId") == current.catalogBookId && plan.bookId == current.catalogBookId) { "更新包与本地书籍不匹配" }
        require(manifest.getString("fromRevision") == current.activeRevision && plan.fromRevision == current.activeRevision &&
            manifest.getString("toRevision") == plan.toRevision && manifest.getString("remoteRevision") == plan.remoteRevision &&
            manifest.getBoolean("appendOnly") == plan.appendOnly && plan.expiresAt > System.currentTimeMillis() / 1000) {
            "更新包版本已变化或过期，请重新检查更新"
        }
        val oldChapters = current.chapters.associateBy { it.id }
        val entries = manifest.getJSONArray("chapters")
        require(entries.length() in 1..2000) { "更新包章节数量无效" }
        val targetIds = mutableSetOf<String>()
        val occurrences = mutableMapOf<String, Int>()
        val ordered = ArrayList<Chapter>(entries.length())
        var chars = 0
        for (i in 0 until entries.length()) {
            val item = entries.getJSONObject(i)
            val id = item.getString("chapterId")
            val title = item.getString("title")
            val expectedHash = item.getString("bodySha256")
            require(item.getInt("index") == i && targetIds.add(id)) { "更新包章节顺序校验失败" }
            val identity = syncSha256("$title\n$expectedHash")
            val occurrence = (occurrences[identity] ?: 0) + 1
            occurrences[identity] = occurrence
            require(id == "online:catalog:${plan.bookId}:chapter:sha256:$identity:$occurrence") { "更新包章节身份无效" }
            val bodyEntry = item.opt("bodyEntry") as? String
            val body = if (bodyEntry != null) {
                BookImporter.normalizeChapterBody(read(zip, bodyEntry, MAX_UPDATE_CHAPTER).toString(Charsets.UTF_8))
            } else {
                oldChapters[id]?.body ?: error("更新包缺少章节正文")
            }
            require(body.isNotBlank() && syncSha256(BookImporter.normalizeChapterBody(body)) == expectedHash) { "更新章节校验失败" }
            chars += title.length + body.length
            require(chars <= 12_000_000) { "更新后正文超过本地容量限制" }
            ordered += Chapter(id, title, body)
        }
        val deletes = manifest.getJSONArray("deletedChapterIds")
        require(List(deletes.length()) { deletes.getString(it) }.toSet() == oldChapters.keys - targetIds) { "更新包删除列表不匹配" }
        require(!plan.appendOnly || ordered.take(current.chapters.size) == current.chapters) {
            "旧章节发生变化，不能自动应用更新"
        }
        current.copy(chapters = ordered, activeRevision = plan.toRevision,
            remoteLatestVersion = plan.remoteRevision,
            remoteLatestChapterId = manifest.optLong("latestChapterId", current.remoteLatestChapterId),
            subtitle = "${ordered.size} 章 · 在线同步")
    }

    private fun read(zip: ZipFile, name: String, limit: Int): ByteArray {
        require(name.matches(Regex("[A-Za-z0-9_./-]{1,240}")) && !name.contains("..")) { "正文包文件名无效" }
        val entry = zip.getEntry(name) ?: error("正文包缺少 $name")
        require(!entry.isDirectory) { "正文包内文件无效" }
        return zip.getInputStream(entry).use { BookImporter.readLimited(it, limit) }
    }

    private const val MAX_UPDATE_CHAPTER = 1 * 1024 * 1024
}

internal fun syncSha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

data class CatalogVersion(
    val bookId: Long,
    val latestChapterId: Long,
    val chapterCount: Long,
    val remoteRevision: String,
    val lastUpdate: String,
    val latestChapter: String,
    val sourceKey: String? = null,
    val externalBookId: String? = null
)
