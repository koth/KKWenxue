package com.kkwenxue.shanye.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kkwenxue.shanye.data.*
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun IconAction(name: String, label: String, tint: Color = Ink, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick=onClick).semantics { contentDescription = label }, contentAlignment=Alignment.Center) {
        Glyph(name,tint)
    }
}

@Composable
fun HomeScreen(store: ReaderStore, onOpen: (Book) -> Unit, onBookmark: (Bookmark) -> Unit, onAudio: () -> Unit,
    onRemove: (Book) -> Unit = {},
    onSync: () -> Unit = {}, onlineStatuses: Map<String, OnlineSyncStatus> = emptyMap(),
    syncSettings: OnlineSyncSettings = OnlineSyncSettings(true, false),
    onSyncSettings: (OnlineSyncSettings) -> Unit = {}, onCancelSync: (String) -> Unit = {},
    onRetrySync: (Book, OnlineUpdatePlan?) -> Unit = { _, _ -> },
    onPostponeSync: (Book, OnlineUpdatePlan) -> Unit = { _, _ -> }, onRollback: (Book) -> Unit = {}) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(Paper).statusBarsPadding()) {
        Box(Modifier.weight(1f)) {
            when(tab) {
                0 -> Discover(store,onOpen,onAll={tab=1},onSearch={searching=true; tab=1})
                1 -> Shelf(context,store,onOpen,onRemove,searching,query,{searching=!searching},{query=it}, onSync, onlineStatuses,
                    syncSettings, onSyncSettings, onCancelSync, onRetrySync, onPostponeSync, onRollback,
                    )
                else -> Profile(store,onBookmark)
            }
        }
        Column(Modifier.background(SurfaceWarm).navigationBarsPadding()) {
            HorizontalDivider(color = Hairline, thickness = .7.dp)
            Row(Modifier.fillMaxWidth().height(72.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf("书房" to "home", "书架" to "book", "我的" to "user", "听书" to "audio").forEachIndexed { index, (label, icon) ->
                    val selected = tab == index && index < 3
                    val tint = if (selected) Accent else Muted
                    Column(
                        Modifier.weight(1f).fillMaxHeight()
                            .clickable { if (index == 3) onAudio() else tab = index }
                            .padding(top = 8.dp, bottom = 7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            Modifier.width(46.dp).height(31.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (selected) Accent.copy(alpha = .10f) else Color.Transparent),
                            contentAlignment = Alignment.Center
                        ) { Glyph(icon, tint, size = 21.dp) }
                        Spacer(Modifier.height(3.dp))
                        Text(label, fontSize = 11.sp, letterSpacing = .8.sp, color = tint,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
                    }
                }
            }
        }
    }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start=16.dp,end=16.dp,bottom=78.dp))
    }
}

