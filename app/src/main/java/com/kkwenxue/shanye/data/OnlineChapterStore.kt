package com.kkwenxue.shanye.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Two network slots, with one reserved for interactive reading. */
internal object ChapterRequests {
    private val all = Semaphore(2)
    private val background = Semaphore(1)
    private val foreground = AtomicInteger()
    suspend fun <T> run(interactive: Boolean, block: suspend () -> T): T {
        if (interactive) {
            foreground.incrementAndGet()
            try { return all.withPermit { block() } } finally { foreground.decrementAndGet() }
        }
        return background.withPermit {
            while (foreground.get() > 0) delay(10)
            all.withPermit { block() }
        }
    }
}

/** Verified file bodies live outside Book. A manifest row alone never counts as a body cache. */
class OnlineChapterStore(context: Context, private val maxCacheBytes: Long = 512L * 1024 * 1024) {
    private val context = context.applicationContext
    private val root = File(this.context.filesDir, "online-chapters").apply { mkdirs() }

    /** Refresh a stale source manifest and persist its new revision locally. */
    suspend fun refreshManifest(book: Book, client: CatalogClient = CatalogClient()): Book {
        val catalogBookId = requireNotNull(book.catalogBookId) { "书籍未关联在线书库" }
        val sourceKey = effectiveSourceKey(book)
        val manifest = runInterruptible(Dispatchers.IO) {
            client.completeManifest(catalogBookId, sourceKey)
        }
        val chapters = manifest.chapters.sortedBy { it.index }.map { ref ->
            Chapter(
                "online:catalog:$catalogBookId:chapter:${ref.chapterId}",
                ref.title,
                "",
                ref.bodySha256
            )
        }
        val updated = book.copy(
            chapters = chapters,
            subtitle = "${chapters.size} 章 · 在线目录",
            activeRevision = manifest.revision,
            remoteLatestVersion = manifest.revision,
            remoteSource = sourceKey ?: book.remoteSource
        )
        runInterruptible(Dispatchers.IO) {
            BookDatabase(context).use { it.save(updated) }
        }
        return updated
    }

    suspend fun load(book: Book, chapterIndex: Int, client: CatalogClient = CatalogClient(), interactive: Boolean = true): Book {
        val sourceKey = effectiveSourceKey(book)
        val requestBook = if (book.catalogSourceKey == sourceKey) book
            else book.copy(remoteSource = sourceKey ?: book.remoteSource)
        val chapter = requestBook.chapters.getOrNull(chapterIndex) ?: error("章节不在目录中")
        if (requestBook.catalogBookId == null || chapter.body.isNotBlank()) return requestBook
        val key = syncSha256("${requestBook.id}:${sourceKey.orEmpty()}:${chapter.id}")
        val lock = locks.getOrPut(key) { Mutex() }
        val local = lock.withLock {
            runInterruptible(Dispatchers.IO) { readCached(requestBook, chapter, key) }
        }
        // Don't hold the chapter lock while waiting for a background network slot.
        // If the reader turns the page first, it can fetch using its reserved slot.
        val body = local ?: ChapterRequests.run(interactive) {
            lock.withLock {
                runInterruptible(Dispatchers.IO) { readCached(requestBook, chapter, key) }
                    ?: fetchAndCache(requestBook, chapter, key, sourceKey, client)
            }
        }
        return requestBook.copy(chapters = requestBook.chapters.mapIndexed { index, item ->
            if (index == chapterIndex) item.copy(body = body) else item
        })
    }

