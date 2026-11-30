package com.kkwenxue.shanye

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kkwenxue.shanye.data.AudioLibrary
import com.kkwenxue.shanye.data.Library
import com.kkwenxue.shanye.data.ReaderStore
import com.kkwenxue.shanye.ui.AudioPlayerScreen
import com.kkwenxue.shanye.ui.HomeScreen
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VisualDesignInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun shelfKeepsManagementActionsInsideBookOverflowMenu() {
        val book = TestBooks.reader.copy(
            subtitle = "3 章 · 在线目录",
            remoteBookId = 42L,
            catalogBookId = 42L,
            remoteSource = "suduguu"
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                Library.restoreImported(listOf(book))
                val store = ReaderStore(host)
                host.setContent {
                    MaterialTheme {
                        HomeScreen(store, onOpen = {}, onBookmark = {}, onAudio = {})
                    }
                }
            }
            instrumentation.waitForIdleSync()
            assertNotNull(findText("继续阅读"))
            clickText("书架")
            assertNotNull(findText("阅读测试书"))
            assertNull(findText("切换来源", timeoutMs = 250))
            assertNull(findText("移除本地书籍", timeoutMs = 250))
            clickDescription("《阅读测试书》更多操作")
            assertNotNull(findText("切换来源"))
            assertNotNull(findText("移除本地书籍"))
        }
        Library.restoreImported(emptyList())
    }

    @Test
    fun emptyLibraryLeadsToCalmOnlineSearch() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                Library.restoreImported(emptyList())
                val store = ReaderStore(host)
                host.setContent {
                    MaterialTheme {
                        HomeScreen(store, onOpen = {}, onBookmark = {}, onAudio = {})
                    }
                }
            }
            instrumentation.waitForIdleSync()
            assertNotNull(findText("书架还是空的"))
            clickText("去找一本书")
            clickText("全网")
            assertNotNull(findText("输入书名或作者，发现下一本好书。"))
        }
    }

    @Test
    fun playerCollectsImportAndServerSynthesisInsideOverflowMenu() {
        val book = TestBooks.reader
        lateinit var audioLibrary: AudioLibrary
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                Library.restoreImported(listOf(book))
                audioLibrary = AudioLibrary(host)
                host.setContent {
                    MaterialTheme {
                        AudioPlayerScreen(
                            book = book,
                            library = audioLibrary,
                            items = emptyList(),
                            onImported = {},
                            onClose = { _ -> },
                            onRead = { _, _ -> },
                            availableBooks = listOf(book)
                        )
                    }
                }
            }
            instrumentation.waitForIdleSync()
            assertNull(findText("派发合成", timeoutMs = 250))
            clickDescription("听书更多操作")
            assertNotNull(findText("派发合成"))
            assertNotNull(findText("导入听书包"))
        }
        audioLibrary.close()
        Library.restoreImported(emptyList())
    }

    private fun findText(label: String, timeoutMs: Long = 6_000): AccessibilityNodeInfo? =
        find(timeoutMs) { it.text?.toString() == label }

    private fun findDescription(label: String, timeoutMs: Long = 6_000): AccessibilityNodeInfo? =
        find(timeoutMs) { it.contentDescription?.toString() == label }

    private fun find(timeoutMs: Long, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            instrumentation.uiAutomation.rootInActiveWindow?.let(queue::add)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (predicate(node)) return node
                repeat(node.childCount) { index -> node.getChild(index)?.let(queue::add) }
            }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        return null
    }

    private fun clickText(label: String) = requireNotNull(findText(label)).click()

    private fun clickDescription(label: String) = requireNotNull(findDescription(label)).click()

    private fun AccessibilityNodeInfo.click() {
        var node: AccessibilityNodeInfo? = this
        while (node != null) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                instrumentation.waitForIdleSync()
                return
            }
            node = node.parent
        }
        throw AssertionError("节点不可点击")
    }
}
