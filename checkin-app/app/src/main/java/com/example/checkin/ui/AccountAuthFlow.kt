package com.example.checkin.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.example.checkin.data.AccountIdentity
import com.example.checkin.data.ImportResult
import com.example.checkin.data.Jwt
import com.example.checkin.data.TokenStore
import com.example.checkin.oauth.TraeWebIdentity
import com.example.checkin.oauth.TraeWebOAuth
import com.example.checkin.oauth.WbAccountFetch
import com.example.checkin.oauth.WbAccountInfo
import com.example.checkin.oauth.WbOAuthClient
import com.example.checkin.oauth.WbPollOutcome
import com.example.checkin.worker.TraeApi
import com.example.checkin.worker.TraeAuthService
import com.example.checkin.worker.TraeExchangeResult
import com.example.checkin.worker.WbAuthService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App 内单账号浏览器授权流程（WB 走系统浏览器 + state 轮询；Trae 走 WebView 授权页截获回调 + 粘贴兜底）。
 *
 * 关键规则：
 * - 新增账号（target=null）与指定卡片重授（target!=null）区分清楚；
 * - 重授结果 uid 与原卡身份键不匹配时，弹窗让用户选「作为新账号添加」或「取消」，绝不悄悄把 A 卡换成 B；
 * - 新账号 / 重授同一账号时，拿到 token 先落盘再轮询账号资料（避免等资料期间杀 App 丢 RT 链）；
 *   重授登录成别的号、或要覆盖已存在账号时仍等用户确认后再写（取消时原卡凭据零影响）；
 * - 轮询协程用 lifecycleScope.launch（生命周期绑 DESTROYED），用户切到浏览器授权时 App 在后台继续轮询。
 */