    private suspend fun fetchAndCache(
        book: Book,
        chapter: Chapter,
        key: String,
        sourceKey: String?,
        client: CatalogClient
    ): String {
        val chapterId = chapter.id.substringAfter(":chapter:", "").substringBefore(":")
            .toLongOrNull() ?: chapter.id.substringAfter(":source:", "").toLongOrNull()
            ?: error("章节身份无效")
        var lastError: Exception? = null
        for (attempt in 0 until MAX_FETCH_ATTEMPTS) {
            try {
                val content = runInterruptible(Dispatchers.IO) {
                    client.chapter(
                        requireNotNull(book.catalogBookId),
                        chapterId,
                        revision = book.activeRevision,
                        sourceKey = sourceKey
                    ) ?: error("章节正文未返回")
                }
                return runInterruptible(Dispatchers.IO) {
                    require(
                        content.bookId == book.catalogBookId &&
                            chapterIdsEquivalent(
                                chapter.id,
                                content.chapterId,
                                book.catalogBookId,
                                chapterId
                            ) &&
                            (content.sourceKey.isNullOrBlank() ||
                                sourceKey.isNullOrBlank() ||
                                content.sourceKey == sourceKey)
                    ) { "章节身份不匹配" }
                    require(content.revision == book.activeRevision) { "章节目录版本已变化，请返回书架刷新" }
                    require(
                        content.bytes in 1..(2L * 1024 * 1024) &&
                            content.body.toByteArray(Charsets.UTF_8).size.toLong() == content.bytes
                    ) { "章节大小校验失败" }
                    require(
                        syncSha256(content.body) == content.sha256 &&
                            (chapter.bodySha256 == null || chapter.bodySha256 == content.sha256)
                    ) { "章节正文校验失败" }
                    val file = File(root, "$key.txt")
                    val temp = File(root, "$key-${UUID.randomUUID()}.tmp")
                    try {
                        temp.outputStream().use { it.write(content.body.toByteArray(Charsets.UTF_8)); it.fd.sync() }
                        check(temp.renameTo(file)) { "无法保存章节缓存" }
                        BookDatabase(context).use { db ->
                            // A concurrent manifest update may have invalidated this request.
                            val current = db.load(book.id).firstOrNull()
                            require(current == null || current.activeRevision == book.activeRevision) {
                                "章节目录已更新，请重新打开"
                            }
                            db.saveChapterCache(
                                book.id,
                                chapter.id,
                                book.activeRevision.orEmpty(),
                                file.name,
                                content.bytes,
                                content.sha256,
                                content.etag,
                                sourceKey.orEmpty()
                            )
                        }
                        trimCache(setOf(file.name))
                    } finally {
                        temp.delete()
                    }
                    content.body
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                if (!isRetryableFetchError(error) || attempt == MAX_FETCH_ATTEMPTS - 1) throw error
                delay(FETCH_RETRY_DELAYS[attempt])
            }
        }
        throw lastError ?: error("章节下载失败")
    }

    private fun isRetryableFetchError(error: Exception): Boolean {
        val message = error.message.orEmpty()
        return !message.contains("没有这本书") &&
            !message.contains("章节不存在") &&
            !message.contains("来源章节不存在") &&
            !message.contains("章节不在当前目录中") &&
            !message.contains("章节身份无效") &&
            !message.contains("章节目录已更新") &&
            !message.contains("章节目录版本已变化") &&
            !message.contains("刷新目录") &&
            !message.contains("HTTP 409")
    }

    /** Session-scoped prefetch for reading and playback, independent of offline download jobs. */
    internal suspend fun prefetchAdjacent(
        book: Book,
        currentIndex: Int,
        client: CatalogClient = CatalogClient(),
        onLoaded: (Int, Chapter) -> Unit = { _, _ -> }
    ) {
        if (!book.isOnlineCatalogBook || currentIndex !in book.chapters.indices) return
        for (index in listOf(currentIndex + 1, currentIndex + 2, currentIndex - 1)) {
            val ref = book.chapters.getOrNull(index) ?: continue
            if (ref.body.isNotBlank()) continue
            val chapter = try {
                withContext(Dispatchers.IO) {
                    load(book, index, client, interactive = false).chapters[index]
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A speculative failure must not interrupt the current chapter.
                // Opening the target chapter still uses the normal load/retry path.
                Log.d("OnlineChapterStore", "Adjacent prefetch failed: ${ref.id}", error)
                continue
            }
            withContext(Dispatchers.Main.immediate) { onLoaded(index, chapter) }
        }
    }

    private fun effectiveSourceKey(book: Book): String? {
        book.catalogSourceKey?.let { return it }
        return BookDatabase(context).use { db ->
            db.onlineSource(book.id)?.takeUnless { it.isBlank() || it == "catalog" }
        } ?: "suduguu"
    }

    internal fun sourceKey(book: Book): String = effectiveSourceKey(book).orEmpty()

    /**
     * Old catalog clients used the source site's chapter ID in the local
     * chapter key, while the source-scoped API uses the catalog's internal
     * chapter ID. During the migration both forms can legitimately refer to
     * the same response. Compare the numeric chapter component instead of
     * requiring one exact serialized ID.
     */
    private fun chapterIdsEquivalent(
        expected: String,
        actual: String,
        bookId: Long,
        requestedId: Long
    ): Boolean {
        if (expected == actual) return true
        val prefix = "online:catalog:$bookId:chapter:"

        fun numericId(value: String): Long? {
            if (!value.startsWith(prefix)) return null
            return value.removePrefix(prefix)
                .removePrefix("source:")
                .substringBefore(':')
                .toLongOrNull()
        }

        val expectedId = numericId(expected)
        val actualId = numericId(actual)
        return expectedId != null && actualId != null &&
            expectedId == actualId && (expectedId == requestedId || actualId == requestedId)
    }

    private fun readCached(book: Book, chapter: Chapter, key: String): String? {
        return BookDatabase(context).use { db ->
            val sourceKey = book.catalogSourceKey.orEmpty()
            val cache = db.latestChapterCache(book.id, chapter.id, sourceKey) ?: return@use null
            val file = File(root, cache.path).takeIf { it.isFile } ?: File(root, "$key.txt")
            if (!file.isFile) { db.deleteChapterCache(book.id, chapter.id, sourceKey); return@use null }
            val bytes = file.readBytes()
            val valid = bytes.size.toLong() == cache.bytes && bytes.size <= 2 * 1024 * 1024 &&
                syncSha256(bytes.toString(Charsets.UTF_8)) == cache.sha256 &&
                (chapter.bodySha256 == null || chapter.bodySha256 == cache.sha256)
            if (!valid) {
                file.delete(); db.deleteChapterCache(book.id, chapter.id, sourceKey); return@use null
            }
            file.setLastModified(System.currentTimeMillis())
            db.touchChapterCache(book.id, chapter.id, book.activeRevision.orEmpty(), sourceKey)
            bytes.toString(Charsets.UTF_8)
        }
    }

    fun cached(book: Book,index: Int): Chapter? {
        val chapter=book.chapters.getOrNull(index) ?: return null
        if(chapter.body.isNotBlank())return chapter
        val body=readCached(book,chapter,syncSha256("${book.id}:${book.catalogSourceKey.orEmpty()}:${chapter.id}")) ?: return null
        return chapter.copy(body=body)
    }

    fun invalidate(bookId: String, chapterId: String, sourceKey: String = "") {
        BookDatabase(context).use { it.deleteChapterCache(bookId, chapterId, sourceKey) }
        File(root, syncSha256("$bookId:$sourceKey:$chapterId") + ".txt").delete()
    }
    fun protect(bookId: String, chapterId: String, flag: Int=1, sourceKey: String = "") = BookDatabase(context).use { it.setChapterCacheProtected(bookId, chapterId, true,flag,sourceKey) }
    fun unprotect(bookId: String, chapterId: String, flag: Int=1, sourceKey: String = "") = BookDatabase(context).use { it.setChapterCacheProtected(bookId, chapterId, false,flag,sourceKey) }

    internal fun trimCache(keep: Set<String> = emptySet()) = synchronized(trimLock) {
        val files = root.listFiles { file -> file.isFile && file.extension == "txt" }.orEmpty()
        var bytes = files.sumOf { it.length() }
        BookDatabase(context).use { db ->
            val protected = db.protectedCachePaths() + keep
            for (file in files.sortedBy { it.lastModified() }) {
                if (bytes <= maxCacheBytes) break
                if (file.name in protected) continue
                val size = file.length()
                if (file.delete()) { bytes -= size; db.deleteChapterCachePath(file.name) }
            }
        }
    }
    companion object {
        private const val MAX_FETCH_ATTEMPTS = 4
        private val FETCH_RETRY_DELAYS = longArrayOf(1_000L, 2_000L, 4_000L)
        private val locks = ConcurrentHashMap<String, Mutex>()
        private val trimLock = Any()
    }
}
