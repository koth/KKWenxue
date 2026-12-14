package com.kkwenxue.shanye

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kkwenxue.shanye.data.OnlineSyncStatus
import com.kkwenxue.shanye.data.OnlineUpdatePlan
import com.kkwenxue.shanye.ui.LegacyOnlineAction
import com.kkwenxue.shanye.ui.OnlinePlanDialog
import com.kkwenxue.shanye.ui.OnlineShelfStatus
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class OnlineShelfInstrumentedTest {
    @Test fun unavailableSourceOffersSwitchAndRetryWithoutShowingUnverifiedMetadata() {
        val switched = AtomicBoolean(false)
        val retried = AtomicBoolean(false)
        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                host.setContent {
                    MaterialTheme {
                        OnlineShelfStatus(
                            OnlineSyncStatus("source_issue", checkedAt = 123, latestTitle = "第1303章 监控",
                                latestCount = 3167, newChapters = 1857, canRollback = true),
                            onCancel = {}, onRetry = { retried.set(true) }, onPlan = {}, onRollback = {},
                            onSwitchSource = { switched.set(true) }
                        )
                    }
                }
            }
            clickShelfButton("切换来源")
            assertTrue(switched.get())
            clickShelfButton("重新检查")
            assertTrue(retried.get())
            val labels = shelfNodes().mapNotNull { it.text?.toString() }.toList()
            assertTrue("当前书源暂不可用" in labels)
            for (label in listOf("1857", "第1303章", "上次成功检查", "回滚目录")) {
                assertTrue(label, labels.none { label in it })
            }
        }
    }

    @Test fun legacyAssociationRiskConfirmationAndRollbackExposeExplicitActions() {
        val linked = AtomicBoolean(false)
        val rolledBack = AtomicBoolean(false)
        val applied = AtomicBoolean(false)
        val postponed = AtomicBoolean(false)
        val plan = OnlineUpdatePlan(7, "old", "new", "catalog-new", false,
            listOf("续章"), listOf("开篇修订"), listOf("旧番外"), true, 4096, Long.MAX_VALUE)
        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                host.setContent {
                    MaterialTheme {
                        var showPlan by remember { mutableStateOf(false) }
                        Column {
                            LegacyOnlineAction(false) { linked.set(true) }
                            OnlineShelfStatus(
                                OnlineSyncStatus("needs_confirmation", plan = plan, canRollback = true),
                                onCancel = {}, onRetry = {}, onPlan = { showPlan = true },
                                onRollback = { rolledBack.set(true) }
                            )
                        }
                        if (showPlan) OnlinePlanDialog(plan, onConfirm = {
                            applied.set(true); showPlan = false
                        }, onLater = {
                            postponed.set(true); showPlan = false
                        }, onDismiss = { showPlan = false })
                    }
                }
            }
            clickShelfButton("关联在线书籍")
            assertTrue(linked.get())
            clickShelfButton("查看更新计划")
            assertNotNull(findShelfLabel("开篇修订"))
            clickShelfButton("稍后")
            assertTrue(postponed.get())
            assertTrue(!applied.get())
            clickShelfButton("查看更新计划")
            clickShelfButton("确认更新")
            assertTrue(applied.get())
            clickShelfButton("回滚目录")
            assertTrue(rolledBack.get())
        }
    }

}

private fun shelfNodes(): Sequence<AccessibilityNodeInfo> = sequence {
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.let(queue::add)
    while (queue.isNotEmpty()) {
        val node = queue.removeFirst()
        yield(node)
        repeat(node.childCount) { node.getChild(it)?.let(queue::add) }
    }
}

internal fun findShelfLabel(label: String): AccessibilityNodeInfo? {
    val deadline = SystemClock.uptimeMillis() + 6000
    do {
        shelfNodes().firstOrNull { it.text?.toString() == label }?.let { return it }
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    return null
}

internal fun clickShelfButton(label: String) {
    val deadline = SystemClock.uptimeMillis() + 6000
    do {
        var node = shelfNodes().firstOrNull { it.text?.toString() == label }
        while (node != null) {
            if (node.isEnabled && node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                return
            }
            node = node.parent
        }
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    throw AssertionError("无法点击：$label")
}