class AccountAuthFlow(
    private val activity: ComponentActivity,
    private val store: TokenStore,
    /** tone: 0=INFO, 1=OK, 2=ERROR */
    private val onFinished: (message: String, tone: Int) -> Unit,
) {
    companion object {
        const val TONE_INFO = 0
        const val TONE_OK = 1
        const val TONE_ERR = 2
        private const val PLATFORM_TRAE = "trae"
        private const val PLATFORM_WB = "wb"
    }

    data class ReauthTarget(
        val platform: String,
        val accountId: String,
        val label: String,
        val identityKeys: List<String>,
        val traeDevice: String = "",
        val traeMachineId: String = "",
        val traeDevicePub: String = "",
        val traeDevicePriv: String = "",
    )

    private var wbJob: Job? = null
    private var wbCompleting = false
    private var wbProgressDlg: Dialog? = null
    private var wbProgressStatus: TextView? = null
    private var activeTraeHandled = false
    private var traeJob: Job? = null

    // ==================== WorkBuddy ====================

    fun startWb(target: ReauthTarget?) {
        wbJob?.cancel()
        wbCompleting = false
        wbProgressDlg?.dismiss()
        val dlg = buildProgressDialog(
            title = "浏览器授权 WorkBuddy",
            body = "正在向官方服务申请授权链接…",
            buttons = emptyList(),
            onCancel = {
                wbJob?.cancel()
                onFinished("已取消 WorkBuddy 授权，原凭据未改动。", TONE_INFO)
            },
        )
        wbProgressDlg = dlg
        dlg.show()

        wbJob = activity.lifecycleScope.launch {
            val client = WbOAuthClient()
            val session = try {
                withContext(kotlinx.coroutines.Dispatchers.IO) { client.startSession() }
            } catch (e: Exception) {
                wbProgressDlg = null
                dlg.dismiss()
                onFinished("发起 WorkBuddy 授权失败：${e.message}", TONE_ERR)
                return@launch
            }
            if (dlg.isShowing.not()) return@launch

            rebuildWbProgressDialog(
                dlg = dlg,
                session = session,
                target = target,
                onPollNow = { triggerOneShotPoll(client, session, target, dlg) },
            )
            openBrowserSafe(session.authUrl, "已打开浏览器，请完成授权")

            val start = System.currentTimeMillis()
            while (isActive && System.currentTimeMillis() - start < WbOAuthClient.TIMEOUT_MS) {
                if (!dlg.isShowing) return@launch
                val outcome = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try { client.pollOnce(session) } catch (e: Exception) { null }
                }
                if (!dlg.isShowing) return@launch
                when (outcome) {
                    is WbPollOutcome.Ready -> {
                        completeWb(outcome, target, client, dlg)
                        return@launch
                    }
                    is WbPollOutcome.Fatal -> {
                        wbProgressDlg = null
                        dlg.dismiss()
                        onFinished("WorkBuddy 授权未完成（code=${outcome.code}）：${outcome.msg}", TONE_ERR)
                        showMessageDialog("WorkBuddy 授权未完成", "code=${outcome.code}\n${outcome.msg}\n\n原账号凭据未改动，可稍后重试。")
                        return@launch
                    }
                    else -> {
                        val remainSec = ((WbOAuthClient.TIMEOUT_MS - (System.currentTimeMillis() - start)) / 1000L).coerceAtLeast(0L)
                        wbProgressStatus?.text = "等待浏览器登录完成…（剩余 ${remainSec}s）\n如已登录完成但未自动返回，可点下方「立即检查」。"
                        delay(2_000L)
                    }
                }
            }
            wbProgressDlg = null
            dlg.dismiss()
            onFinished("WorkBuddy 授权超时未完成，原凭据未改动。", TONE_ERR)
        }
    }

    private fun rebuildWbProgressDialog(
        dlg: Dialog,
        session: com.example.checkin.oauth.WbAuthSession,
        target: ReauthTarget?,
        onPollNow: () -> Unit,
    ) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(activity, UiKit.PageBg, 22)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        content.addView(TextView(activity).apply {
            text = "浏览器授权 WorkBuddy" + (target?.let { "（重授：${it.label}）" } ?: "")
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        })
        content.addView(TextView(activity).apply {
            text = "已在系统浏览器打开官方登录页，请在网页里完成登录。\n\n· 请确认授权页上登录的是目标账号\n· 你可以切到后台完成操作，App 会在后台继续检测\n· 授权成功后会自动回填到 App，无需手动复制 token"
            textSize = 12.5f
            setTextColor(UiKit.Sub)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })
        val st = TextView(activity).apply {
            text = "正在等待授权…"
            textSize = 12.5f
            setTextColor(UiKit.BlueDeep)
            setPadding(0, dp(10), 0, dp(4))
        }
        wbProgressStatus = st
        content.addView(st)

        content.addView(UiKit.button(activity, "立即检查是否已完成授权", UiKit.Btn.PRIMARY) { onPollNow() }, lpMatch(44, 12))
        content.addView(UiKit.button(activity, "复制授权链接（手动用浏览器打开）", UiKit.Btn.SOFT) {
            copyText(session.authUrl)
            setDialogToastHint(st, "链接已复制到剪贴板")
        }, lpMatch(42, 8))
        content.addView(UiKit.button(activity, "取消授权", UiKit.Btn.OUTLINE) {
            wbJob?.cancel()
            wbProgressDlg = null
            dlg.dismiss()
            onFinished("已取消 WorkBuddy 授权，原凭据未改动。", TONE_INFO)
        }, lpMatch(42, 8))

        dlg.setContentView(content)
        dlg.setCanceledOnTouchOutside(false)
        dlg.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.9f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
            w.setDimAmount(0.4f)
        }
    }

    private fun setDialogToastHint(tv: TextView, hint: String) {
        tv.text = hint
        handlerPostDelayed(2500L) {
            if (tv.text == hint) tv.text = "继续等待授权…"
        }
    }

    private fun triggerOneShotPoll(client: WbOAuthClient, session: com.example.checkin.oauth.WbAuthSession, target: ReauthTarget?, dlg: Dialog) {
        if (wbJob?.isActive != true) return
        activity.lifecycleScope.launch {
            val out = withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { client.pollOnce(session) } catch (e: Exception) { null }
            }
            when (out) {
                is WbPollOutcome.Ready -> {
                    wbJob?.cancel()
                    completeWb(out, target, client, dlg)
                }
                is WbPollOutcome.Fatal -> {
                    wbJob?.cancel()
                    wbProgressDlg = null
                    dlg.dismiss()
                    onFinished("WorkBuddy 授权被拒（code=${out.code}）：${out.msg}", TONE_ERR)
                }
                else -> wbProgressStatus?.text = "官网那边还没完成登录，请先在浏览器里确认登录。"
            }
        }
    }

    private suspend fun completeWb(
        ready: WbPollOutcome.Ready,
        target: ReauthTarget?,
        client: WbOAuthClient,
        dlg: Dialog,
    ) {
        if (wbCompleting) return
        wbCompleting = true
        wbJob?.cancel()
        wbProgressStatus?.text = "已拿到独立 Token，正在读取账号昵称与资料…"
        // 先落盘再拉资料：login/account 轮询最多要等 ~24s，期间杀 App 不能把刚签发的 RT 链丢掉。
        // 只在「新账号」或「重授且 uid 匹配原卡」时提前写；登录成别的号时等用户选择，绝不冲掉原卡。
        val earlyUid = Jwt.wbSub(ready.access).orEmpty()
        val earlyKeys = AccountIdentity.wbKeys(ready.access, earlyUid)
        val earlyProfile = WbOAuthClient.profileFromJwt(ready.access)
        if (target == null || AccountIdentity.matches(target.identityKeys, earlyKeys)) {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val hasExisting = target == null && store.getWbAccounts().any {
                        AccountIdentity.matches(it.identityKeys + AccountIdentity.wbKeys(it.token), earlyKeys)
                    }
                    if (!hasExisting) {
                        store.addWbAccount(
                            token = ready.access,
                            domain = ready.domain,
                            refresh = ready.refresh,
                            nickname = earlyProfile.nickname,
                            phoneTail = earlyProfile.phoneTail,
                            uid = earlyUid,
                            deviceToken = ready.session.deviceToken,
                            deviceTokenAt = ready.session.deviceTokenAt,
                            authSource = "browser_oauth",
                            targetId = target?.accountId,
                        )
                    }
                } catch (_: Exception) {
                    // 提前落盘失败不阻断主流程：用户确认后 action 里还会再写一次
                }
            }
        }
        val info = withContext(kotlinx.coroutines.Dispatchers.IO) {
            var found: WbAccountInfo? = null
            repeat(20) {
                if (found != null) return@withContext found!!
                when (val r = client.fetchAccountOnce(ready.access, ready.session.state)) {
                    is WbAccountFetch.Ok -> { found = r.info }
                    WbAccountFetch.Pending -> delay(1_200L)
                    is WbAccountFetch.Failed -> delay(800L)
                }
            }
            val fb = WbOAuthClient.profileFromJwt(ready.access)
            val okInfo = found
            if (okInfo != null) {
                okInfo.copy(
                    nickname = okInfo.nickname.ifBlank { fb.nickname },
                    phoneTail = okInfo.phoneTail.ifBlank { fb.phoneTail },
                )
            } else {
                fb
            }
        }
        val uid = info.uid.ifBlank { Jwt.wbSub(ready.access).orEmpty() }
        val newKeys = AccountIdentity.wbKeys(ready.access, uid)
        wbProgressDlg = null
        dlg.dismiss()

        val action: suspend (String?, String) -> Unit = { targetId, labelPrefix ->
            val result: Pair<String, Boolean> = withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val imp: ImportResult = store.addWbAccount(
                        token = ready.access,
                        domain = ready.domain,
                        refresh = ready.refresh,
                        nickname = info.nickname,
                        phoneTail = info.phoneTail,
                        uid = uid,
                        enterpriseId = info.enterpriseId,
                        deviceToken = ready.session.deviceToken,
                        deviceTokenAt = ready.session.deviceTokenAt,
                        authSource = "browser_oauth",
                        targetId = targetId,
                    )
                    val saved = store.getWbAccounts().firstOrNull { it.name == imp.name && (targetId == null || it.id == targetId) }
                        ?: store.getWbAccounts().lastOrNull { it.token == ready.access || it.refresh == ready.refresh }
                    val statusLine = if (saved != null) {
                        WbAuthService(store).queryStatusLine(saved)
                    } else ""
                    val doneMsg = "$labelPrefix${imp.label}（独立登录凭据已保存）" + (if (statusLine.isNotBlank()) "\n$statusLine" else "")
                    doneMsg to true
                } catch (e: Exception) {
                    "保存 WorkBuddy 授权结果失败：${e.message}" to false
                }
            }
            onFinished(result.first, if (result.second) TONE_OK else TONE_ERR)
        }

        if (target != null) {
            val sameAccount = AccountIdentity.matches(target.identityKeys, newKeys)
            if (sameAccount) {
                activity.lifecycleScope.launch { action(target.accountId, "已为「${target.label}」重新授权：") }
            } else {
                showChoiceDialog(
                    title = "授权登录的不是当前卡片账号",
                    body = "你在浏览器里完成授权的账号与「${target.label}」不是同一个账号。\n为避免覆盖掉原账号凭据，请选择处理方式：",
                    positiveLabel = "把新授权账号另存为新账号",
                    negativeLabel = "取消（保留原卡不动）",
                    onPositive = { activity.lifecycleScope.launch { action(null, "已添加新的 WorkBuddy 账号：") } },
                    onNegative = { onFinished("已取消重授权：原账号「${target.label}」凭据保持不变。", TONE_INFO) },
                )
            }
            return
        }

        val existing = withContext(kotlinx.coroutines.Dispatchers.IO) {
            store.getWbAccounts().firstOrNull {
                AccountIdentity.matches(it.identityKeys, newKeys) || (ready.access.isNotBlank() && it.token == ready.access)
            }
        }
        if (existing != null) {
            showChoiceDialog(
                title = "该账号已在列表中",
                body = "检测到已存在账号「${existing.display().fullLabel}」。是否用这次独立授权的凭据覆盖更新它（原编号不变）？",
                positiveLabel = "覆盖更新该账号凭据",
                negativeLabel = "取消",
                onPositive = { activity.lifecycleScope.launch { action(existing.id, "已更新 WorkBuddy 账号：") } },
                onNegative = { onFinished("已取消导入，原有账号未改动。", TONE_INFO) },
            )
        } else {
            activity.lifecycleScope.launch { action(null, "已添加 WorkBuddy 账号：") }
        }
    }

    // ==================== Trae ====================

    fun startTrae(target: ReauthTarget?) {
        traeJob?.cancel()
        activeTraeHandled = false

        // 设备身份在生成授权 URL 前确定：AuthCode 会绑定 URL 中的 device_id
        val identity = when {
            target != null && target.traeDevicePriv.isNotBlank() && target.traeDevicePub.isNotBlank() ->
                TraeWebIdentity(target.traeDevice, target.traeMachineId, target.traeDevicePub, target.traeDevicePriv)
            else -> TraeWebOAuth.newIdentity()
        }
        val (verifier, challenge) = TraeWebOAuth.pkcePair()
        val authUrl = TraeWebOAuth.buildAuthorizeUrl(identity, challenge)

        lateinit var webView: WebView
        val dlg = Dialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(activity, UiKit.PageBg, 20)
            setPadding(dp(14), dp(14), dp(14), dp(10))
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(activity).apply {
            text = "Trae 授权登录" + (target?.let { "（重授：${it.label}）" } ?: "")
            textSize = 15.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fun addHeadBtn(label: String, onClick: () -> Unit) {
            header.addView(UiKit.button(activity, label, UiKit.Btn.SOFT, sizeSp = 11f, onClick = onClick).apply {
                setPadding(dp(8), 0, dp(8), 0)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginStart = dp(5) })
        }

        webView = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.builtInZoomControls = false
        }

        val onCallback: (String, Boolean) -> Unit = { text, manual ->
            if (!activeTraeHandled) {
                val parsed = TraeWebOAuth.parseCallback(text)
                if (parsed == null) {
                    if (manual) onFinished("粘贴的链接里没有可识别的授权码或 refreshToken，请确认复制完整地址栏链接。", TONE_ERR)
                } else {
                    activeTraeHandled = true
                    runCatching { webView.stopLoading() }
                    dlg.dismiss()
                    runTraeExchange(parsed, identity, verifier, target)
                }
            }
        }

        addHeadBtn("复制链接") {
            copyText(authUrl)
            onFinished("授权链接已复制到剪贴板，可粘贴到系统浏览器打开；登录后复制地址栏链接回来点「粘贴回调」。", TONE_INFO)
        }
        addHeadBtn("粘贴回调") {
            showPasteCallbackDialog { pasted -> onCallback(pasted, true) }
        }
        addHeadBtn("关闭") { dlg.dismiss() }

        root.addView(header)
        root.addView(TextView(activity).apply {
            text = "已用干净 Cookie 打开（不影响你外部浏览器登录态），可直接登录目标账号；登录后点页面绿色按钮确认即可。"
            textSize = 11f
            setTextColor(UiKit.Sub)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url?.toString() ?: return false
                if (!TraeWebOAuth.isHttpOrHttps(u)) return true // 拦截 trae:// / intent:// 等外部协议，防 WebView 报错白屏
                if (TraeWebOAuth.isLoopbackCallbackUrl(u)) {
                    onCallback(u, false)
                    return true
                }
                return false
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if (!TraeWebOAuth.isHttpOrHttps(url)) return true
                if (TraeWebOAuth.isLoopbackCallbackUrl(url)) {
                    onCallback(url, false)
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (TraeWebOAuth.isLoopbackCallbackUrl(url)) {
                    view.stopLoading()
                    onCallback(url.orEmpty(), false)
                }
                super.onPageStarted(view, url, favicon)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                val u = request.url?.toString().orEmpty()
                if (TraeWebOAuth.isLoopbackCallbackUrl(u)) onCallback(u, false)
                super.onReceivedError(view, request, error)
            }
        }

        dlg.setOnDismissListener {
            runCatching { webView.stopLoading() }
            if (!activeTraeHandled) {
                onFinished("已关闭 Trae 授权页，原凭据未改动。", TONE_INFO)
            }
            handlerPostDelayed(300) {
                runCatching { webView.destroy() }
            }
        }
        dlg.setContentView(root)
        dlg.setCanceledOnTouchOutside(false)
        dlg.show()
        dlg.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            val dm = activity.resources.displayMetrics
            w.setLayout((dm.widthPixels * 0.96f).toInt(), (dm.heightPixels * 0.9f).toInt())
            w.setDimAmount(0.45f)
        }
        // 仅清理 App 沙箱内 WebView 的 Cookie 与存储（不影响用户外部系统浏览器 Cookie）：
        // 避免打开页先显示上次授权账号的「欢迎回来」卡片，让页面直接出干净登录表单。
        runCatching {
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            android.webkit.CookieManager.getInstance().flush()
            android.webkit.WebStorage.getInstance().deleteAllData()
            webView.clearCache(true)
        }
        webView.loadUrl(authUrl)
    }

    private fun runTraeExchange(
        cb: com.example.checkin.oauth.TraeCallbackData,
        identity: TraeWebIdentity,
        verifier: String,
        target: ReauthTarget?,
    ) {
        val progress = buildProgressDialog("正在换取 Trae 凭据", "请稍候，正在用授权结果换取独立 accessToken / refreshToken…", emptyList()) {}
        progress.setCancelable(false)
        progress.show()

        traeJob = activity.lifecycleScope.launch {
            val res = withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (cb.authCode.isNotBlank()) {
                    TraeApi.exchangeAuthCode(
                        authCode = cb.authCode,
                        codeVerifier = verifier,
                        deviceId = identity.deviceId,
                        machineId = identity.machineId,
                        devicePub = identity.devicePub,
                    )
                } else {
                    TraeApi.exchangeTokenDetailed(
                        refreshToken = cb.refreshToken,
                        deviceId = identity.deviceId,
                        machineId = identity.machineId,
                        devicePub = identity.devicePub,
                        devicePriv = identity.devicePriv,
                    )
                }
            }
            progress.dismiss()
            if (res !is TraeExchangeResult.Success) {
                onFinished("Trae 授权兑换失败：${TraeAuthService.renewText(res)}", TONE_ERR)
                showMessageDialog("Trae 授权未完成", TraeAuthService.renewText(res) + "\n\n原账号凭据未改动。")
                return@launch
            }
            val uid = Jwt.traeUserId(res.access).orEmpty().ifBlank { cb.uid }
            if (uid.isBlank()) {
                onFinished("授权成功但未解析到稳定账号 ID，未覆盖任何账号。请重试或改用电脑端脚本提取。", TONE_ERR)
                return@launch
            }
            val nickname = cb.nickname
            val hint = cb.phoneHint.ifBlank { "ID ${uid.takeLast(4)}" }
            val newKeys = AccountIdentity.traeKeys(res.access, res.refresh, uid)

            val action: suspend (String?, String) -> Unit = { targetId, labelPrefix ->
                val pair: Pair<String, Int> = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val imp = store.addTraeAccount(
                            access = res.access,
                            refresh = res.refresh,
                            device = identity.deviceId,
                            nickname = nickname,
                            phoneHint = hint,
                            userId = uid,
                            machineId = identity.machineId,
                            devicePub = identity.devicePub,
                            devicePriv = identity.devicePriv,
                            platformCode = "IDE_PC",
                            clientId = TraeWebOAuth.CLIENT_ID,
                            appVersion = TraeWebOAuth.APP_VERSION,
                            authSource = "browser_oauth",
                            targetId = targetId,
                        )
                        val saved = store.getTraeAccounts().firstOrNull {
                            (targetId != null && it.id == targetId) || it.access == res.access
                        }
                        val statusLine = if (saved != null) TraeAuthService(store).queryStatusLine(saved) else ""
                        ("$labelPrefix${imp.label}\n$statusLine") to TONE_OK
                    } catch (e: Exception) {
                        ("保存 Trae 授权结果失败：${e.message}") to TONE_ERR
                    }
                }
                onFinished(pair.first, pair.second)
            }

            if (target != null) {
                if (AccountIdentity.matches(target.identityKeys, newKeys)) {
                    action(target.accountId, "已为「${target.label}」重新授权：")
                } else {
                    showChoiceDialog(
                        title = "授权登录的不是当前卡片账号",
                        body = "本次登录的是另一个 Trae 账号（ID 尾号 ${uid.takeLast(4)}），与「${target.label}」不同。\n请选择如何处理（不会冲掉原账号）：",
                        positiveLabel = "另存为新账号",
                        negativeLabel = "取消（保留原卡）",
                        onPositive = { activity.lifecycleScope.launch { action(null, "已添加新的 Trae 账号：") } },
                        onNegative = { onFinished("已取消：原账号「${target.label}」凭据保持不变。", TONE_INFO) },
                    )
                }
                return@launch
            }

            val existing = withContext(kotlinx.coroutines.Dispatchers.IO) {
                store.getTraeAccounts().firstOrNull { AccountIdentity.matches(it.identityKeys, newKeys) }
            }
            if (existing != null) {
                showChoiceDialog(
                    title = "该 Trae 账号已在列表中",
                    body = "检测到已存在账号「${existing.display().fullLabel}」。是否用这次独立授权的凭据覆盖更新它？",
                    positiveLabel = "覆盖更新该账号",
                    negativeLabel = "取消",
                    onPositive = { activity.lifecycleScope.launch { action(existing.id, "已更新 Trae 账号：") } },
                    onNegative = { onFinished("已取消导入，原有账号未改动。", TONE_INFO) },
                )
            } else {
                action(null, "已添加 Trae 账号：")
            }
        }
    }

    // ==================== 通用对话框与工具 ====================

    private fun buildProgressDialog(
        title: String,
        body: String,
        buttons: List<Pair<String, () -> Unit>>,
        onCancel: () -> Unit,
    ): Dialog {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(activity, UiKit.PageBg, 22)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        content.addView(TextView(activity).apply {
            text = title
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
        })
        content.addView(TextView(activity).apply {
            text = body
            textSize = 13f
            setTextColor(UiKit.Sub)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(10), 0, dp(10))
        })
        buttons.forEach { (label, cb) -> content.addView(UiKit.button(activity, label, UiKit.Btn.SOFT, onClick = cb), lpMatch(42, 8)) }
        val d = Dialog(activity)
        d.setContentView(content)
        d.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setLayout((activity.resources.displayMetrics.widthPixels * 0.88f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
            w.setDimAmount(0.4f)
        }
        d.setOnCancelListener { onCancel() }
        return d
    }

    private fun showMessageDialog(title: String, body: String) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(activity, UiKit.PageBg, 22)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        content.addView(TextView(activity).apply {
            text = title
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
        })
        val scroll = ScrollView(activity)
        val tv = TextView(activity).apply {
            text = body
            textSize = 13f
            setTextColor(UiKit.Sub)
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
            setPadding(0, dp(10), 0, 0)
        }
        scroll.addView(tv)
        content.addView(scroll)
        val dlg = Dialog(activity)
        content.addView(UiKit.button(activity, "知道了", UiKit.Btn.PRIMARY) { dlg.dismiss() }, lpMatch(44, 12))
        dlg.setContentView(content)
        dlg.show()
        dlg.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setLayout((activity.resources.displayMetrics.widthPixels * 0.88f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
            w.setDimAmount(0.45f)
        }
    }

    private fun showChoiceDialog(
        title: String,
        body: String,
        positiveLabel: String,
        negativeLabel: String,
        onPositive: () -> Unit,
        onNegative: () -> Unit,
    ) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(activity, UiKit.PageBg, 22)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        content.addView(TextView(activity).apply {
            text = title
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
        })
        content.addView(TextView(activity).apply {
            text = body
            textSize = 13f
            setTextColor(UiKit.Sub)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(10), 0, dp(12))
        })
        val d = Dialog(activity)
        content.addView(UiKit.button(activity, positiveLabel, UiKit.Btn.PRIMARY) { d.dismiss(); onPositive() }, lpMatch(44, 6))
        content.addView(UiKit.button(activity, negativeLabel, UiKit.Btn.OUTLINE) { d.dismiss(); onNegative() }, lpMatch(44, 8))
        d.setContentView(content)
        d.setOnCancelListener { onNegative() }
        d.show()
        d.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setLayout((activity.resources.displayMetrics.widthPixels * 0.88f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
            w.setDimAmount(0.45f)
        }
    }

    @Suppress("DEPRECATION")
    private fun showPasteCallbackDialog(onSubmit: (String) -> Unit) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(activity, UiKit.PageBg, 22)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        content.addView(TextView(activity).apply {
            text = "粘贴回调链接"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
        })
        content.addView(TextView(activity).apply {
            text = "在系统浏览器完成登录后，把地址栏里以 http://127.0.0.1 开头的完整 URL 粘贴到这里："
            textSize = 12.5f
            setTextColor(UiKit.Sub)
            setPadding(0, dp(8), 0, dp(10))
        })
        val input = EditText(activity).apply {
            hint = "http://127.0.0.1:17388/authorize?..."
            textSize = 12f
            minLines = 3
            gravity = Gravity.TOP
            background = UiKit.shape(activity, UiKit.FieldBg, 12, 1, UiKit.Line)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        content.addView(input, lpMatch(100, 6))
        val d = Dialog(activity)
        content.addView(UiKit.button(activity, "确认提交", UiKit.Btn.PRIMARY) {
            val txt = input.text.toString()
            d.dismiss()
            onSubmit(txt)
        }, lpMatch(44, 12))
        content.addView(UiKit.button(activity, "取消", UiKit.Btn.OUTLINE) { d.dismiss() }, lpMatch(42, 8))
        d.setContentView(content)
        d.show()
        d.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setLayout((activity.resources.displayMetrics.widthPixels * 0.9f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            w.setDimAmount(0.45f)
        }
    }

    private fun openBrowserSafe(url: String, fallbackHint: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            activity.startActivity(intent)
        } catch (e: Exception) {
            onFinished("未能自动打开浏览器，请点「复制授权链接」手动打开。$fallbackHint", TONE_INFO)
        }
    }

    private fun copyText(text: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("auth", text))
    }

    private fun dp(v: Int): Int = UiKit.dp(activity, v)

    private fun lpMatch(heightDp: Int, topMarginDp: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)).apply {
            topMargin = dp(topMarginDp)
        }

    private fun handlerPostDelayed(ms: Long, block: () -> Unit) {
        activity.window.decorView.postDelayed(block, ms)
    }
}