@Composable
private fun Discover(store: ReaderStore, onOpen: (Book) -> Unit, onAll: () -> Unit, onSearch: () -> Unit) {
    val featured = Library.books.firstOrNull { it.id == store.lastBook } ?: Library.books.firstOrNull()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 30.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(13.dp)).background(SurfaceMuted), contentAlignment = Alignment.Center) {
                Glyph("mountain", Accent, size = 24.dp)
            }
            Column(Modifier.padding(start = 11.dp)) {
                Text("山页", fontFamily = Serif, fontSize = 23.sp, letterSpacing = 3.sp,
                    fontWeight = FontWeight.SemiBold, color = Ink)
                Text("SHAN YE", fontSize = 8.sp, letterSpacing = 2.sp, color = Muted)
            }
            Spacer(Modifier.weight(1f))
            Text(
                LocalDate.now().format(DateTimeFormatter.ofPattern("MM.dd")),
                Modifier.clip(RoundedCornerShape(12.dp)).background(SurfaceMuted).padding(horizontal = 11.dp, vertical = 7.dp),
                fontSize = 10.sp, color = Muted, letterSpacing = 1.sp
            )
            IconAction("search", "搜索在线书库", onClick = onSearch)
        }
        Spacer(Modifier.height(30.dp))
        Text("把时间，留给好故事。", Modifier.padding(horizontal = 24.dp), fontFamily = Serif,
            fontWeight = FontWeight.Medium, fontSize = 28.sp, lineHeight = 38.sp, color = Ink, letterSpacing = .7.sp)
        Text("一页一世界，在纸上慢慢抵达。", Modifier.padding(start = 24.dp, top = 10.dp, end = 24.dp),
            fontSize = 13.sp, lineHeight = 21.sp, color = Muted, letterSpacing = .4.sp)
        if (featured == null) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp)
                    .shadow(3.dp, RoundedCornerShape(20.dp), clip = false)
                    .clip(RoundedCornerShape(20.dp)).background(SurfaceWarm)
                    .border(1.dp, Hairline, RoundedCornerShape(20.dp)).padding(vertical = 38.dp, horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(Modifier.size(58.dp).background(SurfaceMuted, CircleShape), contentAlignment = Alignment.Center) {
                    Glyph("book", Accent, size = 30.dp)
                }
                Text("书架还是空的", Modifier.padding(top = 20.dp), fontFamily = Serif, fontSize = 21.sp, color = Ink)
                Text("从在线书库带一本好书回来，\n目录会立即出现在这里。", Modifier.padding(top = 10.dp),
                    fontSize = 12.sp, lineHeight = 20.sp, color = Muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Button(onClick = onSearch, Modifier.padding(top = 24.dp), shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = SurfaceWarm)) {
                    Text("去找一本书", Modifier.padding(horizontal = 10.dp, vertical = 2.dp), fontSize = 13.sp)
                }
            }
            return@Column
        }
        val position = store.resumePosition(featured)
        val progress = store.progress(featured)
        Row(
            Modifier.padding(horizontal = 24.dp, vertical = 28.dp).fillMaxWidth()
                .shadow(4.dp, RoundedCornerShape(20.dp), clip = false)
                .clip(RoundedCornerShape(20.dp)).background(SurfaceWarm)
                .border(1.dp, Hairline, RoundedCornerShape(20.dp))
                .clickable { onOpen(featured) }.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookCover(featured, Modifier.width(104.dp).height(154.dp))
            Column(Modifier.weight(1f).padding(start = 19.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("继续阅读", fontSize = 10.sp, color = Accent, letterSpacing = 1.2.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.weight(1f))
                    Glyph("arrow", Accent.copy(alpha = .72f), size = 17.dp)
                }
                Spacer(Modifier.height(10.dp))
                Text(featured.title, fontFamily = Serif, fontSize = 21.sp, lineHeight = 29.sp,
                    color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(featured.author.ifBlank { "未知作者" } + " 著", Modifier.padding(top = 6.dp),
                    fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("第${position.chapter + 1}章 · " + featured.chapters[position.chapter].title,
                    Modifier.padding(top = 14.dp), fontSize = 10.sp, lineHeight = 16.sp,
                    color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(9.dp))
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = Accent, trackColor = SurfaceMuted, drawStopIndicator = {})
                Text(if (progress == 0f) "从第一页开始" else "已读 ${(progress * 100).toInt()}%",
                    Modifier.padding(top = 7.dp), fontSize = 9.sp, color = Accent)
            }
        }
        Row(Modifier.padding(start = 24.dp, end = 16.dp, bottom = 5.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("我的书架", fontSize = 20.sp, fontFamily = Serif, fontWeight = FontWeight.SemiBold, color = Ink)
                Text("${Library.books.size} 本藏书", Modifier.padding(top = 4.dp), fontSize = 10.sp, color = Muted)
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onAll) {
                Text("查看全部", color = Accent, fontSize = 12.sp)
                Glyph("next", Accent, Modifier.padding(start = 3.dp), size = 13.dp)
            }
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            items(Library.books, key = { it.id }) { book ->
                Column(Modifier.width(110.dp).clickable { onOpen(book) }) {
                    BookCover(book, Modifier.fillMaxWidth().height(162.dp))
                    Text(book.title, Modifier.padding(top = 12.dp), fontSize = 13.sp, color = Ink,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(book.author.ifBlank { "未知作者" } + " · " + book.genre, Modifier.padding(top = 5.dp),
                        fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun Shelf(context: android.content.Context, store: ReaderStore,onOpen:(Book)->Unit,onRemove:(Book)->Unit,searching:Boolean,query:String,onSearch:()->Unit,onQuery:(String)->Unit,onSync:()->Unit,onlineStatuses: Map<String, OnlineSyncStatus>,
    syncSettings: OnlineSyncSettings, onSyncSettings: (OnlineSyncSettings) -> Unit, onCancelSync: (String) -> Unit,
    onRetrySync: (Book, OnlineUpdatePlan?) -> Unit, onPostponeSync: (Book, OnlineUpdatePlan) -> Unit,
    onRollback: (Book) -> Unit) {
    val catalog = remember { CatalogClient() }
    var network by rememberSaveable { mutableStateOf(false) }
    var remoteResults by remember { mutableStateOf<List<CatalogBook>>(emptyList()) }
    var remoteLoading by remember { mutableStateOf(false) }
    var remoteError by remember { mutableStateOf<String?>(null) }
    var selectedRemote by remember { mutableStateOf<CatalogBook?>(null) }
    var importingRemote by remember { mutableStateOf(false) }
    var showSyncSettings by rememberSaveable { mutableStateOf(false) }
    var pendingPlan by remember { mutableStateOf<Pair<Book, OnlineUpdatePlan>?>(null) }
    var pendingRollback by remember { mutableStateOf<Book?>(null) }
    var legacyToLink by remember { mutableStateOf<Book?>(null) }
    var sourceBook by remember { mutableStateOf<Book?>(null) }
    var removeBook by remember { mutableStateOf<Book?>(null) }
    val remoteScope = rememberCoroutineScope()
    LaunchedEffect(network, query) {
        if (!network || query.trim().length < 1) { remoteResults = emptyList(); remoteError = null; remoteLoading = false; return@LaunchedEffect }
        kotlinx.coroutines.delay(300)
        remoteLoading = true; remoteError = null
        runCatching { withContext(Dispatchers.IO) { catalog.search(query) } }
            .onSuccess { remoteResults = it }
            .onFailure { remoteResults = emptyList(); remoteError = it.message ?: "网络搜索失败" }
        remoteLoading = false
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 10.dp, top = 22.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("我的书架", fontFamily = Serif, fontSize = 29.sp, color = Ink, fontWeight = FontWeight.Medium)
                Text("${Library.books.size} 本藏书 · 随时离线阅读", Modifier.padding(top = 5.dp), fontSize = 11.sp, color = Muted)
            }
            IconAction("refresh", "检查在线更新", onClick = onSync)
            IconAction(if (searching) "close" else "search", "搜索书架", onClick = onSearch)
            IconAction("more", "书架更新设置", onClick = { showSyncSettings = true })
        }
        if (searching) {
            OutlinedTextField(
                query,
                onQuery,
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 12.dp),
                placeholder = { Text("搜索书名、作者或类型", fontSize = 13.sp, color = Muted) },
                leadingIcon = { Glyph("search", Muted, size = 19.dp) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = SurfaceMuted,
                    unfocusedContainerColor = SurfaceMuted,
                    focusedBorderColor = Accent.copy(alpha = .35f),
                    unfocusedBorderColor = Color.Transparent,
                    cursorColor = Accent
                )
            )
            Row(
                Modifier.padding(horizontal = 24.dp, vertical = 2.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp)).background(SurfaceMuted).padding(4.dp)
            ) {
                listOf("本地" to false, "全网" to true).forEach { (label, value) ->
                    val selected = network == value
                    Box(
                        Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(10.dp))
                            .background(if (selected) SurfaceWarm else Color.Transparent)
                            .clickable { network = value },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, color = if (selected) Accent else Muted, fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (searching && network) {
            when {
                remoteLoading -> Row(Modifier.fillMaxWidth().padding(42.dp), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp), color = Accent, strokeWidth = 2.dp)
                }
                remoteError != null -> Text(remoteError ?: "网络搜索失败", Modifier.padding(24.dp), color = Danger, fontSize = 13.sp)
                query.isBlank() -> Column(Modifier.fillMaxWidth().padding(42.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Glyph("search", Muted, size = 28.dp)
                    Text("输入书名或作者，发现下一本好书。", Modifier.padding(top = 14.dp),
                        color = Muted, fontSize = 12.sp, lineHeight = 20.sp)
                }
                query.isNotBlank() && remoteResults.isEmpty() -> Text("全网没有找到匹配的书，换个关键词试试。",
                    Modifier.padding(32.dp), color = Muted, fontSize = 13.sp, lineHeight = 21.sp)
                else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(remoteResults, key = { it.id }) { item ->
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp)).background(SurfaceWarm)
                                .border(1.dp, Hairline, RoundedCornerShape(17.dp))
                                .clickable { selectedRemote = item }.padding(18.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(item.title, Modifier.weight(1f), fontFamily = Serif, fontSize = 19.sp,
                                    color = Ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(item.status, Modifier.padding(start = 10.dp).clip(RoundedCornerShape(8.dp))
                                    .background(Accent.copy(alpha = .08f)).padding(horizontal = 8.dp, vertical = 4.dp),
                                    fontSize = 9.sp, color = Accent)
                            }
                            Text("${item.author} · ${item.category}", Modifier.padding(top = 8.dp), fontSize = 11.sp, color = Muted)
                            Text("${item.wordsLabel} · 更新 ${item.lastUpdate.ifBlank { "未知" }}",
                                Modifier.padding(top = 8.dp), fontSize = 10.sp, color = Muted)
                            Text(item.latestChapter.ifBlank { "暂无最新章节" }, Modifier.padding(top = 9.dp),
                                fontSize = 11.sp, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        } else {
            val books = Library.books.filter {
                !searching || query.isBlank() || it.title.contains(query) || it.author.contains(query) || it.genre.contains(query)
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 26.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (books.isEmpty()) item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 32.dp)
                            .clip(RoundedCornerShape(18.dp)).background(SurfaceWarm)
                            .border(1.dp, Hairline, RoundedCornerShape(18.dp)).padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Glyph("book", Muted, size = 32.dp)
                        Text(if (Library.books.isEmpty()) "书架还是空的" else "没有找到这本书",
                            Modifier.padding(top = 15.dp), fontFamily = Serif, fontSize = 18.sp, color = Ink)
                        Text(if (Library.books.isEmpty()) "从在线书库导入一本喜欢的书。" else "换个关键词，或去全网书库找找。",
                            Modifier.padding(top = 8.dp), color = Muted, fontSize = 12.sp)
                        TextButton(onClick = { if (!searching) onSearch(); network = true }) {
                            Text("在全网找书", color = Accent)
                        }
                    }
                }
                items(books, key = { it.id }) { book ->
                    var actionsOpen by remember(book.id) { mutableStateOf(false) }
                    val progress = store.progress(book)
                    val syncStatus = onlineStatuses[book.id] ?: OnlineSyncStatus("idle")
                    Column(
                        Modifier.fillMaxWidth().shadow(2.dp, RoundedCornerShape(18.dp), clip = false)
                            .clip(RoundedCornerShape(18.dp)).background(SurfaceWarm)
                            .border(1.dp, Hairline, RoundedCornerShape(18.dp))
                    ) {
                        Row(
                            Modifier.fillMaxWidth().clickable { onOpen(book) }.padding(16.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            BookCover(book, Modifier.width(78.dp).height(116.dp))
                            Column(Modifier.weight(1f).padding(start = 16.dp, top = 2.dp)) {
                                Text(book.title, fontFamily = Serif, fontSize = 19.sp, lineHeight = 26.sp,
                                    color = Ink, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(book.author.ifBlank { "未知作者" } + " · " + book.genre,
                                    Modifier.padding(top = 7.dp), fontSize = 11.sp, color = Muted,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(book.subtitle, Modifier.padding(top = 9.dp), fontSize = 10.sp,
                                    color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(13.dp))
                                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(2.dp),
                                    color = Accent, trackColor = SurfaceMuted, drawStopIndicator = {})
                                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(4.dp).background(Success, CircleShape))
                                    Text(if (book.catalogBookId != null) "在线书库" else "已离线",
                                        Modifier.padding(start = 5.dp), fontSize = 9.sp, color = Success)
                                    Spacer(Modifier.weight(1f))
                                    Text(if (progress == 0f) "未开始" else "已读 ${(progress * 100).toInt()}%",
                                        fontSize = 9.sp, color = Accent)
                                }
                            }
                            Box {
                                IconAction("more", "《${book.title}》更多操作", tint = Muted, onClick = { actionsOpen = true })
                                DropdownMenu(
                                    expanded = actionsOpen,
                                    onDismissRequest = { actionsOpen = false },
                                    modifier = Modifier.background(SurfaceWarm)
                                ) {
                                    if (book.catalogBookId != null) {
                                        DropdownMenuItem(
                                            text = { Text("切换来源", color = Ink) },
                                            onClick = { actionsOpen = false; sourceBook = book }
                                        )
                                    } else if (book.isLegacyOnlineImport && Library.books.none { it.legacyBookId == book.id }) {
                                        DropdownMenuItem(
                                            text = { Text("关联在线书籍", color = Ink) },
                                            onClick = { actionsOpen = false; legacyToLink = book }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("移除本地书籍", color = Danger) },
                                        onClick = { actionsOpen = false; removeBook = book }
                                    )
                                }
                            }
                        }
                        if (book.catalogBookId != null && syncStatus.state != "idle") {
                            OnlineShelfStatus(
                                syncStatus,
                                onCancel = { onCancelSync(book.id) },
                                onRetry = { onRetrySync(book, null) },
                                onPlan = { pendingPlan = book to it },
                                onRollback = { pendingRollback = book },
                                onSwitchSource = { sourceBook = book },
                                modifier = Modifier.padding(start = 110.dp, end = 16.dp, bottom = 14.dp)
                            )
                        }
                    }
                }
            }
        }
    }
    selectedRemote?.let { item ->
        val existing = Library.books.firstOrNull {
            it.catalogBookId == item.catalogBookId &&
                (item.sourceKey == null || it.catalogSourceKey == item.sourceKey)
        }
        if (existing != null) {
            AlertDialog(onDismissRequest={ selectedRemote = null }, title={ Text(existing.title) },
                text={ Text("这本书已经在书架上。") },
                confirmButton={ TextButton(onClick={ selectedRemote = null; onOpen(existing) }) { Text("打开本地版本") } })
        } else {
        CatalogBookDialog(item, context, catalog, importingRemote,
            onDismiss={ if (!importingRemote) selectedRemote = null },
            onImported={ book -> Library.addImported(book); importingRemote = false; selectedRemote = null; onOpen(book) },
            setImporting={ importingRemote = it })
        }
    }
    if (showSyncSettings) AlertDialog(onDismissRequest={ showSyncSettings = false },
        title={ Text("在线书籍更新") },
        text={ Column {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("自动更新章节目录", Modifier.weight(1f))
                Switch(syncSettings.automatic, { onSyncSettings(syncSettings.copy(automatic=it)) })
            }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("仅在不限流量网络更新", Modifier.weight(1f))
                Switch(syncSettings.unmeteredOnly, { onSyncSettings(syncSettings.copy(unmeteredOnly=it)) })
            }
            Text("正文在阅读时按章加载。暂停更新不影响检查目录和离线阅读。", fontSize=12.sp, color=Muted)
        } },
        confirmButton={ TextButton(onClick={ showSyncSettings = false }) { Text("完成") } })
    pendingPlan?.let { (book, plan) ->
        OnlinePlanDialog(plan, onConfirm={ pendingPlan = null; onRetrySync(book, plan) },
            onLater={ pendingPlan = null; onPostponeSync(book, plan) }, onDismiss={ pendingPlan = null })
    }
    pendingRollback?.let { book ->
        AlertDialog(onDismissRequest={ pendingRollback = null }, title={ Text("恢复上一版目录？") },
            text={ Text("仅恢复本书的章节目录。已缓存的正文不会还原。同一版本可手动重新更新。") },
            dismissButton={ TextButton(onClick={ pendingRollback = null }) { Text("取消") } },
            confirmButton={ TextButton(onClick={ pendingRollback = null; onRollback(book) }) { Text("恢复上一版本") } })
    }
    legacyToLink?.let { legacy ->
        val linkCatalog = remember { CatalogClient() }
        LegacyLinkDialog(legacy, linkCatalog, context, onDismiss={ legacyToLink = null }, onLinked={ online ->
            Library.addImported(online)
            store.copyLegacyAnchors(legacy, online)
            legacyToLink = null
            onOpen(online)
        })
    }
    sourceBook?.let { book ->
        SourceSwitchDialog(
            book = book,
            catalog = catalog,
            context = context,
            onDismiss = { sourceBook = null },
            onSwitched = { updated ->
                OnlineLibrarySync.clearStatus(updated.id)
                Library.addImported(updated)
                sourceBook = null
                onOpen(updated)
            }
        )
    }
    removeBook?.let { book ->
        AlertDialog(
            onDismissRequest = { removeBook = null },
            title = { Text("移除本地书籍") },
            text = { Text("将删除《${book.title}》的本地书籍记录、章节缓存、听书音频和阅读进度，在线书库中的原书不受影响。") },
            dismissButton = { TextButton(onClick = { removeBook = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = { removeBook = null; onRemove(book) }) {
                    Text("移除", color = Color(0xFFAA5544))
                }
            }
        )
    }
}

@Composable
internal fun LegacyOnlineAction(linked: Boolean, onLink: () -> Unit) {
    if (linked) {
        Text("旧版离线备份", Modifier.padding(start=100.dp, top=6.dp), fontSize=11.sp, color=Muted)
    } else {
        TextButton(onClick=onLink, modifier=Modifier.padding(start=94.dp)) { Text("关联在线书籍") }
    }
}

@Composable
private fun LegacyLinkDialog(legacy: Book, catalog: CatalogClient, context: android.content.Context,
    onDismiss: () -> Unit, onLinked: (Book) -> Unit) {
    var search by remember { mutableStateOf(legacy.title) }
    var options by remember { mutableStateOf<List<CatalogBook>>(emptyList()) }
    var selection by remember { mutableStateOf<CatalogBook?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(search) {
        options = emptyList()
        problem = null
        delay(300)
        try { options = runInterruptible(Dispatchers.IO) { catalog.search(search) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { problem = e.message ?: "无法搜索在线书库" }
    }
    AlertDialog(onDismissRequest={ if (!busy) onDismiss() },
        title={ Text("关联在线书籍") },
        text={ Column(Modifier.heightIn(max=340.dp).verticalScroll(rememberScrollState())) {
            Text("原书：《${legacy.title}》 · ${legacy.author}。关联后原书和原音频仍会保留。")
            val candidate = selection
            if (candidate == null) {
                OutlinedTextField(search, { search = it }, label={ Text("搜索在线书名") }, singleLine=true)
                options.forEach { item ->
                    Text("${item.title} · ${item.author}", Modifier.fillMaxWidth().clickable { selection = item }
                        .padding(vertical=10.dp))
                }
            } else {
                Text("所选：《${candidate.title}》 · ${candidate.author}", Modifier.padding(top=10.dp), fontWeight=FontWeight.Medium)
                Text("请确认书名和作者。无法迁移的进度需重新定位，原书始终可读。", fontSize=12.sp, color=Muted)
                if (!busy) TextButton(onClick={ selection = null }) { Text("重新选择") }
            }
            if (busy) Text("正在通过服务器中转取得正文…", Modifier.padding(top=10.dp), color=Accent)
            problem?.let { Text(it, Modifier.padding(top=8.dp), color=Color(0xFFAA5544)) }
        } },
        dismissButton={ TextButton(enabled=!busy, onClick=onDismiss) { Text("取消") } },
        confirmButton={ Button(enabled=selection != null && !busy, onClick={
            val chosen = selection ?: return@Button
            busy = true; problem = null
            scope.launch {
                try {
                    val online = downloadCatalogBook(context, catalog, chosen)
                    val linked = withContext(Dispatchers.IO) {
                        BookDatabase(context.applicationContext).use { it.linkLegacy(legacy.id, online) }
                    }
                    onLinked(linked)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { problem = e.message ?: "关联失败，原书未改动" }
                finally { busy = false }
            }
        }) { Text("确认关联") } })
}

@Composable
internal fun OnlineShelfStatus(status: OnlineSyncStatus, onCancel: () -> Unit, onRetry: () -> Unit,
    onPlan: (OnlineUpdatePlan) -> Unit, onRollback: () -> Unit, modifier: Modifier = Modifier,
    onSwitchSource: () -> Unit = {}) {
    val label = when (status.state) {
        "checking" -> "检查中"
        "syncing" -> "正在更新章节目录"
        "source_issue" -> "当前书源暂不可用"
        "planning" -> "服务器正在准备更新"
        "fetching" -> "服务器正在获取正文"
        "relaying" -> "正在中转"
        "downloading" -> "正在下载"
        "validating" -> "正在校验"
        "applying" -> "正在保存章节"
        "completed" -> "已更新"
        "available" -> "有更新"
        "needs_confirmation" -> "更新待确认"
        "postponed" -> "稍后更新"
        "failed" -> "检查或更新失败"
        "cancelled" -> "已取消等待"
        "paused" -> "更新已暂停"
        "rolled_back" -> "已回滚"
        "up_to_date" -> "目录暂无变化"
        else -> "待检查"
    }
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(SurfaceMuted).padding(12.dp)) {
        Text(label, fontSize = 11.sp, color = if (status.state in setOf("failed", "source_issue")) Danger else Accent)
        if (status.checkedAt > 0 && status.state !in setOf("failed", "source_issue")) {
            val date = Instant.ofEpochMilli(status.checkedAt).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            Text("上次成功检查 $date", fontSize=10.sp, color=Muted)
        }
        status.latestTitle?.takeIf { it.isNotBlank() && status.state in setOf("completed", "up_to_date", "needs_confirmation", "postponed") }?.let {
            Text("最新：$it", fontSize=11.sp, color=Muted, maxLines=2)
        }
        if (status.newChapters > 0 && status.state in setOf("needs_confirmation", "postponed")) {
            Text("比本地多 ${status.newChapters} 章", fontSize=11.sp, color=Muted)
        }
        status.message?.let { Text(it, fontSize=11.sp, color=Muted) }
        val plan = status.plan
        if (status.state == "downloading" && plan != null) {
            LinearProgressIndicator(progress = { (status.downloaded.toFloat() / plan.bytes).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(top = 5.dp), color = Accent, trackColor = Rule)
        }
        when (status.state) {
            "checking", "syncing", "planning", "fetching", "relaying", "downloading" ->
                TextButton(onClick=onCancel) { Text("取消等待") }
            "source_issue" -> {
                TextButton(onClick=onSwitchSource) { Text("切换来源") }
                TextButton(onClick=onRetry) { Text("重新检查") }
            }
            "failed", "cancelled", "paused", "available", "rolled_back" ->
                TextButton(onClick=onRetry) { Text("重试更新") }
            "needs_confirmation", "postponed" -> if (plan != null) {
                TextButton(onClick={ onPlan(plan) }) { Text("查看更新计划") }
            }
        }
        if (status.canRollback && status.state in setOf("completed", "up_to_date", "needs_confirmation", "postponed")) {
            TextButton(onClick=onRollback) { Text("回滚目录") }
        }
    }
}

@Composable
internal fun SourceSwitchDialog(
    book: Book,
    catalog: CatalogClient,
    context: android.content.Context,
    onDismiss: () -> Unit,
    onSwitched: (Book) -> Unit
) {
    var sources by remember { mutableStateOf<List<CatalogSource>>(emptyList()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var checkingSource by remember { mutableStateOf<String?>(null) }
    var resolvedCatalogBookId by remember(book.id) { mutableStateOf<Long?>(null) }
    var shorterDirectory by remember(book.activeRevision, selected) { mutableStateOf<Book?>(null) }
    val scope = rememberCoroutineScope()
    val currentSourceKey = book.catalogSourceKey
    LaunchedEffect(book.id, book.catalogBookId, currentSourceKey) {
        try {
            val result = withContext(Dispatchers.IO) {
                catalog.sources(
                    requireNotNull(book.catalogBookId),
                    currentSourceKey,
                    expectedTitle = book.title,
                    expectedAuthor = book.author
                )
            }
            resolvedCatalogBookId = result.bookId
            sources = result.items
                .filter { it.sourceKey.isNotBlank() && it.state != "mismatch" }
                .distinctBy { it.sourceKey }
            selected = sources.firstOrNull { it.sourceKey != currentSourceKey && it.available }?.sourceKey
        } catch (e: Exception) {
            error = e.message ?: "无法读取来源列表"
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("切换在线来源") },
        text = {
            Column {
                Text("不会创建第二本书，阅读进度和书签仍保留。")
                Text(
                    if (currentSourceKey == null) {
                        "当前来源：未记录（请选择来源）"
                    } else {
                        "当前来源：${sources.firstOrNull { it.sourceKey == currentSourceKey }?.displayName ?: currentSourceKey}（$currentSourceKey）"
                    },
                    Modifier.padding(top = 8.dp),
                    color = Muted,
                    fontSize = 12.sp
                )
                if (sources.isEmpty() && error == null) {
                    CircularProgressIndicator(Modifier.padding(top = 14.dp).size(20.dp), color = Accent)
                }
                sources.forEach { source ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = source.available && !busy) { selected = source.sourceKey }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected == source.sourceKey,
                            { selected = source.sourceKey },
                            enabled = source.available && !busy
                        )
                        Column {
                            Text("${source.displayName}（${source.sourceKey}）")
                            Text(
                                when {
                                    source.state == "mismatch" ->
                                        "来源信息与《${book.title}》不匹配，已禁止切换"
                                    !source.enabled -> "来源已停用"
                                    source.state == "stale" -> "章节目录有冲突，等待书源恢复"
                                    source.available -> "${source.title} · ${source.author}"
                                    else -> "本书暂无此来源"
                                },
                                fontSize = 11.sp,
                                color = if (source.available) Muted else Color(0xFFAA5544)
                            )
                            if (!source.available && source.enabled && source.state !in setOf("stale", "rejected", "disabled")) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = {
                                        busy = true
                                        checkingSource = source.sourceKey
                                        error = null
                                        scope.launch {
                                            try {
                                                val catalogBookId = resolvedCatalogBookId
                                                    ?: requireNotNull(book.catalogBookId)
                                                val checked = withContext(Dispatchers.IO) {
                                                    catalog.checkSource(catalogBookId, source.sourceKey)
                                                }
                                                resolvedCatalogBookId = checked.bookId
                                                sources = checked.items
                                                    .filter { it.sourceKey.isNotBlank() && it.state != "mismatch" }
                                                    .distinctBy { it.sourceKey }
                                                selected = checked.items
                                                    .firstOrNull { it.sourceKey == source.sourceKey && it.available }
                                                    ?.sourceKey
                                                error = checked.message
                                            } catch (e: Exception) {
                                                error = e.message ?: "检测来源失败"
                                            } finally {
                                                checkingSource = null
                                                busy = false
                                            }
                                        }
                                    }
                                ) {
                                    Text(if (checkingSource == source.sourceKey) "检测中…" else "检测并绑定")
                                }
                            }
                        }
                    }
                }
                error?.let { Text(it, Modifier.padding(top = 8.dp), color = Color(0xFFAA5544)) }
                if (busy) Text("正在加载新来源目录…", Modifier.padding(top = 8.dp), color = Accent)
                shorterDirectory?.let { candidate ->
                    Text("新来源只有 ${candidate.chapters.size} 章，当前目录有 ${book.chapters.size} 章。" +
                        "新来源末章为《${candidate.chapters.last().title}》。切换后，缺少的章节将不再显示。",
                        Modifier.padding(top = 8.dp), color = Danger, fontSize = 12.sp)
                }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            Button(enabled = selected != null && selected != currentSourceKey && !busy, onClick = {
                val source = selected ?: return@Button
                busy = true
                error = null
                scope.launch {
                    try {
                        val catalogBookId = resolvedCatalogBookId ?: requireNotNull(book.catalogBookId)
                        val item = CatalogBook(
                            id = catalogBookId,
                            title = book.title,
                            author = book.author,
                            category = book.genre,
                            status = "",
                            words = 0,
                            chapterNo = book.chapters.size.toLong(),
                            lastUpdate = "",
                            latestChapter = "",
                            latestChapterId = book.remoteLatestChapterId,
                            sourceKey = source
                        )
                        val switched = shorterDirectory ?: downloadCatalogBook(context, catalog, item)
                            .copy(id = book.id, legacyBookId = book.legacyBookId)
                        if (shorterDirectory == null && switched.chapters.size < book.chapters.size) {
                            shorterDirectory = switched
                            return@launch
                        }
                        val saved = withContext(Dispatchers.IO) {
                            BookDatabase(context.applicationContext).use { db ->
                                db.save(switched, book.activeRevision)
                                db.load(book.id).firstOrNull() ?: switched
                            }
                        }
                        onSwitched(saved)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.message ?: "切换来源失败"
                    } finally {
                        busy = false
                    }
                }
            }) { Text(if (shorterDirectory != null) "仍然切换" else "切换") }
        }
    )
}

@Composable
internal fun OnlinePlanDialog(plan: OnlineUpdatePlan, onConfirm: () -> Unit, onLater: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest=onDismiss, title={ Text("确认目录更新") },
        text={ Column(Modifier.heightIn(max=340.dp).verticalScroll(rememberScrollState())) {
            Text("更新会改动已有章节或顺序。可回滚目录，已失效的正文缓存需重新加载。")
            if (plan.bytes > 0) Text("预计下载 ${"%.1f".format(plan.bytes / 1024.0)} KB")
            if (plan.reordered) Text("章节位置或顺序有变化")
            listOf("新增" to plan.added, "变更" to plan.modified, "删除" to plan.deleted).forEach { (label, titles) ->
                Text("$label ${titles.size} 章", Modifier.padding(top=8.dp), fontWeight=FontWeight.Medium)
                titles.take(20).forEach { Text(it, fontSize=12.sp) }
                if (titles.size > 20) Text("另有 ${titles.size - 20} 章", fontSize=12.sp)
            }
        } },
        dismissButton={ TextButton(onClick=onLater) { Text("稍后") } },
        confirmButton={ TextButton(onClick=onConfirm) { Text("确认更新") } })
}

@Composable
private fun CatalogBookDialog(item: CatalogBook, context: android.content.Context, catalog: CatalogClient, importing: Boolean,
    onDismiss: () -> Unit, onImported: (Book) -> Unit, setImporting: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf("") }
    var sourceMenu by remember { mutableStateOf(false) }
    val sourceOptions = item.sources.filter { it.available && it.enabled }.ifEmpty {
        if (item.sources.isNotEmpty()) emptyList()
        else item.sourceKey?.let { listOf(CatalogSource(it, "", item.title, item.author, "confirmed", true)) }.orEmpty()
    }
    var selectedSource by remember {
        mutableStateOf(
            item.sourceKey?.takeIf { key -> sourceOptions.any { it.sourceKey == key } }
                ?: sourceOptions.firstOrNull()?.sourceKey
        )
    }
    AlertDialog(onDismissRequest=onDismiss, containerColor=Paper,
        title={Text(item.title, fontFamily=Serif, color=Ink)},
        text={Column { Text("${item.author} · ${item.category} · ${item.status}", color=Muted, fontSize=12.sp)
            if (sourceOptions.size > 1) {
                Box {
                    TextButton(onClick={ sourceMenu = true }) {
                        Text("来源：${selectedSource ?: "未选择"}")
                    }
                    DropdownMenu(expanded=sourceMenu, onDismissRequest={ sourceMenu = false }) {
                        sourceOptions.forEach { source ->
                            DropdownMenuItem(
                                text={
                                    Text("${source.displayName}（${source.sourceKey}）")
                                },
                                onClick={
                                    selectedSource = source.sourceKey
                                    sourceMenu = false
                                }
                            )
                        }
                    }
                }
            }
            Text("${item.wordsLabel} · ${item.chapterNo} 章 · 更新 ${item.lastUpdate.ifBlank { "未知" }}", Modifier.padding(top=10.dp), color=Muted, fontSize=12.sp)
            Text(item.latestChapter.ifBlank { "暂无最新章节" }, Modifier.padding(top=10.dp), color=Ink, fontSize=13.sp)
            if (sourceOptions.isEmpty()) {
                Text(
                    "没有与本书书名和作者匹配的可用来源",
                    Modifier.padding(top = 12.dp),
                    color = Color(0xFFAA5544),
                    fontSize = 12.sp
                )
            }
            if (error != null) Text(error ?: "", Modifier.padding(top=12.dp), color=Color(0xFFAA5544), fontSize=12.sp)
            if (importing) Row(Modifier.padding(top=16.dp), verticalAlignment=Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), color=Accent, strokeWidth=2.dp); Text(phase, Modifier.padding(start=10.dp), color=Muted, fontSize=12.sp) }
        }},
        dismissButton={ TextButton(enabled=!importing, onClick=onDismiss) { Text("关闭", color=Muted) } },
        confirmButton={ Button(enabled=!importing && selectedSource != null, onClick={
            setImporting(true); error = null
            scope.launch {
                try {
                    val imported = downloadCatalogBook(
                        context,
                        catalog,
                        item.copy(sourceKey = selectedSource),
                    ) { phase = it }
                    val book = withContext(Dispatchers.IO) {
                        BookDatabase(context.applicationContext).use { it.saveOnlineImport(imported) }
                    }
                    onImported(book)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    error = e.message ?: "导入失败"
                } finally { setImporting(false) }
            }
        }) { Text("导入正文") } })
}

