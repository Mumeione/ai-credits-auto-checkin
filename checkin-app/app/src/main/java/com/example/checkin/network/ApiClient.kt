package com.example.checkin.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** HTTP 响应：保留状态码与关键响应头（小写 key），便于识别限流与 WWW-Authenticate 吊销提示。 */
data class HttpResult(
    val code: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

object ApiClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private fun clientFor(connectTimeoutSec: Long, readTimeoutSec: Long): OkHttpClient =
        if (connectTimeoutSec == 30L && readTimeoutSec == 30L) client
        else client.newBuilder()
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .build()

    /**
     * POST JSON。extraHeaders 用 header()（覆盖同名头，避免大小写变体重复发同一个头触发风控），
     * 且**保留空字符串值**（Trae ExchangeToken 的 `x-cloudide-token: ""` 必须存在且为空串）。
     */
    fun postRaw(
        url: String,
        body: String,
        authHeader: String,
        extraHeaders: Map<String, String> = emptyMap(),
        connectTimeoutSec: Long = 30,
        readTimeoutSec: Long = 30,
    ): HttpResult {
        val builder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON))
            .header("Accept", "application/json")
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        if (authHeader.isNotBlank() && !extraHeaders.keys.any { it.equals("Authorization", ignoreCase = true) }) {
            builder.header("Authorization", authHeader)
        }
        return execute(clientFor(connectTimeoutSec, readTimeoutSec), builder.build())
    }

    /** GET JSON（WorkBuddy OAuth 轮询 auth/token 与 login/account 使用）。 */
    fun getRaw(
        url: String,
        extraHeaders: Map<String, String> = emptyMap(),
        connectTimeoutSec: Long = 15,
        readTimeoutSec: Long = 15,
    ): HttpResult {
        val builder = Request.Builder().url(url).get()
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        return execute(clientFor(connectTimeoutSec, readTimeoutSec), builder.build())
    }

    private fun execute(httpClient: OkHttpClient, request: Request): HttpResult {
        httpClient.newCall(request).execute().use { response ->
            val headers = LinkedHashMap<String, String>()
            for (name in response.headers.names()) {
                val last = response.headers(name)?.lastOrNull() ?: ""
                headers[name.lowercase()] = last
            }
            return HttpResult(response.code, response.body?.string() ?: "", headers)
        }
    }

    /** 只要响应体，忽略状态码（业务成败看 body 里的 code 字段）。 */
    fun post(
        url: String,
        body: String,
        authHeader: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String = postRaw(url, body, authHeader, extraHeaders).body
}
