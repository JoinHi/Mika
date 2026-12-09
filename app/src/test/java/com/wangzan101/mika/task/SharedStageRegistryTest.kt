package com.wangzan101.mika.task

import com.wangzan101.mika.core.frontdesk.DeskStep
import com.wangzan101.mika.core.frontdesk.DeskTaskPhase
import com.wangzan101.mika.core.frontdesk.DeskTaskView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SharedStageRegistryTest {

    @Test fun claimPreemptsPriorRunAndWaitsForRelease() = runTest {
        val tracker = StageRunTracker(preemptTimeoutMs = 2_000L)
        val cancelled = mutableListOf<String>()

        assertTrue(tracker.claim("run-1", cancelPrior = cancelled::add))
        assertEquals("run-1", tracker.activeRunKey.value)
        assertTrue(cancelled.isEmpty())

        val second = async { tracker.claim("run-2", cancelPrior = cancelled::add) }
        runCurrent()
        assertEquals(listOf("run-1"), cancelled)
        assertFalse("等待旧运行释放前不能抢先接管", second.isCompleted)

        assertTrue(tracker.release("run-1"))
        runCurrent()
        assertTrue(second.await())
        assertEquals("run-2", tracker.activeRunKey.value)
    }

    @Test fun claimWaitsForUserIdleBeforeTakingOver() = runTest {
        val tracker = StageRunTracker()
        val idle = CompletableDeferred<Unit>()
        val claimJob = async {
            tracker.claim("run-1", cancelPrior = {}, awaitUserIdle = { idle.await() })
        }
        runCurrent()
        assertFalse(claimJob.isCompleted)
        assertNull(tracker.activeRunKey.value)

        idle.complete(Unit)
        runCurrent()
        assertTrue(claimJob.await())
        assertEquals("run-1", tracker.activeRunKey.value)
    }

    @Test fun claimStillProceedsAfterPreemptTimeoutIfOldRunStalls() = runTest {
        val tracker = StageRunTracker(preemptTimeoutMs = 500L)
        assertTrue(tracker.claim("run-1", cancelPrior = {}))
        val second = async { tracker.claim("run-2", cancelPrior = {}) }
        runCurrent()
        assertFalse(second.isCompleted)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(second.await())
        assertEquals("run-2", tracker.activeRunKey.value)
    }

    @Test fun closeIsIdempotentAndReportsActiveRunOnce() = runTest {
        val tracker = StageRunTracker()
        assertTrue(tracker.claim("run-1", cancelPrior = {}))

        val first = tracker.close()
        assertEquals(StageRunTracker.CloseOutcome(transitioned = true, activeRunKey = "run-1"), first)
        assertTrue(tracker.isClosed())
        assertNull(tracker.activeRunKey.value)

        val second = tracker.close()
        assertEquals(StageRunTracker.CloseOutcome(transitioned = false, activeRunKey = null), second)
        assertFalse("关闭后拒绝新认领", tracker.claim("run-2", cancelPrior = {}))
    }

    @Test fun closeWhileIdleStillTransitionsOnce() {
        val tracker = StageRunTracker()
        assertEquals(StageRunTracker.CloseOutcome(transitioned = true, activeRunKey = null), tracker.close())
        assertEquals(StageRunTracker.CloseOutcome(transitioned = false, activeRunKey = null), tracker.close())
    }

    @Test fun releaseIgnoresStaleRunKey() = runTest {
        val tracker = StageRunTracker()
        assertTrue(tracker.claim("run-2", cancelPrior = {}))
        assertFalse(tracker.release("run-1"))
        assertEquals("run-2", tracker.activeRunKey.value)
        assertTrue(tracker.release("run-2"))
        assertNull(tracker.activeRunKey.value)
    }

    @Test fun summarizeStageTextsDeduplicatesNormalizesAndCapsLength() {
        val texts = listOf("  淘宝  ", "搜索\n商品", "淘宝", "   ", "¥199.00", "加入购物车", "立即购买")
        assertEquals("淘宝 | 搜索 商品 | ¥199.00 | 加入购物车 | 立即购买", summarizeStageTexts(texts, maxChars = 100))

        val capped = summarizeStageTexts(texts, maxChars = 16)
        assertTrue("应严格不超过上限: '$capped' (${capped.length})", capped.length <= 16)
        assertTrue(capped.startsWith("淘宝 | 搜索 商品"))
    }

    @Test fun latestTaskProgressPrefersActiveTaskAndLimitsToTwoSteps() {
        val finished = DeskTaskView(
            taskId = "t1",
            title = "查天气",
            state = DeskTaskPhase.Done,
            line = "明天晴 22 度",
            position = null,
        )
        val running = DeskTaskView(
            taskId = "t2",
            title = "逛淘宝",
            state = DeskTaskPhase.Running,
            line = "正在对比价格",
            position = null,
            steps = listOf(
                DeskStep("打开淘宝", 1L),
                DeskStep("搜索蓝牙耳机", 2L),
                DeskStep("进入商品详情", 3L),
            ),
        )
        assertEquals(
            listOf("逛淘宝 [running]: 进入商品详情", "逛淘宝 [running]: 正在对比价格"),
            latestTaskProgress(listOf(finished, running)),
        )
        assertEquals(
            listOf("查天气 [done]: 明天晴 22 度"),
            latestTaskProgress(listOf(finished)),
        )
        assertTrue(latestTaskProgress(emptyList()).isEmpty())
    }
}
