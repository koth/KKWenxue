package com.kkwenxue.shanye.data

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.media.MediaMetadataRetriever
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AudioCue(val startMs: Int, val endMs: Int, val start: Int, val end: Int, val text: String, val kind: String = "body")

internal data class AudioReadingAnchor(
    val bookId: String, val chapterId: String, val textOffset: Int, val revision: String? = null,
    val migration: RevisionAnchor? = null
) {
    fun positionIn(book: Book): ReadingPosition? {
        if (book.id != bookId) return null
        val index = book.chapters.indexOfFirst { it.id == chapterId }
        if (index < 0) return migration?.locate(book)
        if (book.chapters[index].body.isBlank()) return ReadingPosition(index,textOffset.coerceAtLeast(0))
        if (book.catalogBookId != null && !chapterId.contains(":chapter:sha256:") &&
            revision != book.chapters[index].audioSourceRevision) return migration?.locate(book)
        return ReadingPosition(index, textOffset.coerceIn(0, book.chapters[index].text.length))
    }
}

internal data class ListeningCheckpoint(
    val artifactId: String,
    val anchor: AudioReadingAnchor,
    val updatedAt: Long,
    val mediaPositionMs: Int? = null,
    val localJobId: String? = null
)

data class AudioChapter(
    val id: String, val bookId: String, val chapterId: String, val chapterIndex: Int,
    val title: String, val voice: String, val durationMs: Int, val cues: List<AudioCue>, val file: File,
    val voiceKey: String = voice,
    val sourceRevision: String? = null
) {
    fun cueAt(position: Int): AudioCue? = cues.lastOrNull { it.startMs <= position }
        ?.takeIf { position < it.endMs }
    /** Approximate the spoken UTF-16 offset inside a cue, including cues that span pages. */
    fun offsetAt(position: Int): Int? {
        val cue = cues.firstOrNull { position < it.endMs && position >= it.startMs }
            ?: cues.lastOrNull { it.startMs <= position }
            ?: cues.firstOrNull()
            ?: return null
        val duration = (cue.endMs - cue.startMs).coerceAtLeast(1)
        val fraction = ((position - cue.startMs).toFloat() / duration).coerceIn(0f, 1f)
        return (cue.start + ((cue.end - cue.start) * fraction).toInt()).coerceIn(cue.start, cue.end)
    }
    fun anchorAt(position: Int): Int = (cues.lastOrNull { it.startMs <= position } ?: cues.firstOrNull())?.start ?: 0
    fun positionFor(offset: Int): Int = if (offset <= 0) 0 else
        (cues.firstOrNull { it.end > offset } ?: cues.lastOrNull())?.startMs ?: 0
    internal fun readingAnchor(offset: Int): AudioReadingAnchor {
        val cue = cues.firstOrNull { offset in it.start..it.end && it.text.length == it.end - it.start }
        val migration = cue?.let {
            RevisionAnchor.fromText(chapterId, title, sourceRevision, it.text, offset - it.start, baseOffset = it.start)
        }
        return AudioReadingAnchor(bookId, chapterId, offset, sourceRevision, migration)
    }
}

