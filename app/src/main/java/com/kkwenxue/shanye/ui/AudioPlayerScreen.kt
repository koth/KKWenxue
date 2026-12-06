package com.kkwenxue.shanye.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import com.kkwenxue.shanye.audio.AudioPlayback
import com.kkwenxue.shanye.data.*
import com.kkwenxue.shanye.tts.LocalTtsLivePhase
import com.kkwenxue.shanye.tts.LocalTtsLivePlayback
import com.kkwenxue.shanye.tts.LocalTtsRuntime
import com.kkwenxue.shanye.tts.LocalTtsSynthesisService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

fun audioTime(ms: Int): String = "%02d:%02d".format(ms.coerceAtLeast(0) / 60000, ms.coerceAtLeast(0) / 1000 % 60)
private fun speedLabel(speed: Float) = String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.') + "×"
private enum class PlayerChooser { SPEED, TIMER, CHAPTERS, VOICES }
private val PlayerWhite = WorkbenchWhite
private val PlayerMuted = WorkbenchMuted
private val PlayerAccent = WorkbenchAccent
private val PlayerPanel = WorkbenchPanel
private data class LocalVoiceOption(val id: String, val name: String)
private val LocalVoiceOptions = listOf(
    LocalVoiceOption(LocalTtsRuntime.DEFAULT_VOICE_ID, "新派说书人"),
    LocalVoiceOption("clone-linchuan-zonos3-v1", "林川"),
    LocalVoiceOption("clone-shuoshuxiansheng-zonos3-v2", "说书先生"),
    LocalVoiceOption("clone-nianqingshuoshuren-zonos3-v2", "青年说书人"),
    LocalVoiceOption("clone-chenwenqingnian-zonos3-v1", "沉稳青年"),
    LocalVoiceOption("clone-liluoshuoshuren-zonos3-v1", "利落说书人"),
    LocalVoiceOption("clone-upload-74aafeb754c30a3bdb9a0f0c", "干练说书人")
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioPlayerScreen(
    book: Book?, library: AudioLibrary, items: List<AudioChapter>,
    onImported: () -> Unit, onClose: (ListeningCheckpoint?) -> Unit,
    initialChapterIndex: Int? = null, initialTextOffset: Int = 0,
    resumeArtifactId: String? = null,
    onRead: (AudioChapter, Int) -> Unit,
    onLocalProgress: ((Int, Int) -> Unit)? = null,
    onLocalRead: ((Int, Int) -> Unit)? = null,
    availableBooks: List<Book> = emptyList()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shelfBooks = availableBooks.ifEmpty { Library.books.toList() }
    // Audio artifacts and local realtime TTS share one book-level checkpoint.
    // When the player is opened globally, use that checkpoint to bind the
    // screen to the same book instead of falling back to whichever artifact
    // happened to be imported most recently.
    val sharedCheckpoint = book?.let { library.latestPlaybackCheckpoint(it.id) }
        ?: library.latestPlaybackCheckpoint()
    val checkpointBook = sharedCheckpoint?.anchor?.bookId?.let { id ->
        shelfBooks.firstOrNull { it.id == id } ?: Library.books.firstOrNull { it.id == id }
    }
    val targetBook = book ?: checkpointBook
    val visible = remember(items, targetBook?.id) {
        items.filter { targetBook == null || it.bookId == targetBook.id }
            .sortedWith(compareBy<AudioChapter> { it.bookId }.thenBy { it.chapterIndex })
    }
    if (visible.isEmpty() && shelfBooks.isEmpty()) {
        OverlaySystemBars(SystemBarsMode.PLAYER)
        BackHandler { onClose(null) }
        Box(
            Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(NightTop, NightMiddle, NightBottom)))
                .windowInsetsPadding(WindowInsets.systemBars),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                Box(Modifier.size(68.dp).background(PlayerWhite.copy(alpha = .06f), CircleShape), contentAlignment = Alignment.Center) {
                    Glyph("audio", PlayerAccent, size = 32.dp)
                }
                Text("还没有听书内容", Modifier.padding(top = 22.dp), color = PlayerWhite, fontSize = 23.sp, fontFamily = Serif)
                Text("请先从在线书库导入书籍，再导入对应的听书包。", Modifier.padding(top = 12.dp),
                    color = PlayerMuted, fontSize = 13.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
                TextButton(onClick = { onClose(null) }, modifier = Modifier.padding(top = 16.dp)) {
                    Text("返回书架", color = PlayerAccent)
                }
            }
        }
        return
    }
    val active = AudioPlayback.current?.takeIf { targetBook == null || it.bookId == targetBook.id }
    var resumeAcrossModes by remember(targetBook?.id, initialChapterIndex) { mutableStateOf(false) }
    val useSharedResume = resumeAcrossModes || shouldUseSharedListeningResume(
        initialChapterIndex, resumeArtifactId
    )
    val sharedResume = if (useSharedResume) {
        targetBook?.let { library.latestReadingPosition(it) }
    } else null
    val effectiveChapterIndex = sharedResume?.chapter ?: initialChapterIndex
    val chapterEntry = targetBook != null && (initialChapterIndex != null || sharedResume != null)
    val requestedChapter = targetBook?.chapters?.getOrNull(effectiveChapterIndex ?: -1)
    var chosenId by remember(targetBook?.id, requestedChapter?.id) { mutableStateOf<String?>(null) }
    var followsPlayback by remember(targetBook?.id, requestedChapter?.id) {
        mutableStateOf(
            sharedResume != null || !chapterEntry || active?.chapterId == requestedChapter?.id
        )
    }
    // After entering/starting this session, follow service-owned automatic chapter changes.
    LaunchedEffect(active?.id) {
        if (followsPlayback && active != null) chosenId = active.id
    }
    val initial = requestedChapter?.let { chapter ->
        active?.takeIf { it.chapterId == chapter.id && visible.any { candidate -> candidate.id == it.id } }
            ?: library.preferred(visible, chapter.id)
    }
    // An explicit reader entry must never fall back to a different chapter's session or audio.
    val displayItem = visible.firstOrNull { it.id == chosenId }
        ?: if (chapterEntry) initial else active ?: library.lastPlayed(visible)
            ?: visible.firstOrNull()?.let { library.preferred(visible, it.chapterId) }
    val displayBook = targetBook ?: displayItem?.let { item -> Library.books.firstOrNull { it.id == item.bookId } }
    val localBook = displayBook ?: book
    val localLive by LocalTtsLivePlayback.state.collectAsState()
    val localLiveForBook = localLive.takeIf {
        displayBook?.id == it.bookId && it.phase in setOf(
            LocalTtsLivePhase.PREPARING,
            LocalTtsLivePhase.PREBUFFERING,
            LocalTtsLivePhase.SYNTHESIZING,
            LocalTtsLivePhase.PLAYING,
        )
    }
    val isActive = displayItem != null && displayItem.id == active?.id
    val isPlaying = isActive && AudioPlayback.playing
    val preparing = isActive && AudioPlayback.preparing
    var pendingPosition by remember(displayItem?.id, isActive, sharedCheckpoint?.updatedAt, useSharedResume) {
        mutableIntStateOf(displayItem?.let {
            when {
                sharedResume?.chapter == it.chapterIndex -> library.resumePlaybackPosition(it)
                chapterEntry && !followsPlayback && it.id != resumeArtifactId -> it.positionFor(initialTextOffset)
                else -> library.position(it)
            }
        } ?: 0)
    }
    var dragging by remember(displayItem?.id) { mutableStateOf<Float?>(null) }
    val position = dragging?.toInt() ?: if (isActive) AudioPlayback.position else pendingPosition
    val cue = displayItem?.cueAt(position) ?: displayItem?.cues?.lastOrNull { it.startMs <= position }
    val chapters = visible.filter { it.bookId == displayItem?.bookId }.groupBy { it.chapterId }.values.map { versions ->
        versions.firstOrNull { it.id == displayItem?.id } ?: library.preferred(versions, versions.first().chapterId)!!
    }
    val chapterIndex = chapters.indexOfFirst { it.chapterId == displayItem?.chapterId }
    val previous = chapters.getOrNull(chapterIndex - 1)
    val next = chapters.getOrNull(chapterIndex + 1)
    var chooser by remember { mutableStateOf<PlayerChooser?>(null) }
    var customMinutes by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var showSynthesis by remember { mutableStateOf(false) }
    var workbenchMode by remember(book?.id, requestedChapter?.id, localLiveForBook != null) {
        mutableStateOf(
            when {
                localLiveForBook != null -> AudioWorkbenchMode.LOCAL_REALTIME
                displayItem != null -> AudioWorkbenchMode.PLAYBACK
                else -> AudioWorkbenchMode.LOCAL_REALTIME
            }
        )
    }
    val localVoicePreferences = remember {
        context.getSharedPreferences("shanye_local_tts", android.content.Context.MODE_PRIVATE)
    }
    var localVoiceId by rememberSaveable {
        mutableStateOf(
            localVoicePreferences.getString(
                "selected_voice_id",
                LocalTtsRuntime.DEFAULT_VOICE_ID
            )?.let { id ->
                if (id == "clone-shuoshuren-zonos3-v1" ||
                    id == "clone-shuoshuxiansheng-zonos3-v1" ||
                    id == "clone-nianqingshuoshuren-zonos3-v1" ||
                    id == "clone-nianqingshuoshuren2-zonos3-v1") {
                    "clone-shuoshuxiansheng-zonos3-v2"
                } else id
            }?.takeIf { id -> LocalVoiceOptions.any { it.id == id } }
                ?: LocalTtsRuntime.DEFAULT_VOICE_ID
        )
    }
    var localSynthesizing by remember { mutableStateOf(false) }
    val liveBelongsToBook = displayBook != null && localLive.bookId == displayBook.id
    val localLiveRunning = liveBelongsToBook && localLive.phase in setOf(
        LocalTtsLivePhase.PREPARING,
        LocalTtsLivePhase.PREBUFFERING,
        LocalTtsLivePhase.SYNTHESIZING,
        LocalTtsLivePhase.PLAYING
    )
    val localSynthesisActive = localSynthesizing || localLiveRunning
    // The foreground service advances the live session to the next chapter
    // without recreating this screen. Keep showing its current sentence while
    // it does so; ReaderScreen receives the chapter index through
    // onLocalProgress and follows the highlighted text there.
    val liveBelongsToChapter = liveBelongsToBook
    val liveSentence = localLive.currentText?.trim()?.takeIf {
        localSynthesisActive && liveBelongsToChapter && it.isNotBlank()
    }
    LaunchedEffect(localLive.currentCue?.start, localLive.chapterIndex, localLive.phase) {
        val cue = localLive.currentCue
        if (onLocalProgress != null && liveBelongsToBook && localLive.phase == LocalTtsLivePhase.PLAYING &&
            cue != null && cue.kind != "title") {
            // The streaming player publishes sentence boundaries, not a
            // millisecond clock. Persist the boundary immediately so the
            // reader position advances even while the player screen is open
            // or the app is backgrounded.
            onLocalProgress(localLive.chapterIndex, cue.start)
        }
    }
    LaunchedEffect(localLive.phase) {
        when (localLive.phase) {
            LocalTtsLivePhase.COMPLETED -> {
                localSynthesizing = false
                onImported()
                message = "本章已完成本地合成"
            }
            LocalTtsLivePhase.FAILED -> {
                localSynthesizing = false
                message = localLive.error ?: "本地语音合成失败"
            }
            LocalTtsLivePhase.STOPPED -> {
                localSynthesizing = false
                message = "本地语音朗读已停止"
            }
            else -> Unit
        }
    }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            importing = true
            try {
                val count = withContext(Dispatchers.IO) {
                    library.importBundle(context.contentResolver.openInputStream(uri) ?: error("无法读取听书包"), Library.books.toList())
                }
                onImported()
                message = if (count == 0) "这些音频已经在本机了" else "已导入 $count 个章节音频版本"
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) { message = error.message ?: "听书包导入失败" }
            finally { importing = false }
        }
    }
    fun importAudio() = importFile.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
    val localChapterIndex = localLive.chapterIndex.takeIf { liveBelongsToBook && it in (localBook?.chapters?.indices ?: IntRange.EMPTY) }
        ?: sharedResume?.chapter?.takeIf { it in (localBook?.chapters?.indices ?: IntRange.EMPTY) }
        ?: initialChapterIndex
        ?: displayItem?.chapterIndex
        ?: 0
    val localChapterEntry = localBook != null && localChapterIndex in localBook.chapters.indices
    val playerSubtitle = localLiveForBook
        ?.let { localBook?.chapters?.getOrNull(it.chapterIndex)?.title }
        ?: displayItem?.title
        ?: requestedChapter?.title
        ?: "选择一种朗读方式开始"
    val localStartOffset = sharedResume
        ?.takeIf { it.chapter == localChapterIndex }
        ?.offset
        ?: if (book == null && displayItem != null) {
            displayItem.offsetAt(position) ?: 0
        } else {
            initialTextOffset
        }
    fun synthesizeLocally() {
        val targetBook = localBook ?: return
        if (localSynthesisActive) return
        // Flush the regular player before comparing its checkpoint with the
        // live one, then leave only one audio source and progress writer.
        AudioPlayback.checkpointNow()
        if (AudioPlayback.current != null) AudioPlayback.command(context, "pause")
        val latest = if (useSharedResume) library.latestReadingPosition(targetBook) else null
        val index = latest?.chapter?.takeIf { it in targetBook.chapters.indices }
            ?: localChapterIndex.takeIf { it in targetBook.chapters.indices }
            ?: return
        val startOffset = latest?.takeIf { it.chapter == index }?.offset
            ?: localStartOffset.takeIf { index == localChapterIndex }
            ?: 0
        AudioPlayback.error = null
        localSynthesizing = true
        // Cross-mode resume is anchored by chapter ID and UTF-16 text offset.
        // Runtime safely restarts the containing sentence before continuing.
        LocalTtsSynthesisService.start(
            context, targetBook.id, index,
            voiceId = localVoiceId,
            startOffset = startOffset.coerceAtLeast(0)
        )
    }
    fun stopSynthesis() {
        if (localBook == null) return
        LocalTtsSynthesisService.stop(context)
        localSynthesizing = false
        message = "本地语音朗读已停止"
    }
    fun synthesizeLocalChapter(index: Int) {
        val targetBook = localBook ?: return
        resumeAcrossModes = false
        if (index !in targetBook.chapters.indices) return
        if (localSynthesisActive) LocalTtsSynthesisService.stop(context)
        AudioPlayback.checkpointNow()
        if (AudioPlayback.current != null) AudioPlayback.command(context, "pause")
        AudioPlayback.error = null
        localSynthesizing = true
        LocalTtsSynthesisService.start(
            context, targetBook.id, index,
            voiceId = localVoiceId,
            startOffset = 0
        )
    }
    fun setPlaybackSpeed(value: Float) {
        AudioPlayback.setSpeed(context, value)
        LocalTtsLivePlayback.setSpeed(value)
        chooser = null
    }
    fun start(item: AudioChapter, offset: Int? = null) {
        if (localSynthesizing || LocalTtsLivePlayback.hasActiveSession()) {
            // Stop local TTS even when its book differs from this screen.
            // Otherwise two audio sources also race the global last-listened key.
            LocalTtsSynthesisService.stop(context)
            localSynthesizing = false
        }
        resumeAcrossModes = false
        followsPlayback = true
        chosenId = item.id
        library.select(item)
        val resume = offset ?: library.resumePlaybackPosition(item)
        AudioPlayback.play(context, item, if (resume >= item.durationMs) 0 else resume)
    }
    fun seek(target: Int) {
        val item = displayItem ?: return
        val offset = target.coerceIn(0, item.durationMs)
        if (isActive) AudioPlayback.command(context, "seek", offset)
        else {
            // The seek is explicit listening navigation, including when the
            // player was opened from a reader page. Keep the new checkpoint
            // instead of resetting the slider to that page on recomposition.
            followsPlayback = true
            pendingPosition = offset
            // An explicit seek is a resume decision too. Promote its anchor so
            // switching to local realtime cannot resurrect the older position.
            library.savePlaybackPosition(item, offset)
        }
    }
    fun closePlayer() {
        // An explicit entry into an unplayed chapter is only browsing. Don't
        // send the reader back to a different chapter's old listening position.
        if (!followsPlayback) { onClose(null); return }
        val live = AudioPlayback.current?.takeIf { book == null || it.bookId == book.id }
        if (live != null) AudioPlayback.checkpointNow()
        onClose(library.latestPlaybackCheckpoint(book?.id))
    }
    fun readDisplayed(item: AudioChapter) {
        val live = AudioPlayback.current?.id == item.id
        if (live) AudioPlayback.checkpointNow()
        val time = dragging?.toInt() ?: if (live) AudioPlayback.position else position
        onRead(item, item.offsetAt(time) ?: 0)
    }
    fun readLocalDisplayed() {
        val targetIndex = localLive.chapterIndex.takeIf { liveBelongsToBook && it >= 0 } ?: localChapterIndex
        val targetOffset = localLive.currentCue
            ?.takeIf { it.kind == "body" }
            ?.start
            ?: localStartOffset
        onLocalRead?.invoke(targetIndex, targetOffset.coerceAtLeast(0))
    }
    fun openServerSynthesis() {
        if (localSynthesisActive) stopSynthesis()
        workbenchMode = AudioWorkbenchMode.SERVER
        showSynthesis = true
    }
    if (showSynthesis) {
        SynthesisScreen(
            displayBook ?: book,
            displayItem?.chapterIndex ?: localChapterIndex.takeIf { localBook != null } ?: initialChapterIndex,
            library,
            onImported,
            onClose = {
                showSynthesis = false
                workbenchMode = if (displayItem != null) AudioWorkbenchMode.PLAYBACK else AudioWorkbenchMode.LOCAL_REALTIME
            },
            onOpenLocal = {
                AudioPlayback.checkpointNow()
                resumeAcrossModes = true
                showSynthesis = false
                workbenchMode = AudioWorkbenchMode.LOCAL_REALTIME
            },
            availableBooks = shelfBooks
        )
        return
    }
    LaunchedEffect(Unit) { AudioPlayback.restore(context) }
    LaunchedEffect(book?.id, requestedChapter?.id) {
        if (chapterEntry && AudioPlayback.current?.let { it.bookId != book?.id || it.chapterId != requestedChapter?.id } == true
            && (AudioPlayback.playing || AudioPlayback.preparing)) {
            AudioPlayback.command(context, "pause")
        }
    }
    LaunchedEffect(message) { if (message.isNotEmpty()) { delay(5000); message = "" } }
    LaunchedEffect(AudioPlayback.error) {
        val error = AudioPlayback.error ?: return@LaunchedEffect
        delay(5000)
        if (AudioPlayback.error == error) AudioPlayback.error = null
    }
    OverlaySystemBars(SystemBarsMode.PLAYER)
    BackHandler { if (chooser != null) chooser = null else closePlayer() }

    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(
        listOf(NightTop, NightMiddle, NightBottom)
    )).windowInsetsPadding(WindowInsets.systemBars)) {
        val atmosphere = displayBook?.let { coverPalette(it.id).accent } ?: PlayerAccent
        Box(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().height(470.dp)
                .background(Brush.radialGradient(listOf(atmosphere.copy(alpha = .16f), Color.Transparent)))
        )
        val artworkArea = (maxHeight - 440.dp).coerceAtLeast(248.dp)
        val artworkHeight = (artworkArea - 82.dp).coerceIn(144.dp, 260.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=24.dp)) {
            AudioWorkbenchHeader(
                title = displayBook?.title ?: "听书工作台",
                subtitle = playerSubtitle,
                mode = workbenchMode,
                onModeSelected = { selected ->
                    when (selected) {
                        AudioWorkbenchMode.PLAYBACK -> {
                            AudioPlayback.checkpointNow()
                            resumeAcrossModes = true
                            showSynthesis = false
                            workbenchMode = AudioWorkbenchMode.PLAYBACK
                        }
                        AudioWorkbenchMode.LOCAL_REALTIME -> {
                            AudioPlayback.checkpointNow()
                            resumeAcrossModes = true
                            showSynthesis = false
                            workbenchMode = AudioWorkbenchMode.LOCAL_REALTIME
                        }
                        AudioWorkbenchMode.SERVER -> if (!importing) {
                            workbenchMode = AudioWorkbenchMode.SERVER
                            showSynthesis = true
                        }
                    }
                },
                onClose = ::closePlayer
            ) {
                var actionsOpen by remember { mutableStateOf(false) }
                Box {
                    IconAction("more", "听书更多操作", PlayerWhite, onClick = { actionsOpen = true })
                    DropdownMenu(
                        expanded = actionsOpen,
                        onDismissRequest = { actionsOpen = false },
                        modifier = Modifier.background(PlayerPanel)
                    ) {
                        DropdownMenuItem(
                            text = { Text("派发合成", color = if (importing) PlayerMuted else PlayerAccent) },
                            enabled = !importing,
                            onClick = { actionsOpen = false; openServerSynthesis() }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(if (importing) "导入听书包 · 导入中" else "导入听书包",
                                    color = if (importing) PlayerMuted else PlayerWhite)
                            },
                            enabled = !importing,
                            onClick = { actionsOpen = false; importAudio() }
                        )
                    }
                }
            }
            if (workbenchMode == AudioWorkbenchMode.PLAYBACK && displayItem != null && displayBook != null) {
                Column(Modifier.fillMaxWidth().height(artworkArea), horizontalAlignment=Alignment.CenterHorizontally) {
                    Spacer(Modifier.weight(1f))
                    BookCover(displayBook, Modifier.width(artworkHeight * .735f).height(artworkHeight))
                    Spacer(Modifier.weight(1f))
                    if (liveSentence != null) {
                        Text("正在播 · 当前句", Modifier.fillMaxWidth().padding(horizontal=6.dp),
                            fontSize=11.sp, color=PlayerAccent, textAlign=TextAlign.Center)
                    }
                    Text(liveSentence ?: cue?.text?.trim() ?: "准备播放…", Modifier.fillMaxWidth().heightIn(min=54.dp)
                        .padding(horizontal=6.dp).clickable { readDisplayed(displayItem) },
                        maxLines=2, overflow=TextOverflow.Ellipsis, fontFamily=Serif, fontSize=18.sp,
                        lineHeight=28.sp, color=PlayerWhite.copy(.88f), textAlign=TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                }
                Row(Modifier.fillMaxWidth().height(68.dp), horizontalArrangement = Arrangement.SpaceAround,
                    verticalAlignment = Alignment.CenterVertically) {
                    PlayerAction("timer", timerLabel(), AudioPlayback.timerMode != 0) { chooser = PlayerChooser.TIMER }
                    PlayerAction("speed", "语速 ${speedLabel(AudioPlayback.speed)}") { chooser = PlayerChooser.SPEED }
                    PlayerAction("list", "目录 · ${chapters.size}") { chooser = PlayerChooser.CHAPTERS }
                }
                Slider(
                    value=position.toFloat().coerceIn(0f, displayItem.durationMs.toFloat()),
                    onValueChange={ dragging=it },
                    onValueChangeFinished={ dragging?.let { seek(it.toInt()) }; dragging=null },
                    valueRange=0f..displayItem.durationMs.toFloat(), enabled=!preparing,
                    modifier=Modifier.fillMaxWidth().height(32.dp).semantics { contentDescription="播放进度" },
                    colors=SliderDefaults.colors(thumbColor=PlayerWhite, activeTrackColor=PlayerWhite,
                        inactiveTrackColor=PlayerWhite.copy(.22f)),
                    thumb={ Box(Modifier.size(12.dp).background(PlayerWhite, CircleShape)) },
                    track={ state -> SliderDefaults.Track(state, modifier=Modifier.height(3.dp),
                        colors=SliderDefaults.colors(activeTrackColor=PlayerWhite, inactiveTrackColor=PlayerWhite.copy(.22f)),
                        thumbTrackGapSize=0.dp, drawStopIndicator=null) }
                )
                Row(Modifier.fillMaxWidth().padding(horizontal=2.dp), horizontalArrangement=Arrangement.SpaceBetween) {
                    Text(audioTime(position), fontSize=11.sp, color=PlayerMuted)
                    Text(audioTime(displayItem.durationMs), fontSize=11.sp, color=PlayerMuted)
                }
                Row(Modifier.fillMaxWidth().height(96.dp), verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.SpaceBetween) {
                    PlayerIcon("back15", "后退 15 秒", enabled=!preparing) { seek(position - 15000) }
                    PlayerIcon("previousChapter", "上一章", enabled=previous != null) { previous?.let { start(it, 0) } }
                    Box(Modifier.size(74.dp).shadow(10.dp, CircleShape, clip = false)
                        .clip(CircleShape).background(PlayerWhite)
                        .clickable(enabled = !preparing, role = Role.Button) {
                            if (isActive) AudioPlayback.command(context, if (isPlaying) "pause" else "resume")
                            else start(displayItem, position)
                        }.semantics { contentDescription = if (preparing) "正在加载音频" else if (isPlaying) "暂停听书" else "播放听书" },
                        contentAlignment = Alignment.Center) {
                        if (preparing) CircularProgressIndicator(Modifier.size(28.dp), color = PlayerPanel, strokeWidth = 2.dp)
                        else Glyph(if (isPlaying) "playerPause" else "playerPlay", PlayerPanel, size = 31.dp)
                    }
                    PlayerIcon("nextChapter", "下一章", enabled=next != null) { next?.let { start(it, 0) } }
                    PlayerIcon("next15", "前进 15 秒", enabled=!preparing) { seek(position + 15000) }
                }
                Row(Modifier.fillMaxWidth().padding(top=20.dp, bottom=18.dp), horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.weight(1f).height(52.dp).clip(RoundedCornerShape(13.dp)).background(PlayerWhite.copy(.08f))
                        .clickable { chooser=PlayerChooser.VOICES }.padding(horizontal=14.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Text("朗读音色 · ${displayItem.voice}", Modifier.weight(1f), fontSize=13.sp,
                            color=PlayerWhite, maxLines=1, overflow=TextOverflow.Ellipsis)
                        Glyph("next", PlayerMuted, Modifier.padding(start=8.dp), size=14.dp)
                    }
                    Box(Modifier.height(52.dp).clip(RoundedCornerShape(13.dp)).background(PlayerWhite.copy(.08f))
                        .clickable { readDisplayed(displayItem) }.padding(horizontal=18.dp),
                        contentAlignment=Alignment.Center) {
                        Text("定位原文", fontSize=13.sp, color=PlayerWhite)
                    }
                }
            } else if (workbenchMode == AudioWorkbenchMode.LOCAL_REALTIME && localBook != null) {
                val localChapters = localBook.chapters
                val localPrevious = localChapters.getOrNull(localChapterIndex - 1)
                val localNext = localChapters.getOrNull(localChapterIndex + 1)
                val localTotalSegments = localLive.totalSegments.coerceAtLeast(1)
                val localPlayedSegments = localLive.playedSegments.coerceIn(0, localTotalSegments)
                UnifiedPlayerSurface(
                    book = localBook,
                    artworkArea = artworkArea,
                    artworkHeight = artworkHeight,
                    currentText = localLive.currentText ?: localBook.chapters.getOrNull(localChapterIndex)?.title,
                    currentLabel = when {
                        localSynthesisActive && liveBelongsToBook && localLive.phase == LocalTtsLivePhase.PLAYING ->
                            "正在播 · 当前句"
                        localSynthesisActive -> "准备中 · 尚未播放"
                        else -> "本地实时朗读"
                    },
                    position = localPlayedSegments,
                    duration = localTotalSegments,
                    positionLabel = if (localPlayedSegments > 0) "第${localPlayedSegments}句" else "准备中",
                    durationLabel = if (localLive.totalSegments > 0) "共${localLive.totalSegments}句" else "等待分句",
                    sliderEnabled = false,
                    preparing = false,
                    isPlaying = localSynthesisActive && !localLive.paused,
                    timerLabel = timerLabel(),
                    timerSelected = AudioPlayback.timerMode != 0,
                    speed = AudioPlayback.speed,
                    chaptersLabel = "目录 · ${localChapters.size}",
                    previousEnabled = localPrevious != null,
                    nextEnabled = localNext != null,
                    voiceLabel = "本地音色 · ${LocalVoiceOptions.firstOrNull { it.id == localVoiceId }?.name ?: "说书先生"}",
                    voiceEnabled = !localSynthesisActive,
                    onTimer = { chooser = PlayerChooser.TIMER },
                    onSpeed = { chooser = PlayerChooser.SPEED },
                    onChapters = { chooser = PlayerChooser.CHAPTERS },
                    onPrevious = { if (localPrevious != null) synthesizeLocalChapter(localChapterIndex - 1) },
                    onNext = { if (localNext != null) synthesizeLocalChapter(localChapterIndex + 1) },
                    onPlayPause = {
                        if (localSynthesisActive) {
                            if (localLive.paused) LocalTtsSynthesisService.resume(context)
                            else LocalTtsSynthesisService.pause(context)
                        } else if (localChapterEntry) synthesizeLocally() else showSynthesis = true
                    },
                    onSeek = {},
                    onVoice = { chooser = PlayerChooser.VOICES },
                    onRead = onLocalRead?.let { { readLocalDisplayed() } }
                )
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        if (localSynthesisActive) {
                            localLive.status.takeIf { liveBelongsToBook && it.isNotBlank() }
                                ?: "正在准备本地语音，首次加载模型可能需要一点时间…"
                        } else if (localChapterEntry) {
                            "点击播放后从当前句开始合成，前 8 句缓冲后开始播放。"
                        } else {
                            "请先打开一本书，再选择本地实时或服务器合成。"
                        },
                        Modifier.padding(horizontal = 20.dp),
                        fontSize = 12.sp,
                        color = PlayerMuted,
                        textAlign = TextAlign.Center
                    )
                    if (localSynthesisActive && liveBelongsToBook && localLive.totalSegments > 0) {
                        val fraction = (localLive.playedSegments.toFloat() / localLive.totalSegments).coerceIn(0f, 1f)
                        Text(
                            "当前第${localLive.playedSegments.coerceAtLeast(1)}句 / 共${localLive.totalSegments}句 · 已生成${localLive.generatedSegments}句",
                            Modifier.padding(top = 14.dp),
                            fontSize = 12.sp,
                            color = PlayerMuted
                        )
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, start = 24.dp, end = 24.dp),
                            color = PlayerAccent,
                            trackColor = PlayerWhite.copy(.16f)
                        )
                    }
                    if (!localSynthesisActive && !localChapterEntry) {
                        Button(
                            onClick = { showSynthesis = true },
                            colors = ButtonDefaults.buttonColors(containerColor = PlayerAccent, contentColor = PlayerPanel)
                        ) { Text("去选择书籍") }
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 440.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Glyph("audio", PlayerMuted, size = 52.dp)
                    Text(
                        if (workbenchMode == AudioWorkbenchMode.PLAYBACK && sharedResume != null) {
                            "最新进度所在章节暂无已有音频"
                        } else "还没有可播放的音频",
                        Modifier.padding(top = 22.dp),
                        fontSize = 23.sp,
                        color = PlayerWhite,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        "可以切换到本地实时或服务器合成。",
                        Modifier.padding(top = 12.dp),
                        fontSize = 12.sp,
                        color = PlayerMuted,
                        textAlign = TextAlign.Center
                    )
                    TextButton(onClick = ::importAudio, enabled = !importing, modifier = Modifier.padding(top = 22.dp)) {
                        Text(if (importing) "正在导入…" else "导入听书包", color = PlayerAccent)
                    }
                }
            }
        }
        val notice = AudioPlayback.error ?: message.takeIf { it.isNotEmpty() }
        if (notice != null) Snackbar(Modifier.align(Alignment.BottomCenter).padding(16.dp),
            containerColor=PlayerPanel, contentColor=PlayerWhite) { Text(notice) }
    }

    if (chooser != null) {
        ModalBottomSheet(onDismissRequest={ chooser=null }, containerColor=PlayerPanel, contentColor=PlayerWhite,
            dragHandle={ BottomSheetDefaults.DragHandle(color=PlayerWhite.copy(.25f)) }) {
            Column(Modifier.fillMaxWidth().padding(horizontal=24.dp).navigationBarsPadding().imePadding()) {
                Text(when (chooser) {
                    PlayerChooser.SPEED -> "播放倍速"
                    PlayerChooser.TIMER -> "定时关闭"
                    PlayerChooser.CHAPTERS -> "听书目录"
                    else -> "朗读音色"
                }, Modifier.padding(bottom=20.dp), fontSize=22.sp, color=PlayerWhite)
                when (chooser) {
                    PlayerChooser.SPEED -> {
                        AudioPlayback.supportedSpeeds.chunked(4).forEach { row ->
                            Row(Modifier.fillMaxWidth().padding(bottom=12.dp), horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                row.forEach { value ->
                                    ChoiceChip(speedLabel(value), AudioPlayback.speed==value, Modifier.weight(1f)) {
                                        setPlaybackSpeed(value)
                                    }
                                }
                                repeat(4-row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                        Text("即时调整播放速度，保持原音高；下次播放沿用此设置。", Modifier.padding(top=4.dp, bottom=24.dp),
                            fontSize=12.sp, color=PlayerMuted)
                    }
                    PlayerChooser.TIMER -> {
                        listOf(15, 30, 45, 60).chunked(2).forEach { row ->
                            Row(Modifier.fillMaxWidth().padding(bottom=12.dp), horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                row.forEach { minutes -> ChoiceChip("$minutes 分钟", AudioPlayback.timerMode==minutes, Modifier.weight(1f)) {
                                    AudioPlayback.setSleepTimer(context, minutes); chooser=null
                                } }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            ChoiceChip("本章结束", AudioPlayback.timerMode==-1, Modifier.weight(1f)) {
                                AudioPlayback.setSleepTimer(context, -1); chooser=null
                            }
                            ChoiceChip("关闭定时", AudioPlayback.timerMode==0, Modifier.weight(1f)) {
                                AudioPlayback.setSleepTimer(context, 0); chooser=null
                            }
                        }
                        Row(Modifier.fillMaxWidth().padding(top=18.dp, bottom=24.dp), verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(customMinutes, { customMinutes=it.filter(Char::isDigit).take(3) },
                                Modifier.weight(1f), label={ Text("自定义分钟 · 1–360") }, singleLine=true,
                                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
                                colors=OutlinedTextFieldDefaults.colors(focusedTextColor=PlayerWhite, unfocusedTextColor=PlayerWhite,
                                    focusedBorderColor=PlayerAccent, unfocusedBorderColor=PlayerMuted, focusedLabelColor=PlayerAccent,
                                    unfocusedLabelColor=PlayerMuted, cursorColor=PlayerAccent))
                            TextButton(enabled=(customMinutes.toIntOrNull() ?: 0) in 1..360, onClick={
                                AudioPlayback.setSleepTimer(context, customMinutes.toInt()); chooser=null
                            }) { Text("开始", color=if ((customMinutes.toIntOrNull() ?: 0) in 1..360) PlayerAccent else PlayerMuted) }
                        }
                    }
                    PlayerChooser.CHAPTERS, PlayerChooser.VOICES -> {
                        if (chooser == PlayerChooser.VOICES &&
                            workbenchMode == AudioWorkbenchMode.LOCAL_REALTIME
                        ) {
                            Text(
                                "选择本地预编码声线；停止当前朗读后才可切换。",
                                Modifier.padding(bottom = 12.dp),
                                fontSize = 12.sp,
                                color = PlayerMuted
                            )
                            LocalVoiceOptions.forEach { voice ->
                                val selected = voice.id == localVoiceId
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable {
                                            if (!localSynthesisActive) {
                                                localVoiceId = voice.id
                                                localVoicePreferences.edit()
                                                    .putString("selected_voice_id", voice.id)
                                                    .apply()
                                                chooser = null
                                            }
                                        }
                                        .padding(vertical = 17.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Glyph(
                                        if (selected) "audio" else "play",
                                        if (selected) PlayerAccent else PlayerMuted,
                                        size = 20.dp
                                    )
                                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                        Text(
                                            voice.name,
                                            fontSize = 16.sp,
                                            color = if (selected) PlayerAccent else PlayerWhite
                                        )
                                        Text(
                                            "本地实时合成",
                                            Modifier.padding(top = 5.dp),
                                            fontSize = 11.sp,
                                            color = PlayerMuted
                                        )
                                    }
                                }
                                HorizontalDivider(color = PlayerWhite.copy(.08f))
                            }
                        } else if (chooser == PlayerChooser.CHAPTERS &&
                            workbenchMode == AudioWorkbenchMode.LOCAL_REALTIME &&
                            localBook != null
                        ) {
                            val selectedIndex = localChapterIndex.coerceIn(0, localBook.chapters.lastIndex.coerceAtLeast(0))
                            val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
                            Text("选择章节后从该章开头开始本地实时朗读", Modifier.padding(bottom=12.dp), fontSize=12.sp, color=PlayerMuted)
                            LazyColumn(Modifier.heightIn(max=440.dp).padding(bottom=16.dp), state=listState) {
                                items(localBook.chapters, key={ it.id }) { chapterItem ->
                                    val index = localBook.chapters.indexOf(chapterItem)
                                    val selected = index == localChapterIndex
                                    Row(
                                        Modifier.fillMaxWidth().clickable {
                                            synthesizeLocalChapter(index)
                                            chooser = null
                                        }.padding(vertical=17.dp),
                                        verticalAlignment=Alignment.CenterVertically
                                    ) {
                                        Glyph(if (selected) "audio" else "play", if (selected) PlayerAccent else PlayerMuted, size=20.dp)
                                        Column(Modifier.weight(1f).padding(start=14.dp)) {
                                            Text(
                                                "第${index + 1}章  ${chapterItem.title}",
                                                fontSize=16.sp,
                                                color=if (selected) PlayerAccent else PlayerWhite,
                                                maxLines=1,
                                                overflow=TextOverflow.Ellipsis
                                            )
                                            Text(
                                                if (chapterItem.body.isBlank()) "正文未下载" else "本地实时朗读",
                                                Modifier.padding(top=5.dp),
                                                fontSize=11.sp,
                                                color=PlayerMuted
                                            )
                                        }
                                    }
                                    HorizontalDivider(color=PlayerWhite.copy(.08f))
                                }
                            }
                        } else {
                            val versions = chooser == PlayerChooser.VOICES
                            val entries = if (versions) visible.filter { it.chapterId==displayItem?.chapterId } else chapters
                            val selectedIndex=entries.indexOfFirst { it.id==displayItem?.id }.coerceAtLeast(0)
                            val listState=rememberLazyListState(initialFirstVisibleItemIndex=selectedIndex)
                            if (versions) Text("仅显示本机已导入的当前章节音频版本", Modifier.padding(bottom=12.dp), fontSize=12.sp, color=PlayerMuted)
                            LazyColumn(Modifier.heightIn(max=440.dp).padding(bottom=16.dp), state=listState) {
                                items(entries, key={ it.id }) { item ->
                                    val selected=item.id==displayItem?.id
                                    Row(Modifier.fillMaxWidth().clickable {
                                        start(item, if (versions) {
                                            item.positionFor(displayItem?.anchorAt(position) ?: 0)
                                        } else null)
                                        chooser=null
                                    }.padding(vertical=17.dp), verticalAlignment=Alignment.CenterVertically) {
                                        Glyph(if (selected) "audio" else "play", if (selected) PlayerAccent else PlayerMuted, size=20.dp)
                                        Column(Modifier.weight(1f).padding(start=14.dp)) {
                                            Text(if (versions) item.voice else item.title, fontSize=16.sp, color=if (selected) PlayerAccent else PlayerWhite)
                                            Text(if (versions) "${audioTime(item.durationMs)} · ${item.id.take(8)}" else "${item.voice} · ${audioTime(item.durationMs)}",
                                                Modifier.padding(top=5.dp), fontSize=11.sp, color=PlayerMuted)
                                        }
                                    }
                                    HorizontalDivider(color=PlayerWhite.copy(.08f))
                                }
                            }
                        }
                    }
                    null -> Unit
                }
            }
        }
    }
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.height(48.dp).clip(RoundedCornerShape(12.dp)).background(if (selected) PlayerAccent.copy(.18f) else PlayerWhite.copy(.06f))
        .border(1.dp, if (selected) PlayerAccent.copy(.55f) else Color.Transparent, RoundedCornerShape(12.dp))
        .clickable(role=Role.Button, onClick=onClick), contentAlignment=Alignment.Center) {
        Text(label, fontSize=14.sp, color=if (selected) PlayerAccent else PlayerWhite)
    }
}

@Composable
private fun PlayerIcon(name: String, label: String, enabled: Boolean=true, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(enabled=enabled, role=Role.Button, onClick=onClick)
        .semantics { contentDescription=label }, contentAlignment=Alignment.Center) {
        Glyph(name, PlayerWhite.copy(if (enabled) 1f else .25f), size=26.dp)
        if (name=="back15" || name=="next15") Text("15", fontSize=9.sp, fontWeight=FontWeight.Medium,
            color=PlayerWhite.copy(if (enabled) 1f else .25f))
    }
}

