package com.kkwenxue.shanye.data

import android.content.Context
import android.os.SystemClock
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
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class ChapterManifestChanged(message: String) : IllegalStateException(message)

internal fun Exception.needsChapterManifestRefresh(): Boolean = when (this) {
    is ChapterManifestChanged -> true
    is CatalogHttpException -> !isUpstreamFailure &&
        (code == "stale_revision" || code == "chapter_not_found" ||
            (code == null && (status == 404 || status == 409)))
    else -> false
}

internal fun Exception.isTransientChapterFailure(): Boolean = when (this) {
    is CatalogHttpException -> isUpstreamFailure || status == 408 || status == 429 || status in 500..599
    is IOException -> true
    else -> false
}

internal fun Book.findChapter(ref: Chapter): Int =
    chapters.indexOfFirst { it.id == ref.id }.takeIf { it >= 0 }
        ?: chapters.indices.singleOrNull { chapters[it].title == ref.title } ?: -1

internal fun Book.withManifest(manifest: CatalogManifest, sourceKey: String?): Book = copy(
    chapters = manifest.chapters.map { ref ->
        Chapter("online:catalog:$catalogBookId:chapter:${ref.chapterId}", ref.title, "", ref.bodySha256)
    },
    subtitle = "${manifest.chapters.size} 章 · 在线目录",
    activeRevision = manifest.revision,
    remoteLatestVersion = manifest.revision,
    remoteSource = sourceKey ?: remoteSource
)

internal fun Book.hasSameChapterManifest(other: Book): Boolean =
    activeRevision == other.activeRevision && catalogSourceKey == other.catalogSourceKey &&
        chapters.size == other.chapters.size && chapters.indices.all { index ->
            val first = chapters[index]
            val second = other.chapters[index]
            first.id == second.id && first.title == second.title && first.bodySha256 == second.bodySha256
        }

private class ChapterCooldowns<K, V>(private val durationMs: Long) {
    private val entries = LinkedHashMap<K, Pair<Long, V>>()

    @Synchronized fun get(key: K): V? {
        val (expiresAt, value) = entries[key] ?: return null
        if (expiresAt > SystemClock.elapsedRealtime()) return value
        entries.remove(key)
        return null
    }

    @Synchronized fun set(key: K, value: V) {
        val now = SystemClock.elapsedRealtime()
        entries.values.removeAll { it.first <= now }
        entries.remove(key)
        entries[key] = (now + durationMs) to value
        if (entries.size > 1024) entries.remove(entries.keys.first())
    }

