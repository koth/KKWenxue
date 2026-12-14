package com.kkwenxue.shanye.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kkwenxue.shanye.clickShelfButton
import com.kkwenxue.shanye.findShelfLabel
import com.kkwenxue.shanye.ui.SourceSwitchDialog
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class LazyReadingInstrumentedTest {
    private val target=InstrumentationRegistry.getInstrumentation().targetContext
    private fun context(name: String=UUID.randomUUID().toString())=object:ContextWrapper(target) {
        val root=File(target.filesDir,"lazy-tests/$name").apply{mkdirs()}
        override fun getApplicationContext():Context=this
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("lazy-${root.name}-$name", mode)
        override fun getFilesDir()=File(root,"files").apply{mkdirs()}
        override fun getDatabasePath(name:String)=File(root,name)
        override fun openOrCreateDatabase(name:String,mode:Int,factory:SQLiteDatabase.CursorFactory?)=SQLiteDatabase.openDatabase(getDatabasePath(name).path,factory,SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name:String,mode:Int,factory:SQLiteDatabase.CursorFactory?,handler:DatabaseErrorHandler?)=SQLiteDatabase.openDatabase(getDatabasePath(name).path,factory,SQLiteDatabase.CREATE_IF_NECESSARY,handler)
    }
    private fun book(count:Int=3,revision:String="r1")=Book("online:catalog:77","在线测试书","作者","测试","","",1,(0 until count).map{Chapter("online:catalog:77:chapter:source:${it+1}","第${it+1}章","")},"catalog",77,revision,1,revision)
    private class Server(val status: (String) -> Int = { 200 }, val handler:(String)->Any):Closeable {
        val socket=ServerSocket(0)
        val hits=AtomicInteger()
        val client=CatalogClient("http://127.0.0.1:${socket.localPort}")
        val thread=Thread {
            while(!socket.isClosed)try {
                socket.accept().use { peer ->
                    val reader=peer.getInputStream().bufferedReader()
                    val path=reader.readLine().split(" ")[1]
                    while(!reader.readLine().isNullOrEmpty()){}
                    hits.incrementAndGet()
                    val responseStatus = status(path)
                    val bytes=handler(path).toString().toByteArray()
                    peer.getOutputStream().apply { write("HTTP/1.1 $responseStatus Test\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray());write(bytes);flush() }
                }
            }catch(_:Exception){if(socket.isClosed)break}
        }.apply{isDaemon=true;start()}
        override fun close(){socket.close();thread.join(1000)}
    }
    private fun content(source:Long=1,body:String="春风吹过了山岗。\n\n这是足够长的正文，用来检查书签的位置。",revision:String="r1")=JSONObject().put("bookId",77).put("sourceId",source).put("chapterId","online:catalog:77:chapter:source:$source").put("revision",revision).put("body",body).put("bytes",body.toByteArray().size).put("sha256",syncSha256(body))

    @Test fun directChapterRequiresTypedRelayErrorAndUsesExactSourceIdentity() = runBlocking {
        val ctx = context()
        val refs = directBook()
        BookDatabase(ctx).use { it.save(refs) }
        val directHits = AtomicInteger()
        val body = "春风吹过了山岗。"
        val store = OnlineChapterStore(ctx, 1024 * 1024, DirectChapterSource { url, _ ->
            assertEquals("https://www.suduguu.com/448/765.html", url)
            directHits.incrementAndGet()
            directPage(body)
        })
        Server(status = { if (it.contains("/chapters/")) 502 else 200 }) { path ->
            when {
                path.contains("/chapters/") -> JSONObject().put("code", "source_google_redirect")
                path.contains("/manifest?limit=1&cursor=0&revision=r1&source=suduguu") -> directManifest(refs, body)
                else -> error("Unexpected Relay request: $path")
            }
        }.use { server ->
            assertEquals(body, store.load(refs, 1, server.client, interactive = false).chapters[1].body)
            assertEquals(body, store.load(refs, 1, server.client).chapters[1].body)
            assertEquals(3, server.hits.get())
            assertEquals(1, directHits.get())
        }
        val cache = BookDatabase(ctx).use { it.latestChapterCache(refs.id, refs.chapters[1].id, "suduguu") }
        assertEquals(syncSha256(body), cache?.sha256)
        assertNull(cache?.etag)
    }

    @Test fun otherRelayErrorsAndSuccessfulRelayResponsesNeverInvokeDirectSource() = runBlocking {
        val ctx = context()
        val refs = directBook()
        BookDatabase(ctx).use { it.save(refs) }
        val directHits = AtomicInteger()
        val store = OnlineChapterStore(ctx, 1024 * 1024, DirectChapterSource { _, _ ->
            directHits.incrementAndGet()
            directPage("错误")
        })
        for (code in listOf(null, "source_rejected", "source_unavailable", "source_http", "parse_failed")) {
            Server(status = { 502 }) {
                JSONObject().put("error", "source_google_redirect").put("code", code)
            }.use { server ->
                val error = runCatching { store.load(refs, 1, server.client, force = true) }.exceptionOrNull()
                assertEquals(code, (error as CatalogHttpException).code)
                assertEquals(1, server.hits.get())
            }
        }
        Server { content(2).put("chapterId", refs.chapters[1].id).put("sourceKey", "suduguu") }.use { server ->
            assertTrue(store.load(refs, 1, server.client, force = true).chapters[1].body.isNotBlank())
            assertEquals(1, server.hits.get())
        }
        assertEquals(0, directHits.get())
    }

    @Test fun directChapterRejectsStaleManifestAndMismatchedHashOrLocalBinding() = runBlocking {
        for (failure in listOf("revision", "source", "externalId", "hash", "localBinding")) {
            val ctx = context()
            val refs = directBook()
            BookDatabase(ctx).use { it.save(refs) }
            val hit = AtomicInteger()
            val store = OnlineChapterStore(ctx, 1024 * 1024, DirectChapterSource { _, _ ->
                hit.incrementAndGet()
                if (failure == "localBinding") BookDatabase(ctx).use { it.save(refs.copy(remoteSource = "sudugu520")) }
                directPage("原站正文。")
            })
            Server(status = { if (it.contains("/chapters/")) 502 else 200 }) { path ->
                if (path.contains("/chapters/")) JSONObject().put("code", "source_google_redirect")
                else directManifest(refs, if (failure == "hash") "错误正文。" else "原站正文。").apply {
                    when (failure) {
                        "revision" -> put("revision", "r2")
                        "source" -> put("sourceKey", "sudugu520")
                        "externalId" -> getJSONArray("items").getJSONObject(0).remove("externalChapterId")
                    }
                }
            }.use { server ->
                assertTrue(failure, runCatching { store.load(refs, 1, server.client, force = true) }.isFailure)
                assertEquals(failure, if (failure in listOf("hash", "localBinding")) 1 else 0, hit.get())
                assertNull(store.cached(refs, 1))
            }
        }
    }

    private fun directBook(): Book = book(2).let { sample ->
        sample.copy(remoteSource = "suduguu", chapters = sample.chapters.mapIndexed { index, ref ->
            ref.copy(id = "online:catalog:77:chapter:${991 + index}")
        })
    }

    private fun version(revision: String, count: Int) = JSONObject()
        .put("bookId", 77).put("sourceKey", "suduguu").put("remoteRevision", revision)
        .put("latestChapter", "其他来源的最新章").put("chapterCount", count)

    private fun directory(revision: String, vararg ids: Int) = JSONObject()
        .put("bookId", 77).put("sourceKey", "suduguu").put("revision", revision)
        .put("chapterCount", ids.size).put("items", JSONArray().apply {
            ids.forEachIndexed { index, id ->
                put(JSONObject().put("chapterId", id).put("index", index).put("title", "第${id - 990}章"))
            }
        })

    @Test fun rejectedSourceNeverPublishesInflatedCountOrSuccessfulCheck() = runBlocking {
        val ctx = context()
        val original = book(1310).copy(remoteSource = "suduguu")
        BookDatabase(ctx).use { db ->
            db.save(original)
            db.markOnlineStatus(original.id, OnlineSyncStatus("failed", checkedAt = 123, latestCount = 3167))
        }
        for (legacy in listOf(true, false)) {
            Server(status = { if (legacy && it.contains("/version")) 200 else 409 }) { path ->
                if (legacy && path.contains("/version")) version("r2", 3167)
                else JSONObject().put("code", if (legacy) "source_unresolved" else "source_stale")
            }.use { server ->
                OnlineLibrarySync(ctx, server.client).sync(listOf(original), retry = true) { fail("不应写入目录") }
                assertEquals(if (legacy) 2 else 1, server.hits.get())
                val status = OnlineLibrarySync.statuses.value.getValue(original.id)
                assertEquals("source_issue", status.state)
                assertEquals(0L, status.newChapters)
                assertEquals(0L, status.latestCount)
                assertNull(status.latestTitle)
                assertEquals(123L, status.checkedAt)
                BookDatabase(ctx).use { db ->
                    assertEquals(status, db.onlineStatus(original.id))
                    assertEquals(original, db.load(original.id).single())
                }
            }
        }
    }

    @Test fun syncPinsPagesRestartsOnceAndKeepsRollbackUntilManualRetry() = runBlocking {
        val ctx = context()
        val original = directBook()
        BookDatabase(ctx).use { it.save(original) }
        val versions = AtomicInteger()
        Server(status = { if (it.contains("revision=r2")) 409 else 200 }) { path ->
            when {
                path.endsWith("/version?source=suduguu") -> version(if (versions.incrementAndGet() == 1) "r2" else "r3", 3)
                path.contains("revision=r2&source=suduguu") -> JSONObject().put("code", "stale_revision")
                path.contains("revision=r3&source=suduguu") -> directory("r3", 991, 992, 993)
                else -> JSONObject()
            }
        }.use { server ->
            val sync = OnlineLibrarySync(ctx, server.client)
            val updates = mutableListOf<Book>()
            sync.sync(listOf(original, original), retry = true) { updates += it }
            val updated = updates.single()
            assertEquals("r3", updated.activeRevision)
            assertEquals(4, server.hits.get())
            assertTrue(OnlineLibrarySync.statuses.value.getValue(original.id).canRollback)
            sync.sync(listOf(updated), retry = true) { fail("同一版本不应重新写入") }
            assertEquals(5, server.hits.get())
            assertEquals("第3章", OnlineLibrarySync.statuses.value.getValue(original.id).latestTitle)
            val restored = requireNotNull(sync.rollback(updated))
            assertEquals(original.chapters, restored.chapters)
            BookDatabase(ctx).use { db ->
                assertTrue(runCatching { db.saveRefreshedManifest(restored, updated) }.isFailure)
                assertEquals(restored, db.load(restored.id).single())
            }
            sync.sync(listOf(restored)) { fail("不能自动覆盖用户回滚") }
            assertEquals("rolled_back", OnlineLibrarySync.statuses.value.getValue(original.id).state)
            assertEquals(6, server.hits.get())
            sync.sync(listOf(restored), retry = true) { updates += it }
            assertEquals(2, updates.size)
            assertEquals(8, server.hits.get())
        }
    }

    @Test fun syncRequiresConfirmationForRemovedChaptersAndRejectsSourceChanges() = runBlocking {
        val ctx = context()
        val original = directBook()
        BookDatabase(ctx).use { it.save(original) }
        Server { path ->
            if (path.contains("/version")) version("r2", 1) else directory("r2", 991)
        }.use { server ->
            val sync = OnlineLibrarySync(ctx, server.client)
            sync.sync(listOf(original), retry = true) { fail("未确认删章") }
            val plan = requireNotNull(OnlineLibrarySync.statuses.value.getValue(original.id).plan)
            assertEquals(listOf("第2章"), plan.deleted)
            sync.postpone(original, plan)
            assertTrue(runCatching { OnlineChapterStore(ctx).refreshManifest(original, server.client) }.isFailure)
            sync.sync(listOf(original)) { fail("已选择稍后更新") }
            assertEquals("postponed", OnlineLibrarySync.statuses.value.getValue(original.id).state)
            sync.sync(listOf(original), retry = true, confirmed = plan) { assertEquals(1, it.chapters.size) }
            assertEquals("completed", OnlineLibrarySync.statuses.value.getValue(original.id).state)
        }
        Server { path ->
            if (path.contains("/version")) version("r3", 2)
            else directory("r3", 991, 992).put("sourceKey", "sudugu520")
        }.use { server ->
            OnlineLibrarySync(ctx, server.client).sync(listOf(original), retry = true) { fail("不能应用其他书源的目录") }
            assertEquals("failed", OnlineLibrarySync.statuses.value.getValue(original.id).state)
        }
        BookDatabase(ctx).use { db ->
            val live = db.load(original.id).single()
            assertEquals("r2", live.activeRevision)
            db.save(live.copy(remoteSource = "sudugu520", activeRevision = "other"))
            assertFalse(db.hasRollback(original.id))
            assertNull(db.rollback(original.id))
            assertFalse(db.markOnlineStatus(original.id, OnlineSyncStatus("failed"), live))
        }
    }

    @Test fun shorterAlternateSourceRequiresExplicitSecondClick() {
        val ctx = context()
        val original = directBook()
        BookDatabase(ctx).use { it.save(original) }
        val switched = java.util.concurrent.CountDownLatch(1)
        Server { path ->
            if (path.endsWith("/sources")) JSONObject().put("bookId", 77).put("items", JSONArray().put(
                JSONObject().put("sourceKey", "sudugu520").put("sourceTitle", original.title)
                    .put("sourceAuthor", original.author).put("bindingState", "confirmed")
            )) else directory("r2", 991).put("sourceKey", "sudugu520")
        }.use { server ->
            ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { host ->
                    host.setContent {
                        androidx.compose.material3.MaterialTheme {
                            SourceSwitchDialog(original, server.client, ctx, {}, { switched.countDown() })
                        }
                    }
                }
                clickShelfButton("切换")
                assertNotNull(findShelfLabel("仍然切换"))
                assertEquals(1L, switched.count)
                assertEquals(original, BookDatabase(ctx).use { it.load(original.id).single() })
                clickShelfButton("仍然切换")
                assertTrue(switched.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(2, server.hits.get())
                val saved = BookDatabase(ctx).use { it.load(original.id).single() }
                assertEquals("sudugu520", saved.remoteSource)
                assertEquals(1, saved.chapters.size)
            }
        }
    }

    @Test fun manifestRecoveryCannotResurrectARemovedBook() = runBlocking {
        val ctx = context()
        val original = directBook()
        BookDatabase(ctx).use { it.save(original) }
        Server {
            BookDatabase(ctx).use { db -> db.deleteBook(original.id) }
            directory("r2", 991, 992, 993)
        }.use { server ->
            assertTrue(runCatching { OnlineChapterStore(ctx).refreshManifest(original, server.client) }.isFailure)
        }
        BookDatabase(ctx).use { assertTrue(it.load(original.id).isEmpty()) }
    }

    @Test fun automaticSyncRecoversFromATransientFailureWithoutFetchingBodies() = runBlocking {
        val ctx = context()
        val original = directBook()
        BookDatabase(ctx).use { it.save(original) }
        val requests = AtomicInteger()
        Server(status = { if (requests.incrementAndGet() == 1) 502 else 200 }) { path ->
            when {
                path.contains("/version") -> version("r2", 3)
                path.contains("/manifest") -> directory("r2", 991, 992, 993)
                else -> JSONObject()
            }
        }.use { server ->
            val sync = OnlineLibrarySync(ctx, server.client)
            sync.sync(listOf(original)) { assertTrue(it.chapters.all { chapter -> chapter.body.isEmpty() }) }
            assertEquals(3, server.hits.get())
            assertEquals("completed", OnlineLibrarySync.statuses.value.getValue(original.id).state)
            assertEquals(3, BookDatabase(ctx).use { it.load(original.id).single().chapters.size })
        }
    }

    @Test fun pausedAndCancelledManifestSyncWaitsForExplicitRetry() = runBlocking {
        val ctx = context()
        val original = directBook()
        BookDatabase(ctx).use { it.save(original) }
        val manifestHits = AtomicInteger()
        lateinit var sync: OnlineLibrarySync
        Server { path ->
            if (path.contains("/version")) version("r2", 3)
            else {
                if (manifestHits.incrementAndGet() == 1) sync.cancel(original.id)
                directory("r2", 991, 992, 993)
            }
        }.use { server ->
            sync = OnlineLibrarySync(ctx, server.client)
            sync.setSettings(OnlineSyncSettings(automatic = false, unmeteredOnly = false))
            sync.sync(listOf(original)) { fail("已暂停") }
            assertEquals(0, manifestHits.get())
            assertEquals("paused", OnlineLibrarySync.statuses.value.getValue(original.id).state)
            sync.setSettings(OnlineSyncSettings(automatic = true, unmeteredOnly = false))
            sync.sync(listOf(original)) { fail("已取消") }
            assertEquals("cancelled", OnlineLibrarySync.statuses.value.getValue(original.id).state)
            val reopened = OnlineLibrarySync(ctx, server.client)
            reopened.sync(listOf(original)) { fail("自动检查不应恢复已取消的任务") }
            assertEquals(1, manifestHits.get())
            assertEquals(original, BookDatabase(ctx).use { it.load(original.id).single() })
            reopened.sync(listOf(original), retry = true) { assertEquals("r2", it.activeRevision) }
            assertEquals(2, manifestHits.get())
            assertEquals("completed", OnlineLibrarySync.statuses.value.getValue(original.id).state)
        }
    }

    private fun directManifest(book: Book, body: String): JSONObject = JSONObject().put("bookId", 77)
        .put("sourceKey", "suduguu").put("externalBookId", "448").put("revision", "r1").put("chapterCount", 2)
        .put("items", JSONArray().put(JSONObject().put("chapterId", 992).put("sourceId", 1234)
            .put("externalChapterId", "765").put("index", 1).put("title", book.chapters[1].title)
            .put("bodySha256", syncSha256(body))))

    private fun directPage(body: String) = org.jsoup.Jsoup.parse("""
        <div class="submenu"><h1><a href="/448/">在线测试书</a> &gt; 第2章</h1></div>
        <div class="con"><p>$body</p></div>
        <div class="prenext"><a href="/448/#dir">目录</a></div>
    """.trimIndent())

    @Test fun upstreamFailuresAreSharedAndExplicitRetryProbesImmediately() = runBlocking {
        val fixtures = listOf(502 to null, 503 to "source_unavailable", 403 to "source_rejected")
        for ((status, code) in fixtures) {
            val ctx = context()
            val refs = book().copy(remoteSource = "suduguu")
            BookDatabase(ctx).use { it.save(refs) }
            Server(status = { if (it.contains("/chapters/1?") && !it.contains("revision=r2")) status else 200 }) { path ->
                val id = path.substringAfter("/chapters/").substringBefore('?').toLong()
                when {
                    id != 1L -> content(id)
                    path.contains("revision=r2") -> content(revision = "r2")
                    code == null -> "<html>Bad Gateway</html>"
                    else -> JSONObject().put("error", "x".repeat(300)).put("code", code)
                }
            }.use { server ->
                val first = runCatching {
                    OnlineChapterStore(ctx).loadWithManifestRecovery(refs, 0, server.client, interactive = false)
                }.exceptionOrNull() as CatalogHttpException
                assertEquals(status, first.status)
                assertEquals(code, first.code)
                assertTrue(runCatching { OnlineChapterStore(ctx).loadWithManifestRecovery(refs, 0, server.client) }.isFailure)
                assertEquals(1, server.hits.get())
                assertTrue(runCatching { OnlineChapterStore(ctx).loadWithManifestRecovery(refs, 0, server.client, force = true) }.isFailure)
                assertEquals(2, server.hits.get())
                assertTrue(OnlineChapterStore(ctx).load(refs, 1, server.client).chapters[1].body.isNotBlank())
                val updated = refs.copy(activeRevision = "r2")
                BookDatabase(ctx).use { it.save(updated) }
                assertTrue(OnlineChapterStore(ctx).load(updated, 0, server.client).chapters[0].body.isNotBlank())
                assertEquals(4, server.hits.get())
            }
        }
    }

    @Test fun staleRevisionRefreshesOnceAndRemapsByTitle() = runBlocking {
        val ctx = context()
        val refs = book(2).copy(remoteSource = "suduguu")
        BookDatabase(ctx).use { it.save(refs) }
        Server(status = { if (it.contains("/chapters/") && it.contains("revision=r1")) 409 else 200 }) { path ->
            when {
                path.contains("/manifest") -> JSONObject().put("bookId", 77).put("revision", "r2")
                    .put("items", JSONArray()
                        .put(JSONObject().put("chapterId", 22).put("index", 0).put("title", "第2章"))
                        .put(JSONObject().put("chapterId", 11).put("index", 1).put("title", "第1章")))
                path.contains("revision=r1") -> JSONObject().put("code", "stale_revision")
                else -> content(11, revision = "r2")
            }
        }.use { server ->
            val (loaded, index) = OnlineChapterStore(ctx).loadWithManifestRecovery(refs, 0, server.client)
            assertEquals(1, index)
            assertEquals("r2", loaded.activeRevision)
            assertTrue(loaded.chapters[index].body.isNotBlank())
            assertEquals(3, server.hits.get())
            assertEquals("r2", OnlineChapterStore(ctx).refreshManifest(refs, server.client).activeRevision)
            assertEquals(3, server.hits.get())
        }
    }

    @Test fun sameManifestDoesNotTriggerAnotherChapterRequestOrRewrite() = runBlocking {
        val ctx = context()
        val refs = book(1).copy(remoteSource = "suduguu", chapters = listOf(Chapter("online:catalog:77:chapter:1", "第1章", "")))
        val chapterRequests = AtomicInteger()
        val manifestRequests = AtomicInteger()
        BookDatabase(ctx).use { it.save(refs) }
        Server(status = { if (it.contains("/manifest")) 200 else 409 }) { path ->
            if (path.contains("/manifest")) {
                manifestRequests.incrementAndGet()
                JSONObject().put("bookId", 77).put("revision", "r1").put("items", JSONArray()
                    .put(JSONObject().put("chapterId", 1).put("index", 0).put("title", "第1章")))
            } else {
                chapterRequests.incrementAndGet()
                JSONObject().put("code", "stale_revision")
            }
        }.use { server ->
            repeat(2) {
                assertTrue(runCatching { OnlineChapterStore(ctx).loadWithManifestRecovery(refs, 0, server.client) }.isFailure)
            }
            assertEquals(2, chapterRequests.get())
            assertEquals(1, manifestRequests.get())
            assertEquals(refs, BookDatabase(ctx).use { it.load(refs.id).single() })
        }
    }

    @Test fun ordinaryTransientChapterErrorStillRecovers() = runBlocking {
        val ctx = context()
        val refs = book()
        val attempts = AtomicInteger()
        Server(status = { if (attempts.incrementAndGet() == 1) 503 else 200 }) {
            if (attempts.get() == 1) JSONObject().put("error", "temporarily busy") else content()
        }.use { server ->
            assertTrue(OnlineChapterStore(ctx).loadWithManifestRecovery(refs, 0, server.client).first.chapters[0].body.isNotBlank())
            assertEquals(2, server.hits.get())
        }
    }

    @Test fun largeManifestNeverRequestsBodiesAndRejectsDuplicatePages() {
        Server { path ->
            assertTrue(path.contains("manifest"))
            val start=Regex("cursor=(\\d+)").find(path)?.groupValues?.get(1)?.toInt()?.plus(1) ?: 0
            val end=minOf(start+500,1201)
            JSONObject().put("bookId",77).put("revision","r1").put("chapterCount",1201).put("nextCursor",if(end<1201)end-1 else JSONObject.NULL)
                .put("items",JSONArray().apply{for(i in start until end)put(JSONObject().put("source_id",i+1).put("chapter_index",i).put("title","第${i+1}章"))})
        }.use { server ->
            val manifest=server.client.completeManifest(77)
            assertEquals(1201,manifest.chapters.size);assertEquals(3,server.hits.get())
        }
        Server { JSONObject().put("bookId",77).put("revision","r1").put("chapterCount",2).put("nextCursor",0).put("items",JSONArray().put(JSONObject().put("source_id",1).put("chapter_index",0).put("title","第一章"))) }.use { server ->
            assertTrue(runCatching{server.client.completeManifest(77)}.isFailure)
            assertTrue(server.hits.get()<=3)
        }
    }

    @Test fun completeManifestAcceptsOutOfOrderPagesButRejectsMissingIndexes() {
        Server {
            JSONObject()
                .put("bookId", 77)
                .put("revision", "r1")
                .put("chapterCount", 2)
                .put("items", JSONArray()
                    .put(JSONObject().put("source_id", 2).put("chapter_index", 1).put("title", "第二章"))
                    .put(JSONObject().put("source_id", 1).put("chapter_index", 0).put("title", "第一章")))
        }.use { server ->
            val manifest = server.client.completeManifest(77)
            assertEquals(listOf(0, 1), manifest.chapters.map { it.index })
        }
        Server {
            JSONObject()
                .put("bookId", 77)
                .put("revision", "r1")
                .put("chapterCount", 2)
                .put("items", JSONArray()
                    .put(JSONObject().put("source_id", 1).put("chapter_index", 0).put("title", "第一章"))
                    .put(JSONObject().put("source_id", 3).put("chapter_index", 2).put("title", "第三章")))
        }.use { server ->
            val failure = runCatching { server.client.completeManifest(77) }.exceptionOrNull()
            assertTrue(failure?.message?.contains("缺少第 2 项") == true)
        }
    }

    @Test fun cacheSurvivesReopenAndOfflineAndCorruptionIsRefetched()=runBlocking {
        val ctx=context();val refs=book()
        BookDatabase(ctx).use{it.save(refs)}
        val server=Server{content()}
        OnlineChapterStore(ctx).load(refs,0,server.client).also{assertTrue(it.chapters[0].body.isNotBlank())}
        assertEquals(1,server.hits.get())
        server.close()
        val reopened=BookDatabase(ctx).use{it.load(refs.id).single()}
        assertTrue(reopened.chapters.all{it.body.isEmpty()})
        assertTrue(OnlineChapterStore(ctx).load(reopened,0,server.client).chapters[0].body.isNotBlank())
        File(ctx.filesDir,"online-chapters").listFiles()!!.single().writeText("corrupt")
        Server{content()}.use { repair ->
            assertTrue(OnlineChapterStore(ctx).load(reopened,0,repair.client).chapters[0].body.isNotBlank())
            assertEquals(1,repair.hits.get())
        }
        Server{content(revision="wrong")}.use { stale ->
            assertTrue(runCatching{OnlineChapterStore(ctx).load(reopened,1,stale.client)}.isFailure)
            assertNull(OnlineChapterStore(ctx).cached(reopened,1))
        }
    }

    @Test fun adjacentPrefetchCachesTheNextTwoChapters()=runBlocking {
        val ctx=context()
        val refs=book(4).copy(remoteSource="suduguu")
        BookDatabase(ctx).use { it.save(refs) }
        Server { path ->
            val source=path.substringAfter("/chapters/").substringBefore('?').toLong()
            content(source, body="第${source}章的预取正文。")
        }.use { server ->
            OnlineChapterStore(ctx).prefetchAdjacent(refs, 0, server.client)
            assertNotNull(OnlineChapterStore(ctx).cached(refs, 1))
            assertNotNull(OnlineChapterStore(ctx).cached(refs, 2))
            assertNull(OnlineChapterStore(ctx).cached(refs, 3))
            assertEquals(2, server.hits.get())
        }
    }

    @Test fun chapterIdentityAcceptsLegacyAndCanonicalIds()=runBlocking {
        val ctx=context()
        val refs=book().copy(
            chapters = listOf(
                Chapter("online:catalog:77:chapter:source:1", "第一章", "")
            )
        )
        BookDatabase(ctx).use { it.save(refs) }
        Server {
            content().put("chapterId", "online:catalog:77:chapter:1")
        }.use { server ->
            val loaded = OnlineChapterStore(ctx).load(refs, 0, server.client)
            assertEquals("春风吹过了山岗。\n\n这是足够长的正文，用来检查书签的位置。", loaded.chapters[0].body)
        }
    }

    @Test fun sourceSwitchKeepsChapterBodiesAndCacheRowsIsolated()=runBlocking {
        val ctx=context()
        val suduguu=book().copy(remoteSource="suduguu")
        val sudugu520=book().copy(remoteSource="sudugu520")
        BookDatabase(ctx).use { it.save(suduguu) }
        Server { path ->
            val source=if(path.contains("source=sudugu520")) "sudugu520" else "suduguu"
            content(body="正文来自 $source。").put("sourceKey", source)
        }.use { server ->
            val first=OnlineChapterStore(ctx).load(suduguu,0,server.client)
            assertEquals("正文来自 suduguu。",first.chapters[0].body)
            val second=OnlineChapterStore(ctx).load(sudugu520,0,server.client)
            assertEquals("正文来自 sudugu520。",second.chapters[0].body)
            assertEquals(2,server.hits.get())
        }
        assertEquals(
            "正文来自 suduguu。",
            OnlineChapterStore(ctx).cached(suduguu,0)?.body
        )
        assertEquals(
            "正文来自 sudugu520。",
            OnlineChapterStore(ctx).cached(sudugu520,0)?.body
        )
    }

    @Test fun manifestTransactionPreservesUnchangedCacheAndMapsReorderedAnchors()=runBlocking {
        val ctx=context();val original=book().copy(remoteSource = "suduguu")
        BookDatabase(ctx).use{it.save(original)}
        val loaded=Server{path -> content(path.substringAfter("chapters/").substringBefore('?').toLong())}.use{server ->
            var b=OnlineChapterStore(ctx).load(original,0,server.client)
            b=OnlineChapterStore(ctx).load(b,1,server.client);b
        }
        val anchor=RevisionAnchor.capture(loaded,0,12)
        val refs=original.copy(activeRevision="r2",chapters=listOf(original.chapters[1].copy(title="已修改",bodySha256="f".repeat(64)),original.chapters[0],Chapter("online:catalog:77:chapter:source:4","新增章","")))
        BookDatabase(ctx).use { db ->
            assertTrue(runCatching{db.save(refs.copy(chapters=listOf(refs.chapters[0],refs.chapters[0])),original.activeRevision)}.isFailure)
            assertNotNull(db.latestChapterCache(original.id,original.chapters[1].id, original.catalogSourceKey.orEmpty()))
            db.save(refs,original.activeRevision)
        }
        val active=BookDatabase(ctx).use{it.load(original.id).single()}
        assertEquals(ReadingPosition(1,12),anchor.locate(active))
        assertNotNull(OnlineChapterStore(ctx).cached(active,1))
        assertNull(OnlineChapterStore(ctx).cached(active,0))
        val bodyLoaded=OnlineChapterStore(ctx).load(active,1,CatalogClient("http://127.0.0.1:1"))
        assertEquals(ReadingPosition(1,12),anchor.locate(bodyLoaded))
        val edited=bodyLoaded.copy(chapters=bodyLoaded.chapters.mapIndexed { i,c -> if(i==1)c.copy(body="补入一段前言。\n\n"+c.body) else c })
        val relocated=anchor.locate(edited)!!
        assertTrue(relocated.offset>12)
        assertEquals(bodyLoaded.chapters[1].text.substring(12,20),edited.chapters[1].text.substring(relocated.offset,relocated.offset+8))
        assertNull(anchor.locate(edited.copy(chapters=edited.chapters.map{it.copy(body="原文已被替换。") })))
    }

    @Test fun queueIsDurablePrioritizedAndAdjacentDoesNotReplaceFullBook() {
        val ctx=context();val refs=book(5000)
        ChapterQueue(ctx).use{it.enqueue(refs,refs.chapters.indices.toList(),"full");it.enqueue(refs,listOf(1,2),"range");it.enqueue(refs,listOf(3,4,0),"adjacent")}
        ChapterQueue(ctx).use{q ->
            assertEquals(5000,q.jobs(refs.id).first{it.scope=="full"}.total)
            assertEquals("adjacent",q.next()!!.scope)
            q.pause(refs);assertNull(q.next())
            q.resume(refs)
            val a=q.next()!!;q.finish(a)
            val b=q.next()!!;q.finish(b,"测试失败",false)
            assertEquals(1,q.jobs(refs.id).first{it.scope=="adjacent"}.failed.size)
        }
        ChapterQueue(ctx).use{q ->
            q.resume(refs)
            assertEquals(1,q.jobs(refs.id).first{it.scope=="adjacent"}.completed)
            assertEquals(5000,q.jobs(refs.id).first{it.scope=="full"}.total)
        }
    }

    @Test fun foregroundIsNotBlockedByAnActiveBackgroundDownload()=runBlocking {
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val bg=launch{ChapterRequests.run(false){entered.complete(Unit);release.await()}}
        entered.await()
        withTimeout(1000){ChapterRequests.run(true){assertTrue(true)}}
        release.complete(Unit);bg.join()
    }

    @Test fun explicitExportResumesInterruptedBytesAndRejectsBadHash() {
        val payload="zip-fixture-".repeat(1000).toByteArray()
        val cutoff=payload.size/2
        val requests=java.util.Collections.synchronizedList(mutableListOf<Map<String,String>>())
        val listener=ServerSocket(0)
        val thread=Thread {
            repeat(3) { attempt ->
                listener.accept().use { peer ->
                    val reader=peer.getInputStream().bufferedReader()
                    reader.readLine()
                    val headers=mutableMapOf<String,String>()
                    while(true){val line=reader.readLine();if(line.isNullOrEmpty())break;headers[line.substringBefore(':').lowercase()]=line.substringAfter(':').trim()}
                    requests.add(headers)
                    val body=when(attempt){0->payload.copyOf(cutoff);1->payload.copyOfRange(cutoff,payload.size);else->ByteArray(payload.size){1}}
                    val status=if(attempt==1)206 else 200
                    val length=if(attempt==0)payload.size else body.size
                    val range=if(attempt==1)"Content-Range: bytes $cutoff-${payload.size-1}/${payload.size}\r\n" else ""
                    peer.getOutputStream().apply{write("HTTP/1.1 $status Result\r\nContent-Length: $length\r\n${range}Connection: close\r\n\r\n".toByteArray());write(body);flush()}
                }
            }
        }.apply{isDaemon=true;start()}
        val file=File(context().filesDir,"export.part")
        val client=CatalogClient("http://127.0.0.1:${listener.localPort}")
        val hash=syncSha256(payload.toString(Charsets.UTF_8))
        val task=CatalogContentTask("export-fixture","completed",downloadUrl="fixture",sha256=hash,bytes=payload.size.toLong())
        try {
            assertTrue(runCatching{client.download(task,file)}.isFailure)
            assertEquals(cutoff.toLong(),file.length())
            assertTrue(client.download(task,file))
            assertArrayEquals(payload,file.readBytes())
            assertEquals("bytes=$cutoff-",requests[1]["range"])
            assertEquals("\"$hash\"",requests[1]["if-range"])
            // A complete verified file needs no new network request after restart.
            assertTrue(client.download(task,file));assertEquals(2,requests.size)
            file.delete()
            assertTrue(runCatching{client.download(task,file)}.isFailure)
            assertFalse(file.exists())
        } finally {listener.close();thread.join(1000);file.delete()}
    }

    @Test fun viewRepaginatesAfterAsyncBodyAndRequestsUncachedAdjacentChapter() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val refs=book()
        val loaded=refs.copy(chapters=refs.chapters.mapIndexed{index,c->if(index==0)c.copy(body="春风轻拂，故事继续。".repeat(300)) else c})
        var page=com.kkwenxue.shanye.reader.PageInfo()
        var next=-1
        lateinit var view:com.kkwenxue.shanye.reader.ReadingView
        val activity=androidx.test.core.app.ActivityScenario.launch(com.kkwenxue.shanye.MainActivity::class.java)
        instrumentation.waitForIdleSync()
        activity.onActivity { host ->
            view=com.kkwenxue.shanye.reader.ReadingView(host)
            host.setContentView(view)
            view.onPosition={page=it}
            view.onChapterRequested={index,_->next=index}
            view.configure(refs,0,700,20,true,true,0xff222222.toInt(),0xff888888.toInt())
            view.measure(android.view.View.MeasureSpec.makeMeasureSpec(1080,android.view.View.MeasureSpec.EXACTLY),android.view.View.MeasureSpec.makeMeasureSpec(1800,android.view.View.MeasureSpec.EXACTLY))
            view.layout(0,0,1080,1800)
            view.configure(loaded,0,700,20,true,true,0xff222222.toInt(),0xff888888.toInt())
        }
        instrumentation.waitForIdleSync()
        assertTrue(page.end>700 && page.start<=700)
        instrumentation.runOnMainSync {
            val bitmap=android.graphics.Bitmap.createBitmap(1080,1800,android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            File(target.filesDir,"lazy-reader.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
            view.goToOffset(-1);view.turn(1)
        }
        assertEquals(1,next)
        activity.close()
    }

    @Test fun cacheEvictionKeepsUserProtectedChapters()=runBlocking {
        val ctx=context();val refs=book().copy(remoteSource = "suduguu")
        val sourceKey = refs.catalogSourceKey.orEmpty()
        BookDatabase(ctx).use{it.save(refs)}
        val store=OnlineChapterStore(ctx,100)
        Server{path->content(path.substringAfter("chapters/").substringBefore('?').toLong(),"正文".repeat(100))}.use { server ->
            store.load(refs,0,server.client);store.protect(refs.id,refs.chapters[0].id,sourceKey=sourceKey)
            store.protect(refs.id,refs.chapters[0].id,2,sourceKey);store.unprotect(refs.id,refs.chapters[0].id,2,sourceKey)
            store.load(refs,1,server.client)
            store.load(refs,2,server.client)
            assertNotNull(store.cached(refs,0));assertNull(store.cached(refs,1));assertNotNull(store.cached(refs,2))
        }
    }

    @Test fun prepareProcessRestartFixture()=runBlocking {
        val ctx=context("process-restart");val refs=book()
        BookDatabase(ctx).use{it.save(refs)}
        Server{content()}.use{OnlineChapterStore(ctx).load(refs,0,it.client)}
        ChapterQueue(ctx).use{it.enqueue(refs,listOf(0,1,2),"full");it.finish(it.next()!!);it.pause(refs)}
    }
    @Test fun resumeProcessRestartFixtureOffline()=runBlocking {
        org.junit.Assume.assumeTrue("Run in a second process after preparing the fixture",InstrumentationRegistry.getArguments().getString("resumeAfterRestart")=="true")
        val ctx=context("process-restart")
        val refs=BookDatabase(ctx).use{it.load(book().id).single()}
        assertTrue(OnlineChapterStore(ctx).load(refs,0,CatalogClient("http://127.0.0.1:1")).chapters[0].body.isNotBlank())
        ChapterQueue(ctx).use{q -> assertEquals(1,q.jobs(refs.id).single().completed);assertEquals("paused",q.jobs(refs.id).single().state);q.resume(refs);assertEquals(refs.chapters[1].id,q.next()!!.chapterId)}
    }

    /** Explicit live-service acceptance; invoked separately from deterministic fixtures. */
    @Test fun liveLargeBookImportsReferencesAndOpensVerifiedChapter()=runBlocking {
        org.junit.Assume.assumeTrue("Live catalog acceptance is opt-in",InstrumentationRegistry.getArguments().getString("liveCatalog")=="true")
        val ctx=context();val client=CatalogClient()
        val started=android.os.SystemClock.elapsedRealtime()
        val metadata=client.book(2)
        val manifest=client.completeManifest(2)
        assertTrue(manifest.chapters.size>1000)
        val refs=Book("online:catalog:2",metadata.title,metadata.author,metadata.category,"","",1,
            manifest.chapters.map{Chapter("online:catalog:2:chapter:source:${it.sourceId}",it.title,"",it.bodySha256)},
            "catalog",2L,manifest.revision,metadata.latestChapterId,manifest.revision)
        BookDatabase(ctx).use{it.save(refs)}
        val imported=android.os.SystemClock.elapsedRealtime()
        assertTrue(BookDatabase(ctx).use{it.load(refs.id).single()}.chapters.all{it.body.isEmpty()})
        val loaded=OnlineChapterStore(ctx).load(refs,0,client)
        assertTrue(loaded.chapters.first().body.length>500)
        assertTrue(loaded.chapters.drop(1).all{it.body.isEmpty()})
        assertEquals(loaded.chapters.first().body,OnlineChapterStore(ctx).load(refs,0,CatalogClient("http://127.0.0.1:1")).chapters.first().body)
        File(target.filesDir,"lazy-live-acceptance.json").writeText(JSONObject().put("bookId",2).put("title",refs.title).put("chapterCount",refs.chapters.size)
            .put("manifestAndSaveMs",imported-started).put("chapterAndOfflineReadMs",android.os.SystemClock.elapsedRealtime()-imported)
            .put("bodyBytes",loaded.chapters.first().body.toByteArray().size).put("revision",manifest.revision).toString(2))
    }
}