@Composable
private fun PlayerAction(icon: String, label: String, selected: Boolean=false, enabled: Boolean=true, onClick: () -> Unit) {
    val tint=if (selected) PlayerAccent else PlayerWhite.copy(if (enabled) .85f else .3f)
    Column(Modifier.widthIn(min=60.dp).height(64.dp).clip(RoundedCornerShape(10.dp)).clickable(enabled=enabled, role=Role.Button, onClick=onClick),
        horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.Center) {
        Glyph(icon, tint, size=25.dp)
        Text(label, Modifier.padding(top=8.dp), fontSize=11.sp, color=tint, maxLines=1)
    }
}

private fun timerLabel(): String = when {
    AudioPlayback.timerMode == -1 -> "本章结束"
    AudioPlayback.timerRemainingMs > 0 -> audioTime(((AudioPlayback.timerRemainingMs + 999) / 1000 * 1000).toInt())
    else -> "定时"
}

/**
 * The visual player is deliberately shared by imported audio and local
 * realtime TTS. Only the data source and the callbacks differ; this keeps the
 * local path from looking like a separate, unfinished screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnifiedPlayerSurface(
    book: Book,
    artworkArea: Dp,
    artworkHeight: Dp,
    currentText: String?,
    currentLabel: String?,
    position: Int,
    duration: Int,
    positionLabel: String,
    durationLabel: String,
    sliderEnabled: Boolean,
    preparing: Boolean,
    isPlaying: Boolean,
    timerLabel: String,
    timerSelected: Boolean,
    speed: Float,
    chaptersLabel: String,
    previousEnabled: Boolean,
    nextEnabled: Boolean,
    voiceLabel: String,
    voiceEnabled: Boolean,
    onTimer: () -> Unit,
    onSpeed: () -> Unit,
    onChapters: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Int) -> Unit,
    onVoice: () -> Unit,
    onRead: (() -> Unit)?,
) {
    Column(Modifier.fillMaxWidth().height(artworkArea), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        BookCover(book, Modifier.width(artworkHeight * .735f).height(artworkHeight))
        Spacer(Modifier.weight(1f))
        currentLabel?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                fontSize = 11.sp,
                color = PlayerAccent,
                textAlign = TextAlign.Center
            )
        }
        Text(
            currentText?.trim().takeIf { !it.isNullOrBlank() } ?: "准备播放…",
            Modifier.fillMaxWidth().heightIn(min = 54.dp)
                .padding(horizontal = 6.dp)
                .clickable(enabled = onRead != null) { onRead?.invoke() },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            fontFamily = Serif,
            fontSize = 18.sp,
            lineHeight = 28.sp,
            color = PlayerWhite.copy(.88f),
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
    }
    Row(
        Modifier.fillMaxWidth().height(68.dp),
        horizontalArrangement = Arrangement.SpaceAround,
        verticalAlignment = Alignment.CenterVertically
    ) {
        PlayerAction("timer", timerLabel, timerSelected, enabled = true, onClick = onTimer)
        PlayerAction("speed", "语速 ${speedLabel(speed)}", onClick = onSpeed)
        PlayerAction("list", chaptersLabel, enabled = true, onClick = onChapters)
    }
    val sliderMax = duration.coerceAtLeast(1)
    Slider(
        value = position.toFloat().coerceIn(0f, sliderMax.toFloat()),
        onValueChange = { if (sliderEnabled) onSeek(it.toInt()) },
        onValueChangeFinished = {},
        valueRange = 0f..sliderMax.toFloat(),
        enabled = sliderEnabled && !preparing,
        modifier = Modifier.fillMaxWidth().height(32.dp).semantics { contentDescription = "播放进度" },
        colors = SliderDefaults.colors(
            thumbColor = PlayerWhite,
            activeTrackColor = PlayerWhite,
            inactiveTrackColor = PlayerWhite.copy(.22f)
        ),
        thumb = { Box(Modifier.size(12.dp).background(PlayerWhite, CircleShape)) },
        track = { state ->
            SliderDefaults.Track(
                state,
                modifier = Modifier.height(3.dp),
                colors = SliderDefaults.colors(
                    activeTrackColor = PlayerWhite,
                    inactiveTrackColor = PlayerWhite.copy(.22f)
                ),
                thumbTrackGapSize = 0.dp,
                drawStopIndicator = null
            )
        }
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(positionLabel, fontSize = 11.sp, color = PlayerMuted)
        Text(durationLabel, fontSize = 11.sp, color = PlayerMuted)
    }
    Row(
        Modifier.fillMaxWidth().height(96.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        PlayerIcon("back15", "后退 15 秒", enabled = sliderEnabled && !preparing) {
            onSeek(position - 15000)
        }
        PlayerIcon("previousChapter", "上一章", enabled = previousEnabled, onClick = onPrevious)
        Box(
            Modifier.size(74.dp)
                .shadow(10.dp, CircleShape, clip = false)
                .clip(CircleShape)
                .background(PlayerWhite)
                .clickable(enabled = !preparing, role = Role.Button, onClick = onPlayPause)
                .semantics {
                    contentDescription = if (preparing) "正在加载音频"
                    else if (isPlaying) "暂停听书" else "播放听书"
                },
            contentAlignment = Alignment.Center
        ) {
            if (preparing) {
                CircularProgressIndicator(Modifier.size(28.dp), color = PlayerPanel, strokeWidth = 2.dp)
            } else {
                Glyph(if (isPlaying) "playerPause" else "playerPlay", PlayerPanel, size = 31.dp)
            }
        }
        PlayerIcon("nextChapter", "下一章", enabled = nextEnabled, onClick = onNext)
        PlayerIcon("next15", "前进 15 秒", enabled = sliderEnabled && !preparing) {
            onSeek(position + 15000)
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.weight(1f).height(52.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(PlayerWhite.copy(.08f))
                .clickable(enabled = voiceEnabled, onClick = onVoice)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                voiceLabel,
                Modifier.weight(1f),
                fontSize = 13.sp,
                color = if (voiceEnabled) PlayerWhite else PlayerMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (voiceEnabled) Glyph("next", PlayerMuted, Modifier.padding(start = 8.dp), size = 14.dp)
        }
        Box(
            Modifier.height(52.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(PlayerWhite.copy(.08f))
                .clickable(enabled = onRead != null, onClick = { onRead?.invoke() })
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("定位原文", fontSize = 13.sp, color = if (onRead != null) PlayerWhite else PlayerMuted)
        }
    }
}
