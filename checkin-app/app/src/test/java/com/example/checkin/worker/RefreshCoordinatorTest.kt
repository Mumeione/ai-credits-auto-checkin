package com.example.checkin.worker

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshCoordinatorTest {

    @Test
    fun concurrentRefreshWithSameTriggerRt_onlyHitsNetworkOnce() = runBlocking {
        val lock = kotlinx.coroutines.sync.Mutex()
        var storedRt = "RT0"
        val networkCalls = AtomicInteger(0)
        val enteredFirst = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val first = async {
            coordinatedRenew(
                lock = lock,
                triggerRt = "RT0",
                currentRt = { storedRt },
            ) { rt ->
                networkCalls.incrementAndGet()
                assertEquals("RT0", rt)
                enteredFirst.complete(Unit)
                releaseFirst.await()
                storedRt = "RT1" // 模拟写回新 RT
                "AT1"
            }
        }

        enteredFirst.await()
        // 第二个协程拿着旧 RT0 入参来刷新，会卡在锁上
        val second = async {
            coordinatedRenew(
                lock = lock,
                triggerRt = "RT0",
                currentRt = { storedRt },
            ) { rt ->
                networkCalls.incrementAndGet()
                "should-not-happen"
            }
        }

        // 放开第一个，等它完成并写回 RT1
        releaseFirst.complete(Unit)
        val r1 = first.await()
        val r2 = second.await()

        assertTrue(r1.executedNetwork)
        assertEquals("AT1", r1.result)
        assertFalse("第二个排队者发现 RT 已被别人换掉后必须跳过网络请求", r2.executedNetwork)
        assertEquals("同一枚旧 RT0 全网只能被提交一次", 1, networkCalls.get())
        assertEquals("RT1", storedRt)
    }
}