    @Synchronized fun clear(key: K) { entries.remove(key) }
}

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
class OnlineChapterStore internal constructor(
    context: Context,
    private val maxCacheBytes: Long,
    private val directSource: DirectChapterSource
) {
    constructor(context: Context, maxCacheBytes: Long = 512L * 1024 * 1024) :
        this(context, maxCacheBytes, DirectChapterSource())
    private val context = context.applicationContext
    private val root = File(this.context.filesDir, "online-chapters").apply { mkdirs() }

    /** Refresh a stale source manifest and persist it only if the local snapshot still matches. */
    suspend fun refreshManifest(book: Book, client: CatalogClient = CatalogClient(), force: Boolean = false): Book {
        val catalogBookId = requireNotNull(book.catalogBookId) { "书籍未关联在线书库" }
        val sourceKey = runInterruptible(Dispatchers.IO) { effectiveSourceKey(book) }
        val key = "${client.endpointKey}:${book.id}:${sourceKey.orEmpty()}"
        val lock = manifestLocks[(key.hashCode() and Int.MAX_VALUE) % manifestLocks.size]
        val snapshotKey = key to book.activeRevision
        return lock.withLock {
            val current = runInterruptible(Dispatchers.IO) { BookDatabase(context).use { it.load(book.id).firstOrNull() } }
            if (current != null && !current.hasSameChapterManifest(book)) return@withLock current
            if (!force && unchangedManifests.get(snapshotKey) != null) return@withLock current ?: book
            val manifest = runInterruptible(Dispatchers.IO) { client.completeManifest(catalogBookId, sourceKey) }
            val updated = (current ?: book).withManifest(manifest, sourceKey)
            val result = runInterruptible(Dispatchers.IO) {
                BookDatabase(context).use { it.saveRefreshedManifest(current ?: book, updated) }
            }
            if (result.hasSameChapterManifest(book)) unchangedManifests.set(snapshotKey, Unit)
            else unchangedManifests.clear(snapshotKey)
            result
        }
    }

    suspend fun load(
        book: Book,
        chapterIndex: Int,
        client: CatalogClient = CatalogClient(),
        interactive: Boolean = true,
        force: Boolean = false,
        retryTransient: Boolean = true
    ): Book {
        val sourceKey = runInterruptible(Dispatchers.IO) { effectiveSourceKey(book) }
        val requestBook = if (book.catalogSourceKey == sourceKey) book
            else book.copy(remoteSource = sourceKey ?: book.remoteSource)
        val chapter = requestBook.chapters.getOrNull(chapterIndex) ?: error("章节不在目录中")
        if (requestBook.catalogBookId == null || chapter.body.isNotBlank()) return requestBook
        val key = syncSha256("${requestBook.id}:${sourceKey.orEmpty()}:${chapter.id}")
        val lock = locks.getOrPut(key) { Mutex() }
        val local = lock.withLock {
            runInterruptible(Dispatchers.IO) { readCached(requestBook, chapter, key, requireCurrent = true) }
        }
        // Don't hold the chapter lock while waiting for a background network slot.
        // If the reader turns the page first, it can fetch using its reserved slot.
        val body = local ?: ChapterRequests.run(interactive) {
            lock.withLock {
                runInterruptible(Dispatchers.IO) { readCached(requestBook, chapter, key, requireCurrent = true) }
                    ?: fetchAndCache(requestBook, chapter, chapterIndex, key, sourceKey, client, retryTransient, force)
            }
        }
        return requestBook.copy(chapters = requestBook.chapters.mapIndexed { index, item ->
            if (index == chapterIndex) item.copy(body = body) else item
        })
    }

    internal suspend fun loadWithManifestRecovery(
        book: Book,
        index: Int,
        client: CatalogClient = CatalogClient(),
        interactive: Boolean = true,
        force: Boolean = false
    ): Pair<Book, Int> {
        try {
            return load(book, index, client, interactive, force, retryTransient = interactive) to index
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!error.needsChapterManifestRefresh()) throw error
            val previous = book.chapters[index]
            val refreshed = refreshManifest(book, client, force)
            val remapped = refreshed.findChapter(previous)
            if (remapped < 0) error("目录更新后找不到原章节")
            val next = refreshed.chapters[remapped]
            if (refreshed.activeRevision == book.activeRevision && refreshed.catalogSourceKey == book.catalogSourceKey &&
                next.id == previous.id && next.bodySha256 == previous.bodySha256
            ) throw error
            return load(refreshed, remapped, client, interactive, force, retryTransient = interactive) to remapped
        }
    }

    private data class ChapterDownload(val content: CatalogChapterContent, val directRef: CatalogClient.DirectChapterRef? = null)

    private suspend fun fetchAndCache(
        book: Book,
        chapter: Chapter,
        chapterIndex: Int,
        key: String,
        sourceKey: String?,
        client: CatalogClient,
        retryTransient: Boolean,
        force: Boolean
    ): String {
        val catalogBookId = requireNotNull(book.catalogBookId)
        val chapterId = chapter.id.substringAfter(":chapter:", "").substringBefore(":")
            .toLongOrNull() ?: chapter.id.substringAfter(":source:", "").toLongOrNull()
            ?: error("章节身份无效")
        val failureKey = Triple(client.endpointKey, key, book.activeRevision)
        if (!force) upstreamFailures.get(failureKey)?.let { throw it }
        val download = fetchChapter(book, chapter, chapterId, chapterIndex, sourceKey, client, failureKey, retryTransient)
        val content = download.content
        return runInterruptible(Dispatchers.IO) {
            if (content.bookId != catalogBookId ||
                !chapterIdsEquivalent(chapter.id, content.chapterId, catalogBookId, chapterId) ||
                (!content.sourceKey.isNullOrBlank() && !sourceKey.isNullOrBlank() && content.sourceKey != sourceKey)
            ) throw ChapterManifestChanged("章节身份不匹配")
            if (content.revision != book.activeRevision) {
                throw ChapterManifestChanged("章节目录版本已变化，请返回书架刷新")
            }
            val bytes = content.body.toByteArray(Charsets.UTF_8)
            require(content.bytes in 1..DirectChapterSource.MAX_BODY_BYTES.toLong() && bytes.size.toLong() == content.bytes) {
                "章节大小校验失败"
            }
            require(syncSha256(content.body) == content.sha256) { "章节正文校验失败" }
            val expectedHash = chapter.bodySha256 ?: download.directRef?.bodySha256
            if (expectedHash != null && expectedHash != content.sha256) {
                throw ChapterManifestChanged("章节正文与目录不一致")
            }
            val file = File(root, "$key.txt")
            val temp = File(root, "$key-${UUID.randomUUID()}.tmp")
            try {
                temp.outputStream().use { it.write(bytes); it.fd.sync() }
                BookDatabase(context).use { db ->
                    val sql = db.writableDatabase
                    sql.beginTransaction()
                    try {
                        // A manifest may have changed while the HTTP request was running.
                        ensureCurrentManifest(db, book)
                        if (download.directRef != null) ensureDirectBinding(db, book, chapter, chapterIndex)
                        check(temp.renameTo(file)) { "无法保存章节缓存" }
                        db.saveChapterCache(
                            book.id, chapter.id, book.activeRevision.orEmpty(), file.name,
                            content.bytes, content.sha256, content.etag, sourceKey.orEmpty()
                        )
                        sql.setTransactionSuccessful()
                    } finally {
                        sql.endTransaction()
                    }
                }
                trimCache(setOf(file.name))
            } finally {
                temp.delete()
            }
            content.body
        }
    }

    private fun ensureCurrentManifest(db: BookDatabase, book: Book) {
        if (!db.chapterManifestIsCurrent(book)) throw ChapterManifestChanged("章节目录已更新，请重新打开")
    }

    private fun ensureDirectBinding(db: BookDatabase, book: Book, chapter: Chapter, chapterIndex: Int) {
        if (!db.directChapterBindingIsCurrent(book, chapter, chapterIndex)) {
            throw ChapterManifestChanged("书源直连的本地章节绑定已变化")
        }
    }

    private suspend fun fetchChapter(
        book: Book,
        chapter: Chapter,
        chapterId: Long,
        chapterIndex: Int,
        sourceKey: String?,
        client: CatalogClient,
        failureKey: Triple<String, String, String?>,
        retryTransient: Boolean
    ): ChapterDownload {
        var attempt = 0
        while (true) {
            try {
                val content = runInterruptible(Dispatchers.IO) {
                    BookDatabase(context).use { db -> ensureCurrentManifest(db, book) }
                    client.chapter(requireNotNull(book.catalogBookId), chapterId,
                        revision = book.activeRevision, sourceKey = sourceKey)
                } ?: error("章节正文未返回")
                upstreamFailures.clear(failureKey)
                return ChapterDownload(content)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is CatalogHttpException && error.isUpstreamFailure) {
                    if (error.permitsDirectChapterSource && sourceKey != null &&
                        DirectChapterSource.supports(sourceKey) && !book.activeRevision.isNullOrBlank()
                    ) {
                        try {
                            val result = runInterruptible(Dispatchers.IO) {
                                fetchDirectChapter(book, chapter, chapterId, chapterIndex, sourceKey, client)
                            }
                            upstreamFailures.clear(failureKey)
                            return result
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (changed: ChapterManifestChanged) {
                            throw changed
                        } catch (failure: Exception) {
                            if (failure.needsChapterManifestRefresh()) throw failure
                            val combined = CatalogHttpException(error.status, error.code,
                                "${error.message} 书源直连也未能下载当前章节。")
                            combined.initCause(failure)
                            upstreamFailures.set(failureKey, combined)
                            throw combined
                        }
                    }
                    upstreamFailures.set(failureKey, error)
                    throw error
                }
                if (!retryTransient || !error.isTransientChapterFailure() || attempt == FETCH_RETRY_DELAYS.size) {
                    throw error
                }
                delay(FETCH_RETRY_DELAYS[attempt++])
            }
        }
    }

    private fun fetchDirectChapter(
        book: Book,
        chapter: Chapter,
        chapterId: Long,
        chapterIndex: Int,
        sourceKey: String,
        client: CatalogClient
    ): ChapterDownload {
        val budget = ChapterDownloadBudget()
        val ref = client.directChapterRef(book, chapter, chapterId, chapterIndex, sourceKey, budget)
        BookDatabase(context).use { ensureDirectBinding(it, book, chapter, chapterIndex) }
        val body = directSource.download(sourceKey, ref.externalBookId, ref.externalChapterId,
            book.title, chapter.title, budget)
        val latest = client.directChapterRef(book, chapter, chapterId, chapterIndex, sourceKey, budget)
        if (latest.externalBookId != ref.externalBookId || latest.externalChapterId != ref.externalChapterId ||
            (ref.bodySha256 != null && latest.bodySha256 != ref.bodySha256)
        ) throw ChapterManifestChanged("书源直连的远程章节绑定已变化")

        return ChapterDownload(CatalogChapterContent(
            bookId = requireNotNull(book.catalogBookId), sourceId = ref.externalChapterId.toLong(),
            chapterId = chapter.id, revision = requireNotNull(book.activeRevision), body = body,
            bytes = body.toByteArray(Charsets.UTF_8).size.toLong(), sha256 = syncSha256(body),
            etag = null, sourceKey = sourceKey
        ), latest)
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
                    load(book, index, client, interactive = false, retryTransient = false).chapters[index]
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

    private fun readCached(book: Book, chapter: Chapter, key: String, requireCurrent: Boolean = false): String? {
        return BookDatabase(context).use { db ->
            if (requireCurrent) ensureCurrentManifest(db, book)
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
        internal const val UPSTREAM_COOLDOWN_MS = 30_000L
        private val upstreamFailures = ChapterCooldowns<Triple<String, String, String?>, CatalogHttpException>(UPSTREAM_COOLDOWN_MS)
        private val unchangedManifests = ChapterCooldowns<Pair<String, String?>, Unit>(UPSTREAM_COOLDOWN_MS)
        private val manifestLocks = Array(32) { Mutex() }
        private val FETCH_RETRY_DELAYS = longArrayOf(1_000L, 2_000L, 4_000L)
        private val locks = ConcurrentHashMap<String, Mutex>()
        private val trimLock = Any()
    }
}
