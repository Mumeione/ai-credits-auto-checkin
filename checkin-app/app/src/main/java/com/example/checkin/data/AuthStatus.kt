package com.example.checkin.data

/** 账号授权状态（与 TokenStore 一起持久化）。 */
object AuthStatus {
    const val ACTIVE = "active"

    /** 已确认 12153 / session revoked：整条 RT 链已被服务端吊销或过期，自动签到直接跳过。 */
    const val REVOKED = "revoked"
    const val EXPIRED = "expired"

    /** 续期被拒但未确认为 12153（如无 RT、缺设备密钥、边缘 401）：UI 提示重授，但不永久屏蔽自动签到。 */
    const val NEEDS_REAUTH = "needs_reauth"

    /** 自动签到是否应当直接跳过（只对确认死链隔离，避免误伤边缘 401 或瞬时拒绝的健康号）。 */
    fun isAutoSkipped(state: String): Boolean = state == REVOKED || state == EXPIRED

    /** UI 是否需要显示「重新授权」徽标与提醒。 */
    fun needsAttention(state: String): Boolean = state != ACTIVE
}