/** Import the workbench's ZIP contract; GPU service credentials never reach the phone. */
class AudioLibrary(private val context: Context) : SQLiteOpenHelper(context, "shanye_audio.db", null, 1) {
    private val root = File(context.filesDir, "audiobooks").apply { mkdirs() }
    private val prefs = playbackPreferences(context)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE artifacts (id TEXT PRIMARY KEY, book_id TEXT NOT NULL, chapter_id TEXT NOT NULL, manifest TEXT NOT NULL, imported_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX artifacts_chapter ON artifacts(book_id, chapter_id, imported_at)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun load(books: List<Book>): List<AudioChapter> {
        val result = mutableListOf<AudioChapter>()
        val resolver = StoredChapterResolver()
        readableDatabase.rawQuery("SELECT manifest FROM artifacts ORDER BY imported_at DESC, rowid DESC", null).use { rows ->
            while (rows.moveToNext()) runCatching {
                val manifest = JSONObject(rows.getString(0))
                val item = parse(manifest, books, resolver)
                if (item.file.isFile) result.add(item)
            }.onFailure { error ->
                Log.w(TAG, "跳过不可恢复的听书音频版本：${error.message}")
            }
        }
        return result
    }

    /** Remove every imported/local audio artifact belonging to a book. */
    fun deleteBook(bookId: String) {
        val ids = mutableListOf<String>()
        writableDatabase.rawQuery("SELECT id FROM artifacts WHERE book_id=?", arrayOf(bookId)).use { rows ->
            while (rows.moveToNext()) ids += rows.getString(0)
        }
        writableDatabase.delete("artifacts", "book_id=?", arrayOf(bookId))
        ids.forEach { id -> File(root, id).deleteRecursively() }
        val edit = prefs.edit().remove("$LISTENING_PREFIX$bookId")
        if (lastListenedBook(prefs) == bookId) edit.remove(LAST_LISTENED_BOOK)
        ids.forEach { id -> edit.remove("position:$id") }
        edit.apply()
        synchronized(importChanges) { importChanges.value += 1 }
    }

    fun preferred(items: List<AudioChapter>, chapterId: String): AudioChapter? {
        val saved = prefs.getString("selected:$chapterId", null)
        return items.firstOrNull { it.chapterId == chapterId && it.id == saved }
            ?: items.firstOrNull { it.chapterId == chapterId }
    }
    fun select(item: AudioChapter) { prefs.edit().putString("selected:${item.chapterId}", item.id).apply() }
    fun position(item: AudioChapter): Int = prefs.getInt("position:${item.id}", 0).coerceIn(0, item.durationMs)
    fun savePosition(item: AudioChapter, position: Int) {
        prefs.edit().putInt("position:${item.id}", position.coerceIn(0, item.durationMs)).apply()
    }

    /**
     * Return the shared listening position for an audio artifact.
     *
     * Imported audio and local realtime TTS deliberately write the same
     * book-level checkpoint. Looking only at `position:<artifact>` would make
     * switching between the two modes jump backwards to an older per-file
     * position, so the book checkpoint is the source of truth whenever it
     * points at this chapter.
     */
    fun latestPlaybackPosition(item: AudioChapter): Int? {
        val checkpoint = latestPlaybackCheckpoint(item.bookId) ?: return null
        if (checkpoint.artifactId == item.id) {
            checkpoint.mediaPositionMs?.let { return it.coerceIn(0, item.durationMs) }
        }
        if (checkpoint.anchor.chapterId != item.chapterId) return null
        val lastTextOffset = item.cues
            .filter { it.kind != "title" }
            .maxOfOrNull { it.end }
            ?: 0
        if (checkpoint.anchor.textOffset >= lastTextOffset && lastTextOffset > 0) {
            return item.durationMs
        }
        return item.positionFor(checkpoint.anchor.textOffset)
            .coerceIn(0, item.durationMs)
    }

    /** Position to use when entering an existing audio artifact. */
    fun resumePlaybackPosition(item: AudioChapter): Int =
        latestPlaybackPosition(item) ?: position(item)

    /** Resolve the shared audio/TTS checkpoint into the current text catalogue. */
    fun latestReadingPosition(book: Book): ReadingPosition? =
        latestPlaybackCheckpoint(book.id)?.anchor?.positionIn(book)

    /** Publish a locally generated chapter using the same immutable manifest contract as server artifacts. */
    fun registerLocalChapter(
        book: Book, chapterIndex: Int, voiceKey: String, voiceName: String, audio: File,
        durationMs: Int, cues: List<AudioCue>, sourceRevision: String,
        pauseRuleRevision: String = "punctuation-pauses-v1"
    ): AudioChapter {
        val chapter = book.chapters.getOrNull(chapterIndex) ?: error("章节不在书库中")
        require(audio.isFile && audio.length() > 44) { "本地音频文件无效" }
        val sourceHash = sha256(chapter.text.toByteArray())
        val artifactId = sha256("local:${book.id}:${chapter.id}:$sourceRevision:$voiceKey:${sha256(audio)}".toByteArray()).take(32)
        val directory = File(root, artifactId).apply { mkdirs() }
        val target = File(directory, "chapter.m4a")
        if (target != audio) {
            if (!target.isFile || sha256(target) != sha256(audio)) {
                audio.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
            }
        }
        val manifest = JSONObject().apply {
            put("schema_version", 2).put("artifact_id", artifactId).put("book_id", book.id).put("chapter_id", chapter.id)
            put("source_revision", sourceRevision).put("source_sha256", sourceHash).put("offsets", "UTF-16 into Android Chapter.text")
            put("duration_ms", durationMs).put("complete", true).put("audio_sha256", sha256(target))
            put("pause_rule_revision", pauseRuleRevision)
            put("profile", JSONObject().put("speaker", voiceKey).put("voice_name", voiceName))
            put("cues", JSONArray().apply {
                cues.forEach { cue -> put(JSONObject().put("kind", cue.kind).put("start_ms", cue.startMs).put("end_ms", cue.endMs)
                    .put("start_utf16", cue.start).put("end_utf16", cue.end).put("original_text", cue.text)) }
            })
        }
        File(directory, "chapter.json").writeText(manifest.toString())
        writableDatabase.insertWithOnConflict("artifacts", null, ContentValues().apply {
            put("id", artifactId); put("book_id", book.id); put("chapter_id", chapter.id)
            put("manifest", manifest.toString()); put("imported_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        synchronized(importChanges) { importChanges.value += 1 }
        return parse(manifest, listOf(book.copy(chapters = book.chapters.mapIndexed { index, item -> if (index == chapterIndex) item.copy(body = chapter.body) else item })))
    }

    /** Persist actual playback or an explicit user seek as the shared resume checkpoint. */
    internal fun savePlaybackPosition(item: AudioChapter, position: Int) {
        val offset = position.coerceIn(0, item.durationMs)
        val edit = prefs.edit().putInt("position:${item.id}", offset)
        item.offsetAt(offset)?.let { textOffset ->
            val anchor = item.readingAnchor(textOffset)
            edit.putString(LAST_LISTENED_BOOK, item.bookId).putString("$LISTENING_PREFIX${item.bookId}",
                JSONObject().put("artifact", item.id).put("chapter", item.chapterId)
                    .put("offset", textOffset).put("revision", item.sourceRevision)
                    .put("anchor", anchor.migration?.json())
                    .put("mediaPositionMs", offset)
                    .put("updatedAt", System.currentTimeMillis()).toString())
        }
        edit.apply()
    }

    /**
     * Persist a live local-TTS checkpoint before its complete audio artifact is
     * published. This keeps reader progress working when the screen is closed
     * or the app is backgrounded during synthesis.
     */
    internal fun saveLocalPlaybackPosition(
        book: Book,
        chapterIndex: Int,
        textOffset: Int,
        jobId: String? = null
    ) {
        val chapter = book.chapters.getOrNull(chapterIndex) ?: return
        val offset = textOffset.coerceIn(0, chapter.text.length)
        val anchor = RevisionAnchor.capture(book, chapterIndex, offset)
        val liveArtifact = "local-live:${book.id}:${chapter.id}"
        prefs.edit()
            .putString(LAST_LISTENED_BOOK, book.id)
            .putString("$LISTENING_PREFIX${book.id}",
                JSONObject().put("artifact", liveArtifact).put("chapter", chapter.id)
                    .put("offset", offset).put("revision", chapter.audioSourceRevision)
                    .put("anchor", anchor.json())
                    .put("localJobId", jobId)
                    .put("updatedAt", System.currentTimeMillis()).toString())
            .apply()
    }

    /**
     * Return the last safe sentence boundary for the local streaming synthesizer.
     *
     * A live local-TTS checkpoint is deliberately different from a completed
     * audio-artifact checkpoint. Completed artifacts must keep their normal
     * playback position, while an interrupted live stream needs to restart the
     * current sentence and continue generating the remainder of the chapter.
     */
    internal fun localTtsResumeOffset(bookId: String, chapterId: String, jobId: String): Int? =
        latestPlaybackCheckpoint(bookId)
            ?.takeIf { it.artifactId == "local-live:$bookId:$chapterId" }
            ?.takeIf { it.localJobId == jobId }
            ?.anchor
            ?.textOffset
            ?.coerceAtLeast(0)

    internal fun latestPlaybackCheckpoint(bookId: String? = null): ListeningCheckpoint? =
        (bookId ?: lastListenedBook(prefs))?.let { listeningCheckpoint(prefs, it) }

    fun lastPlayed(items: List<AudioChapter>): AudioChapter? {
        val checkpoint = latestPlaybackCheckpoint() ?: return null
        items.firstOrNull {
            it.id == checkpoint.artifactId && it.bookId == checkpoint.anchor.bookId
        }?.let { return it }
        // A local-live checkpoint has no artifact ID of its own. Reuse the
        // preferred artifact from the same chapter and map its text offset;
        // never fall back to another chapter or the first imported audio.
        val versions = items.filter {
            it.bookId == checkpoint.anchor.bookId && it.chapterId == checkpoint.anchor.chapterId
        }
        return if (versions.isEmpty()) null else preferred(versions, checkpoint.anchor.chapterId)
    }

    /** Only the next chapter in the text catalogue may continue automatically. */
    fun nextChapter(current: AudioChapter, book: Book): AudioChapter? {
        if (current.bookId != book.id) return null
        val index = book.chapters.indexOfFirst { it.id == current.chapterId }
        if (index < 0) return null
        val next = book.chapters.getOrNull(index + 1) ?: return null
        val versions = mutableListOf<AudioChapter>()
        val resolver = StoredChapterResolver()
        val currentIds = book.chapters.mapTo(hashSetOf()) { it.id }
        readableDatabase.rawQuery(
            "SELECT chapter_id, manifest FROM artifacts WHERE book_id=? ORDER BY imported_at DESC, rowid DESC",
            arrayOf(book.id)
        ).use { rows ->
            while (rows.moveToNext()) {
                val originalId = rows.getString(0)
                if (originalId != next.id && originalId in currentIds) continue
                runCatching { parse(JSONObject(rows.getString(1)), listOf(book), resolver) }
                    .getOrNull()?.takeIf { it.chapterId == next.id && it.file.isFile }?.let(versions::add)
            }
        }
        // Clone labels all read '克隆音色'; compare the actual speaker/ref ID.
        return preferred(versions.filter { it.voiceKey == current.voiceKey }, next.id)
            ?: preferred(versions, next.id)
    }

    /** Validate the entire package before committing. Re-import is idempotent. */
    fun importBundle(input: InputStream, books: List<Book>): Int = synchronized(importLock) {
        importBundleLocked(input, books)
    }
    private fun importBundleLocked(input: InputStream, books: List<Book>): Int {
        val staging = File(context.cacheDir, "audio-import-${UUID.randomUUID()}").apply { mkdirs() }
        val moved = mutableListOf<File>()
        try {
            val archiveFile = File(staging, "bundle.zip")
            input.use { source -> archiveFile.outputStream().use { copyLimited(source, it, MAX_PACKAGE) } }
            val manifests = mutableListOf<String>()
            val resolver = StoredChapterResolver()
            ZipFile(archiveFile).use { zip ->
                require(zip.size() <= 5000) { "听书包文件数过多，请分批导入" }
                val catalogueEntry = zip.getEntry("catalogue.json") ?: error("请选择工作台下载的听书 ZIP 包（包含 catalogue.json）")
                val catalogueText=zip.getInputStream(catalogueEntry).use { readJson(it) }
                val catalogue = JSONObject(catalogueText)
                require(catalogue.getInt("schema_version") == 1) { "暂不支持这个听书包版本" }
                val entries = catalogue.getJSONArray("entries")
                require(entries.length() in 1..1000) { "听书包应包含 1–1000 个章节版本" }
                val ids = mutableSetOf<String>()
                var expanded = catalogueText.toByteArray().size.toLong()
                for (i in 0 until entries.length()) {
                    val entry = entries.getJSONObject(i)
                    val manifestName = entry.getString("manifest")
                    val audioName = entry.getString("audio")
                    require(safeName(manifestName) && safeName(audioName) && manifestName != audioName) { "听书包文件名无效" }
                    val raw = zip.getInputStream(zip.getEntry(manifestName) ?: error("听书包缺少章节清单")).use { readJson(it) }
                    expanded += raw.toByteArray().size
                    require(expanded<=MAX_PACKAGE) { "听书包过大，请分批导入" }
                    require(sha256(raw.toByteArray()) == entry.getString("manifest_sha256")) { "章节清单校验失败" }
                    val manifest = JSONObject(raw)
                    require(entry.getString("chapter_id") == manifest.getString("chapter_id")) { "目录与章节不一致" }
                    val item = parse(manifest, books, resolver)
                    require(ids.add(item.id)) { "听书包包含重复版本" }
                    require(entry.getString("artifact_id") == item.id) { "目录与章节不一致" }
                    require(entry.getString("audio_sha256") == manifest.getString("audio_sha256")) { "目录与音频校验不一致" }
                    val folder = File(staging, item.id).apply { mkdirs() }
                    val audio = File(folder, "chapter.m4a")
                    zip.getInputStream(zip.getEntry(audioName) ?: error("听书包缺少音频")).use { source ->
                        audio.outputStream().use { expanded += copyLimited(source, it, MAX_PACKAGE - expanded) }
                    }
                    require(sha256(audio) == manifest.getString("audio_sha256")) { "${item.title} 音频校验失败，请重新下载" }
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(audio.path)
                        val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
                        require(abs(duration - item.durationMs) <= 250) { "${item.title} 音频时长与原文定位不一致" }
                    } finally { retriever.release() }
                    File(folder, "chapter.json").writeText(raw)
                    manifests.add(item.id)
                }
            }
            val db = writableDatabase
            db.beginTransaction()
            var added = 0
            try {
                for (id in manifests) {
                    val manifest=JSONObject(File(staging,"$id/chapter.json").readText())
                    val target = File(root, id)
                    val existing = db.rawQuery("SELECT manifest FROM artifacts WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.getString(0) else null }
                    if (existing != null) {
                        require(JSONObject(existing).toString() == manifest.toString()) { "同一音频版本的内容发生变化" }
                        val previousAudio=File(target,"chapter.m4a")
                        if (previousAudio.isFile && sha256(previousAudio)==manifest.getString("audio_sha256")) continue
                    }
                    // A directory without a DB row can only be a leftover from an interrupted import.
                    if (target.exists()) target.deleteRecursively()
                    require(File(staging, id).renameTo(target)) { "保存音频失败，请检查存储空间" }
                    moved.add(target)
                    db.insertWithOnConflict("artifacts", null, ContentValues().apply {
                        put("id", id); put("book_id", manifest.getString("book_id")); put("chapter_id", manifest.getString("chapter_id"))
                        put("manifest", manifest.toString()); put("imported_at", System.currentTimeMillis())
                    }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "保存听书目录失败" } }
                    added++
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            moved.clear()
            synchronized(importChanges) { importChanges.value += 1 }
            return added
        } finally {
            moved.forEach { it.deleteRecursively() }
            staging.deleteRecursively()
        }
    }

    private inner class StoredChapterResolver {
        private val store = OnlineChapterStore(context)
        private val byBook = mutableMapOf<String, Map<String, List<Int>>>()

        fun byText(book: Book, hash: String): Pair<Int, Chapter>? {
            val index = byBook.getOrPut(book.id) {
                book.chapters.indices.mapNotNull { index ->
                    store.cached(book, index)?.let { syncSha256(it.text) to index }
                }.groupBy({ it.first }, { it.second })
            }[hash]?.singleOrNull() ?: return null
            return store.cached(book, index)?.let { index to it }
        }

        fun byManifest(book: Book, manifest: JSONObject): Pair<Int, Chapter>? {
            val title = manifest.optString("title").trim()
            val declaredIndex = manifest.optInt("chapter_index", -1)
            val index = when {
                declaredIndex in book.chapters.indices &&
                    (title.isBlank() || book.chapters[declaredIndex].title == title) -> declaredIndex
                title.isNotBlank() -> book.chapters.indices.singleOrNull { book.chapters[it].title == title }
                else -> null
            } ?: return null
            val chapter = store.cached(book, index) ?: book.chapters[index]
            return index to chapter
        }
    }

    private fun parse(manifest: JSONObject, books: List<Book>, resolver: StoredChapterResolver? = null): AudioChapter {
        require(manifest.getInt("schema_version") == 2 && manifest.getBoolean("complete")) { "只能导入完整章节，试听音频不能作为整章导入" }
        require(manifest.getString("offsets") == "UTF-16 into Android Chapter.text") { "不支持的原文定位格式" }
        val id = manifest.getString("artifact_id")
        require(id.matches(Regex("[a-f0-9]{32}"))) { "音频版本编号无效" }
        val book = books.firstOrNull { it.id == manifest.getString("book_id") } ?: error("本机没有这本书，请先导入相同的小说文本")
        require(book.catalogBookId != null && (book.remoteSource == "catalog" || book.catalogSourceKey != null)) { "听书包只能关联在线书库中的书籍" }
        val originalId = manifest.getString("chapter_id")
        val sourceHash = manifest.getString("source_sha256")
        val exactIndex = book.chapters.indexOfFirst { it.id == originalId }
        val stored = when {
            exactIndex >= 0 -> {
                val chapter = OnlineChapterStore(context).cached(book, exactIndex) ?: book.chapters[exactIndex]
                exactIndex to chapter
            }
            resolver != null -> resolver.byText(book, sourceHash) ?: resolver.byManifest(book, manifest)
            else -> null
        } ?: error("本机没有对应章节，请检查小说版本")
        val (index, chapter) = stored
        val bodyAvailable = chapter.body.isNotBlank()
        if (bodyAvailable) {
            require(syncSha256(chapter.text) == sourceHash) { "${chapter.title} 原文版本不同，无法匹配音频" }
            require(manifest.getString("source_revision") == chapter.copy(id = originalId).audioSourceRevision) { "章节修订校验失败" }
        }
        val duration = manifest.getInt("duration_ms")
        require(duration > 0) { "音频时长无效" }
        val cues = mutableListOf<AudioCue>()
        val source = manifest.getJSONArray("cues")
        var previousMs = 0
        var previousEnd = 0
        for (i in 0 until source.length()) {
            val cue = source.getJSONObject(i)
            val start = cue.getInt("start_utf16")
            val end = cue.getInt("end_utf16")
            val startMs = cue.getInt("start_ms")
            val endMs = cue.getInt("end_ms")
            val kind = cue.optString("kind", "body")
            if (kind == "title") {
                require(start == 0 && end == 0 && startMs >= previousMs && endMs > startMs && endMs <= duration) { "${chapter.title} 标题 cue 无效" }
            } else {
                val originalText = cue.getString("original_text")
                val textMatches = if (bodyAvailable) {
                    end <= chapter.text.length && chapter.text.substring(start, end) == originalText
                } else {
                    end - start == originalText.length
                }
                require(start >= previousEnd && end > start &&
                    startMs >= previousMs && endMs > startMs && endMs <= duration && textMatches) {
                    "${chapter.title} 音频与原文定位不一致"
                }
            }
            cues.add(AudioCue(startMs, endMs, start, end, cue.getString("original_text"), kind))
            previousMs = endMs
            if (kind != "title") previousEnd = end
        }
        require(cues.isNotEmpty()) { "章节没有可播放的语音" }
        val profile = manifest.getJSONObject("profile")
        val speaker = profile.getString("speaker")
        val voice = profile.optString("voice_name").takeIf { it.isNotBlank() } ?: when (speaker) {
            "clone:linchuan-zonos3-v1" -> "林川"
            "clone-shuoshuren-zonos3-v1", "clone:shuoshuren-zonos3-v1" -> "说书人"
            "clone-shuqing-zonos3-v1", "clone:shuqing-zonos3-v1" -> "Shuqing"
            "clone-story-zonos3-v1", "clone:story-zonos3-v1" -> "Story"
            "clone-shuoshuxiansheng-zonos3-v2", "clone:shuoshuxiansheng-zonos3-v2" -> "说书先生"
            SynthesisPayload.QINGNIAN_VOICE_ID, "clone:nianqingshuoshuren-zonos3-v4",
            "clone-nianqingshuoshuren-zonos3-v3", "clone:nianqingshuoshuren-zonos3-v3",
            "clone-nianqingshuoshuren-zonos3-v2", "clone:nianqingshuoshuren-zonos3-v2" -> "青年说书人"
            SynthesisPayload.LILUO_VOICE_ID, "clone:liluoshuoshuren-zonos3-v2",
            "clone-liluoshuoshuren-zonos3-v1", "clone:liluoshuoshuren-zonos3-v1" -> "利落说书人"
            SynthesisPayload.SHUOSHUREN3_VOICE_ID, "clone:shuoshuren3-zonos3-v1" -> "说书人3"
            SynthesisPayload.XINPAI_VOICE_ID, "clone:xinpaishuoshuren-zonos3-v2",
            "clone-xinpaishuoshuren-zonos3-v1", "clone:xinpaishuoshuren-zonos3-v1" -> "新派说书人"
            else -> if (speaker.startsWith("clone:")) "克隆音色" else speaker.replace('_', ' ')
        }
        return AudioChapter(
            id, book.id, chapter.id, index, chapter.title, voice, duration, cues,
            File(root, "$id/chapter.m4a"), speaker,
            if (bodyAvailable) chapter.audioSourceRevision else manifest.getString("source_revision")
        )
    }

    companion object {
        private const val TAG = "AudioLibrary"
        private const val LAST_LISTENED_BOOK = "lastListenedBook"
        private const val LISTENING_PREFIX = "listening:"
        internal fun playbackPreferences(context: Context): SharedPreferences =
            context.getSharedPreferences("shanye_audio", Context.MODE_PRIVATE)
        internal fun isListeningPreference(key: String?): Boolean =
            key == null || key == LAST_LISTENED_BOOK || key.startsWith(LISTENING_PREFIX)
        internal fun lastListenedBook(prefs: SharedPreferences): String? = prefs.getString(LAST_LISTENED_BOOK, null)
        internal fun listeningCheckpoint(prefs: SharedPreferences, bookId: String): ListeningCheckpoint? =
            prefs.getString("$LISTENING_PREFIX$bookId", null)?.let { raw ->
                runCatching {
                    val value = JSONObject(raw)
                    ListeningCheckpoint(value.getString("artifact"),
                        AudioReadingAnchor(bookId, value.getString("chapter"), value.getInt("offset"),
                            value.opt("revision") as? String, value.optJSONObject("anchor")?.let(::parseAnchor)),
                        value.getLong("updatedAt"),
                        value.optInt("mediaPositionMs", -1).takeIf { it >= 0 },
                        value.optString("localJobId").takeIf { it.isNotBlank() })
                }.getOrNull()
            }
        private val importLock = Any()
        private val importChanges = MutableStateFlow(0L)
        val changes = importChanges.asStateFlow()
        private const val MAX_PACKAGE = 4L * 1024 * 1024 * 1024
        private fun safeName(name: String) = name.isNotBlank() && !name.startsWith('/') && '\\' !in name && name.split('/').none { it == ".." || it == "." }
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { source -> val buffer = ByteArray(65536); while (true) { val n = source.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        private fun readJson(input: InputStream): String {
            val output = java.io.ByteArrayOutputStream()
            copyLimited(input, output, 8L * 1024 * 1024)
            return output.toString("UTF-8")
        }
        private fun copyLimited(input: InputStream, output: java.io.OutputStream, limit: Long): Long {
            val buffer = ByteArray(65536)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= limit) { "听书包过大，请分批导入（每包最多 4 GB）" }
                output.write(buffer, 0, n)
            }
            return total
        }
    }
}
