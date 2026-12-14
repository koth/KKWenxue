package com.kkwenxue.shanye.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class OnlineSyncStatus(
    val state: String,
    val message: String? = null,
    val checkedAt: Long = 0,
    val latestTitle: String? = null,
    val latestCount: Long = 0,
    val newChapters: Long = 0,
    val plan: OnlineUpdatePlan? = null,
    val downloaded: Long = 0,
    val canRollback: Boolean = false
)

data class OnlineSyncJob(
    val bookId: String, val fromRevision: String, val target: String,
    val state: String, val taskId: String? = null, val error: String? = null
)

data class OnlineSyncSettings(val automatic: Boolean, val unmeteredOnly: Boolean)

/** Non-blocking shelf scans share one queue and one in-flight job per book. */
class OnlineLibrarySync(private val context: Context, private val client: CatalogClient = CatalogClient()) {
    private val prefs = context.getSharedPreferences("shanye_online_sync", Context.MODE_PRIVATE)
    private val database = BookDatabase(context.applicationContext)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val mutableSettings = MutableStateFlow(OnlineSyncSettings(
        prefs.getBoolean("automatic_updates", true), prefs.getBoolean("unmetered_only", false)
    ))
    val settings = mutableSettings.asStateFlow()

    fun setSettings(value: OnlineSyncSettings) {
        val previous = settings.value
        prefs.edit().putBoolean("automatic_updates", value.automatic)
            .putBoolean("unmetered_only", value.unmeteredOnly).apply()
        mutableSettings.value = value
        if ((previous.automatic && !value.automatic) ||
            (!previous.unmeteredOnly && value.unmeteredOnly && !onUnmeteredNetwork())) {
            automaticJobs.values.forEach { it.cancel(PolicyPaused()) }
        }
    }

    fun observeNetwork(onAvailable: () -> Unit): () -> Unit {
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var usable = false
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val available = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    (!settings.value.unmeteredOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                if (available && !usable) onAvailable()
                if (!available && usable && settings.value.unmeteredOnly)
                    automaticJobs.values.forEach { it.cancel(PolicyPaused()) }
                usable = available
            }

            override fun onLost(network: Network) { usable = false }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        return { connectivity.unregisterNetworkCallback(callback) }
    }

    fun cancel(bookId: String) {
        running[bookId]?.cancel(UserCancelled())
    }

    private fun onUnmeteredNetwork(): Boolean = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true

    suspend fun postpone(book: Book, plan: OnlineUpdatePlan) = withContext(Dispatchers.IO) {
        val job = database.syncJob(book, plan.remoteRevision) ?: return@withContext
        if (job.state != "needs_confirmation") return@withContext
        database.recordSyncJob(job.copy(state = "postponed"))
        val status = (statuses.value[book.id] ?: database.onlineStatus(book.id))
            .copy(state = "postponed", message = "已选择稍后更新")
        if (database.markOnlineStatus(book.id, status, book)) publish(book.id, status)
    }

    suspend fun rollback(book: Book): Book? = withContext(Dispatchers.IO) {
        val me = currentCoroutineContext()[Job]!!
        check(running.putIfAbsent(book.id, me) == null) { "请先取消或等待当前更新" }
        try {
            database.rollback(book.id)?.also {
                publish(book.id, database.onlineStatus(book.id).copy(state = "rolled_back", message = "已恢复上一版本"))
            }
        } finally {
            running.remove(book.id, me)
        }
    }