private suspend fun downloadCatalogBook(context: android.content.Context, catalog: CatalogClient, item: CatalogBook,
    phase: (String) -> Unit = {}): Book {
    phase("正在读取章节目录…")
    val manifest=runInterruptible(Dispatchers.IO){catalog.completeManifest(item.catalogBookId, item.sourceKey)}
    val chapters=manifest.chapters
    val revision=manifest.revision
    phase("目录已就绪，共 ${chapters.size} 章")
    return Book(
        id = "online:catalog:${item.catalogBookId}", title = item.title, author = item.author,
        genre = item.category, subtitle = "${chapters.size} 章 · 在线目录",
        description = "从在线书库导入，正文按章节加载。", cover = 1,
        chapters = chapters.sortedBy { it.index }.map { ref ->
            Chapter("online:catalog:${item.catalogBookId}:chapter:${ref.chapterId}", ref.title, "", ref.bodySha256)
        }, remoteSource = item.sourceKey ?: "suduguu", remoteBookId = item.catalogBookId,
        catalogBookId = item.catalogBookId,
        activeRevision = revision, remoteLatestChapterId = item.latestChapterId,
        remoteLatestVersion = revision
    )
}

@Composable
private fun Profile(store:ReaderStore,onBookmark:(Bookmark)->Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=24.dp)) {
        Row(Modifier.fillMaxWidth().padding(top=35.dp),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.size(62.dp).background(Color(0xFFE6E9DE),CircleShape),contentAlignment=Alignment.Center) { Glyph("mountain",Color(0xFF78836E),size=30.dp) }
            Column(Modifier.padding(start=18.dp)) {
                Text("山间读者",fontFamily=Serif,fontSize=24.sp,color=Ink)
                Text("慢一点，也很好。",Modifier.padding(top=7.dp),fontSize=12.sp,color=Muted)
            }
        }
        Spacer(Modifier.height(32.dp))
        Row(Modifier.fillMaxWidth().background(Color(0xFFEFECE4),RoundedCornerShape(12.dp)).padding(vertical=24.dp)) {
            listOf(Library.books.size.toString() to "离线藏书",store.pagesRead.toString() to "累计翻页",store.bookmarks.size.toString() to "我的书签",store.comments.size.toString() to "我的评论").forEach { (value,label) ->
                Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                    Text(value,fontSize=27.sp,fontFamily=Serif,color=Ink)
                    Text(label,Modifier.padding(top=6.dp),fontSize=10.sp,color=Muted)
                }
            }
        }
        Text("我的书签",Modifier.padding(top=33.dp,bottom=18.dp),fontSize=19.sp,fontFamily=Serif,color=Ink)
        if(store.bookmarks.isEmpty()) {
            Column(Modifier.fillMaxWidth().border(1.dp,Rule,RoundedCornerShape(12.dp)).padding(25.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                Glyph("bookmark",Muted,size=27.dp)
                Text("留住故事里的某一页",Modifier.padding(top=14.dp),fontSize=13.sp,color=Ink)
                Text("阅读时轻点屏幕，点右上角添加书签。",Modifier.padding(top=8.dp),fontSize=10.sp,color=Muted)
            }
        } else store.bookmarks.forEach { mark ->
            val book=Library.book(mark.bookId)
            val position = store.positionFor(book, mark)
            Column(Modifier.fillMaxWidth().padding(bottom=14.dp).background(Color(0xFFEEEBE3),RoundedCornerShape(10.dp)).clickable(enabled=position!=null) { onBookmark(mark) }.padding(18.dp)) {
                Text(mark.quote,fontFamily=Serif,fontSize=15.sp,lineHeight=25.sp,color=Ink,maxLines=3)
                Text("《${book.title}》 · " + (position?.let { "第${it.chapter+1}章" } ?: "原文已变更，请重新定位"),
                    Modifier.padding(top=12.dp),fontSize=10.sp,color=Accent)
            }
        }
        if (store.comments.isNotEmpty()) {
            Text("我的评论",Modifier.padding(top=29.dp,bottom=18.dp),fontSize=19.sp,fontFamily=Serif,color=Ink)
            store.comments.forEach { comment ->
                Column(Modifier.fillMaxWidth().padding(bottom=14.dp).background(Color(0xFFE9EDE5),RoundedCornerShape(10.dp)).padding(18.dp)) {
                    Text(comment.body,fontSize=13.sp,color=Ink,lineHeight=22.sp)
                    Text("“${comment.quote}”",Modifier.padding(top=10.dp),fontFamily=Serif,fontSize=13.sp,color=Muted,maxLines=2)
                    val commentedBook=Library.book(comment.bookId)
                    val relocated = comment.anchor?.locate(commentedBook, comment.end - comment.start)
                    Text("《${commentedBook.title}》 · " + if (store.commentNeedsRelocation(commentedBook, comment))
                        "原文已变更，请重新定位" else "第${(relocated?.chapter ?: comment.chapter)+1}章",
                        Modifier.padding(top=9.dp),fontSize=10.sp,color=Accent)
                }
            }
        }
        HorizontalDivider(Modifier.padding(top=30.dp),color=Rule)
        Row(Modifier.padding(vertical=23.dp),verticalAlignment=Alignment.CenterVertically) {
            Glyph("leaf",Muted,size=19.dp)
            Text("所有故事已保存在本机，随时离线阅读。",Modifier.padding(start=10.dp),fontSize=11.sp,color=Muted)
        }
        Text("山页  0.5.1  /  精品小说阅读原型",fontSize=10.sp,color=Muted.copy(.7f),modifier=Modifier.padding(bottom=28.dp))
    }
}
