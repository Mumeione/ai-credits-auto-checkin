package com.example.checkin.data

import org.json.JSONArray
import org.json.JSONObject

data class TraeImportItem(
    val access: String,
    val refresh: String,
    val device: String,
    val nickname: String,
    val phoneHint: String,
    val userId: String,
    val machineId: String,
    val devicePub: String,
    val devicePriv: String,
    val platformCode: String,
    val clientId: String,
    val appVersion: String,
    val authSource: String,
)

data class WbImportItem(
    val token: String,
    val domain: String,
    val refresh: String,
    val nickname: String,
    val phoneTail: String,
    val uid: String,
    val enterpriseId: String,
    val deviceToken: String,
    val deviceTokenAt: Long,
    val authSource: String,
)

data class AuthImportParseResult(
    val trae: List<TraeImportItem>,
    val wb: List<WbImportItem>,
    val errors: List<String>,
) {
    val isEmpty: Boolean get() = trae.isEmpty() && wb.isEmpty()
}

/**
 * 凭据 JSON 导入解析（纯 Kotlin，方便单测）。
 * 同时兼容三种格式：
 * 1. 旧版单账号扁平对象 `{ "trae_access": ... }` / `{ "wb_token": ... }`；
 * 2. 新版批量导出 `{ "accounts": [ {...}, {...} ] }`；
 * 3. 顶层直接是数组 `[ {...}, {...} ]`。
 * 单个元素可同时含 Trae 和 WorkBuddy 字段（两个平台都会导入）。
 */
object AuthImportParser {

    fun parse(text: String): AuthImportParseResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return AuthImportParseResult(emptyList(), emptyList(), listOf("输入为空"))
        }
        val nodes: List<JSONObject> = try {
            when {
                trimmed.startsWith("[") -> {
                    val arr = JSONArray(trimmed)
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    val batch = obj.optJSONArray("accounts")
                    if (batch != null) {
                        (0 until batch.length()).mapNotNull { batch.optJSONObject(it) }
                    } else {
                        listOf(obj)
                    }
                }
                else -> return AuthImportParseResult(
                    emptyList(), emptyList(), listOf("内容不是 JSON 对象或数组")
                )
            }
        } catch (e: Exception) {
            return AuthImportParseResult(
                emptyList(), emptyList(), listOf("JSON 解析失败：${e.message}")
            )
        }

        if (nodes.isEmpty()) {
            return AuthImportParseResult(emptyList(), emptyList(), listOf("JSON 数组为空或元素格式不正确"))
        }

        val trae = mutableListOf<TraeImportItem>()
        val wb = mutableListOf<WbImportItem>()
        val errors = mutableListOf<String>()

        nodes.forEachIndexed { index, o ->
            val hasTrae = o.has("trae_access")
            val hasWb = o.has("wb_token")
            if (!hasTrae && !hasWb) {
                errors.add("第 ${index + 1} 项缺少 trae_access 或 wb_token 字段")
            }
            if (hasTrae) {
                val access = o.optString("trae_access", "").trim()
                if (AccountIdentity.isLegacyInvalidToken(access)) {
                    errors.add("第 ${index + 1} 项 Trae Token 无效（为空或旧加密格式），请重新授权提取")
                } else {
                    trae.add(
                        TraeImportItem(
                            access = access,
                            refresh = o.optString("trae_refresh", ""),
                            device = o.optString("trae_device", ""),
                            nickname = o.optString("trae_nickname", ""),
                            phoneHint = o.optString("trae_phone_hint", ""),
                            userId = o.optString("trae_user_id", ""),
                            machineId = o.optString("trae_machine_id", ""),
                            devicePub = o.optString("trae_device_pub", ""),
                            devicePriv = o.optString("trae_device_priv", ""),
                            platformCode = o.optString("trae_platform_code", "").ifBlank { "IDE_PC" },
                            clientId = o.optString("trae_client_id", "").ifBlank { "ono9krqynydwx5" },
                            appVersion = o.optString("trae_app_version", ""),
                            authSource = o.optString("trae_auth_source", "").ifBlank { "import_json" },
                        )
                    )
                }
            }
            if (hasWb) {
                val token = o.optString("wb_token", "").trim()
                if (AccountIdentity.isLegacyInvalidToken(token)) {
                    errors.add("第 ${index + 1} 项 WorkBuddy Token 无效（为空或加密信封占位），请重新授权提取")
                } else {
                    wb.add(
                        WbImportItem(
                            token = token,
                            domain = o.optString("wb_domain", ""),
                            refresh = o.optString("wb_refresh", ""),
                            nickname = o.optString("wb_nickname", ""),
                            phoneTail = o.optString("wb_phone_tail", ""),
                            uid = o.optString("wb_uid", ""),
                            enterpriseId = o.optString("wb_enterprise_id", ""),
                            deviceToken = o.optString("wb_device_token", ""),
                            deviceTokenAt = o.optLong("wb_device_token_at", 0L),
                            authSource = o.optString("wb_auth_source", "").ifBlank { "import_json" },
                        )
                    )
                }
            }
        }
        return AuthImportParseResult(trae, wb, errors)
    }
}
