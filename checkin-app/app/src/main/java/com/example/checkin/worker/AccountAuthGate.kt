package com.example.checkin.worker

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 按账号维度的互斥锁 + 单飞续期协调器（纯 JVM，方便单测并发行为）。
 *
 * 为什么需要它：refreshToken 一次一换。若两个协程同时拿旧 RT0 去刷新，第二个必然触发
 * 服务端「旧 RT 重放检测」→ 12153 把整条 token family 吊销。这里保证：
 * 1. 同一 accountId 同时只有一个续期进入网络；
 * 2. 排队拿到锁后**重新读取库里的 RT**，若已与入参 `triggerRt` 不同（说明前一个人刚刷好写回），
 *    **直接跳过网络请求**，调用方改用库里的新 token。
 */
object AccountAuthGate {
    private val wbLocks = ConcurrentHashMap<String, Mutex>()
    private val traeLocks = ConcurrentHashMap<String, Mutex>()

    fun wbLock(accountId: String): Mutex = wbLocks.getOrPutAtomic(accountId)
    fun traeLock(accountId: String): Mutex = traeLocks.getOrPutAtomic(accountId)

    private fun ConcurrentHashMap<String, Mutex>.getOrPutAtomic(key: String): Mutex {
        val candidate = Mutex()
        return putIfAbsent(key, candidate) ?: candidate
    }
}

data class CoordinatedRenew<T>(
    /** 本次是否真的发出了网络刷新请求（false = 等锁期间别人已刷新写回，或无需刷新）。 */
    val executedNetwork: Boolean,
    val result: T?,
)

/**
 * 在 [lock] 内执行「二次读库确认 + 网络刷新」。
 * [currentRt] 返回此刻库中最新的 refreshToken；若它非空且不等于 [triggerRt]，跳过本次网络刷新。
 */
suspend fun <T> coordinatedRenew(
    lock: Mutex,
    triggerRt: String,
    currentRt: suspend () -> String?,
    network: suspend (rt: String) -> T,
): CoordinatedRenew<T> = lock.withLock {
    val latestRt = currentRt()
    if (!latestRt.isNullOrBlank() && latestRt != triggerRt) {
        CoordinatedRenew(executedNetwork = false, result = null)
    } else {
        CoordinatedRenew(executedNetwork = true, result = network(latestRt ?: triggerRt))
    }
}