    suspend fun sync(
        books: List<Book>,
        retry: Boolean = false,
        confirmed: OnlineUpdatePlan? = null,
        onUpdated: (Book) -> Unit
    ) = supervisorScope {
        books.filter { it.catalogBookId != null && !it.activeRevision.isNullOrBlank() }
            .distinctBy { it.id }.map { shelfBook ->
                async(Dispatchers.IO) {
                    val me = currentCoroutineContext()[Job]!!
                    if (running.putIfAbsent(shelfBook.id, me) != null) return@async
                    if (!retry && confirmed == null) automaticJobs[shelfBook.id] = me
                    try {
                        concurrency.withPermit {
                            val book = database.load(shelfBook.id).firstOrNull() ?: return@withPermit
                            updateOne(book, retry, confirmed)?.let {
                                // Once the database commit succeeds, mirror it even if a
                                // cancellation arrived just as the commit was finishing.
                                withContext(Dispatchers.Main + NonCancellable) { onUpdated(it) }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("OnlineLibrarySync", "无法读取在线书籍同步状态", error)
                        publish(shelfBook.id, OnlineSyncStatus("failed", "无法读取本地同步状态"))
                    } finally {
                        running.remove(shelfBook.id, me)
                        automaticJobs.remove(shelfBook.id, me)
                    }
                }
            }.forEach { job ->
                try { job.await() } catch (_: CancellationException) { currentCoroutineContext().ensureActive() }
            }
    }

    private suspend fun updateOne(book: Book, retry: Boolean, confirmed: OnlineUpdatePlan?): Book? {
        val catalogBookId = book.catalogBookId ?: return null
        val from = book.activeRevision ?: return null
        val source = book.catalogSourceKey ?: database.onlineSource(book.id)
            ?.takeUnless { it.isBlank() || it == "catalog" } ?: "suduguu"
        val cached = database.onlineStatus(book.id)
        var status = OnlineSyncStatus("checking", checkedAt = cached.checkedAt, canRollback = database.hasRollback(book.id))
        var job: OnlineSyncJob? = null
        fun phase(state: String, message: String? = null, snapshot: Book = book, plan: OnlineUpdatePlan? = null) {
            status = status.copy(state = state, message = message, plan = plan)
            if (database.markOnlineStatus(book.id, status, snapshot)) publish(book.id, status)
        }
        fun verified(snapshot: Book) {
            status = status.copy(checkedAt = System.currentTimeMillis(),
                latestTitle = snapshot.chapters.last().title, latestCount = snapshot.chapters.size.toLong())
        }
        fun paused(): Boolean {
            if (settings.value.unmeteredOnly && !onUnmeteredNetwork()) {
                phase("paused", "等待不限流量网络")
                return true
            }
            if (!settings.value.automatic && !retry && confirmed == null) {
                phase("paused", "自动更新已暂停")
                return true
            }
            return false
        }

        try {
            publish(book.id, status)
            // Pin page one as well as subsequent pages. If the catalog advances
            // during pagination, restart the version check once, never mix pages.
            for (attempt in 0..1) {
                val version = try {
                    runInterruptible { client.version(catalogBookId, source) }
                } catch (error: Exception) {
                    if (attempt != 0 || !error.isTransientChapterFailure()) throw error
                    delay(1000)
                    continue
                }
                require(version.bookId == catalogBookId && version.remoteRevision.isNotBlank() &&
                    version.chapterCount in 1L..100000L && (version.sourceKey == null || version.sourceKey == source)) {
                    "目录版本与当前书籍或书源不匹配"
                }
                val target = version.remoteRevision
                if (target == from) {
                    check(version.chapterCount == book.chapters.size.toLong()) { "同一版本的目录数量不一致，请稍后重新检查" }
                    verified(book)
                    phase("up_to_date")
                    return null
                }
                if (!retry && database.rollbackHeld(book.id) && target == book.remoteLatestVersion) {
                    phase("rolled_back", "已保留回滚后的目录")
                    return null
                }
                val saved = database.syncJob(book, target)
                if (!retry && saved?.state == "cancelled") {
                    phase("cancelled", "已取消等待，可手动重试")
                    return null
                }
                if (paused()) return null
                job = OnlineSyncJob(book.id, from, target, "running")
                phase("syncing")
                val manifest = try {
                    runInterruptible { client.completeManifest(catalogBookId, source, version) }
                } catch (error: Exception) {
                    if (attempt != 0) throw error
                    when {
                        error is ChapterManifestChanged -> Unit
                        error is CatalogHttpException && error.code == "stale_revision" -> Unit
                        error.isTransientChapterFailure() -> delay(1000)
                        else -> throw error
                    }
                    job = null
                    continue
                }
                val updated = book.withManifest(manifest, source).copy(remoteLatestChapterId = version.latestChapterId)
                val plan = directoryPlan(book, updated)
                currentCoroutineContext().ensureActive()
                if (paused()) return null
                if ((!plan.appendOnly && confirmed == null) || (confirmed != null && confirmed != plan)) {
                    val state = if (!retry && saved?.state == "postponed") "postponed" else "needs_confirmation"
                    database.recordSyncJob(job.copy(state = state))
                    verified(updated)
                    status = status.copy(newChapters = (updated.chapters.size - book.chapters.size).coerceAtLeast(0).toLong())
                    phase(state, if (confirmed != null) "目录已变化，请重新确认" else null, plan = plan)
                    return null
                }
                phase("applying")
                currentCoroutineContext().ensureActive()
                database.save(updated, from, job)
                verified(updated)
                status = status.copy(canRollback = database.hasRollback(book.id))
                val summary = if (plan.appendOnly && plan.added.isNotEmpty()) "已新增 ${plan.added.size} 章"
                    else "目录已更新，共 ${updated.chapters.size} 章"
                phase("completed", summary, updated)
                return updated
            }
            return null
        } catch (cancelled: CancellationException) {
            if (cancelled is UserCancelled || cancelled is PolicyPaused) {
                val state = if (cancelled is UserCancelled) "cancelled" else "paused"
                job?.let { database.recordSyncJob(it.copy(state = state)) }
                phase(state, if (state == "cancelled") "已取消等待，可手动重试" else "下载策略已暂停更新")
            }
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val sourceIssue = when ((error as? CatalogHttpException)?.code) {
                "source_stale", "chapter_ambiguous" -> "书源目录有冲突，已保留本地目录。"
                "source_mismatch", "source_unresolved", "source_not_bound" -> "书源尚未匹配这本书，已保留本地目录。"
                "source_disabled" -> "当前书源已停用，已保留本地目录。"
                else -> null
            }
            val message = sourceIssue ?: error.message ?: "在线更新失败，请稍后重试"
            job?.let { database.recordSyncJob(it.copy(state = "failed", error = message)) }
            phase(if (sourceIssue == null) "failed" else "source_issue", message)
            android.util.Log.w("OnlineLibrarySync", "在线书籍同步失败：${book.title}", error)
            return null
        }
    }

    private class UserCancelled : CancellationException("用户取消在线更新")
    private class PolicyPaused : CancellationException("下载策略已暂停更新")

    companion object {
        private val running = ConcurrentHashMap<String, Job>()
        private val automaticJobs = ConcurrentHashMap<String, Job>()
        private val concurrency = Semaphore(3)
        private val statusFlow = MutableStateFlow<Map<String, OnlineSyncStatus>>(emptyMap())
        val statuses = statusFlow.asStateFlow()

        fun clearStatus(bookId: String) {
            statusFlow.update { it - bookId }
        }

        private fun publish(bookId: String, status: OnlineSyncStatus) {
            statusFlow.update { it + (bookId to status) }
        }
    }
}

/** Compare verified references. Learning a previously unknown body hash is not an edit. */
internal fun directoryPlan(book: Book, updated: Book): OnlineUpdatePlan {
    val old = book.chapters.associateBy { it.id }
    val next = updated.chapters.associateBy { it.id }
    val added = updated.chapters.filter { it.id !in old }.map { it.title }
    val deleted = book.chapters.filter { it.id !in next }.map { it.title }
    val modified = updated.chapters.mapNotNull { chapter ->
        val previous = old[chapter.id] ?: return@mapNotNull null
        chapter.title.takeIf { previous.title != chapter.title ||
            (previous.bodySha256 != null && chapter.bodySha256 != null && previous.bodySha256 != chapter.bodySha256) }
    }
    val reordered = book.chapters.indices.any { i ->
        val chapter = book.chapters[i]
        chapter.id in next && updated.chapters.getOrNull(i)?.id != chapter.id
    }
    val target = requireNotNull(updated.activeRevision)
    return OnlineUpdatePlan(requireNotNull(book.catalogBookId), requireNotNull(book.activeRevision), target, target,
        modified.isEmpty() && deleted.isEmpty() && !reordered, added, modified, deleted, reordered, 0, Long.MAX_VALUE)
}
