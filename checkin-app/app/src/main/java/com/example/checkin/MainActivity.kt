package com.example.checkin

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.example.checkin.data.AccountDisplay
import com.example.checkin.data.AccountIdentity
import com.example.checkin.data.AuthImportParser
import com.example.checkin.data.CleanupSummary
import com.example.checkin.data.CreditSummary
import com.example.checkin.data.ImportOutcome
import com.example.checkin.data.RunStateStore
import com.example.checkin.data.TodaySignSummary
import com.example.checkin.data.TokenStore
import com.example.checkin.data.AppUpdate
import com.example.checkin.data.TraeAccount
import com.example.checkin.data.UpdateCheckResult
import com.example.checkin.notify.Notifier
import com.example.checkin.data.UpdateChecker
import com.example.checkin.data.WbAccount
import com.example.checkin.data.hasUsableTrae
import com.example.checkin.data.hasUsableWb
import com.example.checkin.data.summarizeToday
import com.example.checkin.ui.AccountAuthFlow
import com.example.checkin.ui.UiKit
import com.example.checkin.worker.CN_ZONE
import com.example.checkin.worker.CheckinOutcome
import com.example.checkin.worker.DailyPhase
import com.example.checkin.worker.DailySchedule
import com.example.checkin.worker.OpenCatchup
import com.example.checkin.worker.OpenCatchupPolicy
import com.example.checkin.worker.OverviewState
import com.example.checkin.worker.TraeAuthService
import com.example.checkin.worker.TraeWorker
import com.example.checkin.worker.WbAuthService
import com.example.checkin.worker.WbCheckinGate
import com.example.checkin.worker.WorkBuddyWorker
import com.example.checkin.worker.cnToday
import com.example.checkin.worker.withAttempt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime

/**
 * 单页 UI（方案 A「分页钱包」）：
 *
 * - 顶部分段切换 Trae（蓝）/ WorkBuddy（绿），页签带状态圆点与已签比例；
 * - 渐变主卡：WorkBuddy 显示剩余积分合计，Trae 显示已用额度 + 进度条；
 *   「立即签到」「查询积分」收进主卡，积分结果直接写回主卡与账号行（带更新时间）；
 * - 账号卡只展示「该号余额/额度 + 异常状态」：已签只用头像 ✓ 角标，未签挂「未签」，
 *   失效挂「需重授 + 重新授权」，不再重复书写「今日已签到」；
 * - 「＋ 添加」「管理」「设置」都走底部弹层；提示统一为底部 Toast（错误详情仍可弹窗）。
 *
 * 保留全部既有行为：打开 App 不再无条件补签（只有「当日首次打开 + 自动签到最终失败」
 * 才由 [OpenCatchup] 投递一次补签），手动签到与定时链共用锁和失效隔离。
 */
class MainActivity : ComponentActivity() {

    private data class Snapshot(
        val trae: List<TraeAccount>,
        val wb: List<WbAccount>,
        val traePhase: DailyPhase,
        val wbPhase: DailyPhase,
        val traeToday: TodaySignSummary,
        val wbToday: TodaySignSummary,
    )

    private data class TabViews(val container: LinearLayout, val dot: View, val label: TextView)

    private companion object {
        const val TAB_H = 40
        const val HERO_SIGN_H = 45

        const val PREFS_UPDATE = "update_check"
        const val KEY_LAST_CHECK_DATE = "last_check_date"
        const val KEY_AVAILABLE_VERSION = "available_version"
        const val KEY_AVAILABLE_DOWNLOAD_URL = "available_download_url"
        const val KEY_AVAILABLE_RELEASE_URL = "available_release_url"
        const val KEY_DISMISSED_VERSION = "dismissed_version"
    }

    // ---------- 视图 ----------
    private lateinit var heroContainer: LinearLayout
    private lateinit var traeTab: TabViews
    private lateinit var wbTab: TabViews
    private lateinit var listTitle: TextView
    private lateinit var listCount: TextView
    private lateinit var addLink: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var toastView: TextView
    private lateinit var updateBtn: FrameLayout
    private lateinit var updateBtnIcon: ImageView
    private lateinit var updateBtnProgress: ProgressBar
    private lateinit var updateDot: View
    private lateinit var updateSlot: LinearLayout
    private var updateInfo: AppUpdate? = null
    private var updateDismissed = false
    private var updateChecking = false
    private var updateCheckManual = false

    private var showTrae = true
    private var importing = false
    private var querying = false
    private val signing = mutableSetOf<String>()
    private val singleRunning = mutableSetOf<String>()
    private var lastSnapshot: Snapshot? = null

    private var _authFlow: AccountAuthFlow? = null
    private val handler = Handler(Looper.getMainLooper())

    private val hideToastRunnable = Runnable {
        if (::toastView.isInitialized) {
            toastView.animate().cancel()
            toastView.animate().alpha(0f).setDuration(180)
                .withEndAction { toastView.visibility = View.GONE }.start()
        }
    }

    private fun authFlow(): AccountAuthFlow = _authFlow ?: AccountAuthFlow(
        this, TokenStore(applicationContext)
    ) { msg, tone ->
        runOnUiThread {
            refreshAccountLists()
            if (tone == AccountAuthFlow.TONE_ERR && msg.length > 90) {
                showResultDialog("授权提示", listOf(msg))
            } else {
                toast(msg)
            }
        }
    }.also { _authFlow = it }

    private fun dp(v: Int): Int = UiKit.dp(this, v)
    private fun dpf(v: Float): Float = UiKit.dpf(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 13+ 需要运行时申请通知权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1
            )
        }

        loadSavedUpdateState()
        registerDaily()
        setContentView(buildUi())
        updateTabs()
        renderUpdateUi()
        // 首次数据加载与「首次打开补签」判定统一在 onResume 里做（onCreate 后必回调）
    }

    override fun onResume() {
        super.onResume()
        // 每日自动检查一次更新（静默，不自动下载/安装；手动按钮随时可查）
        maybeAutoCheckUpdate()
        // 回到前台：
        // 1) 幂等清理旧版无效凭据 / 合并历史重复（不覆盖有效账号）
        // 2) 仅「当日首次打开 + 自动签到最终失败」时投递一次首次打开补签
        // 3) 重读账号与当日状态刷新界面
        Thread {
            try {
                val store = TokenStore(applicationContext)
                val summary = runBlocking { store.cleanupLegacyAndDuplicates() }
                // 入队成功后才标记「今日已补签」，避免崩溃窗口白白消耗补签名额
                val catchupKinds = runBlocking {
                    OpenCatchup.evaluateAndEnqueue(applicationContext) { kind -> enqueueCatchup(kind) }
                }
                val snapshot = runBlocking { loadSnapshot() }
                runOnUiThread {
                    render(snapshot)
                    // 按唯一任务名观察（不绑死当时请求 id）：Activity 重建 / KEEP 复用已有任务也能在完成后刷新
                    val date = cnToday().toString()
                    observeCatchupWork(
                        DailySchedule.WORK_TRAE, date,
                        triggeredNow = catchupKinds.contains(DailySchedule.WORK_TRAE),
                    )
                    observeCatchupWork(
                        DailySchedule.WORK_WB, date,
                        triggeredNow = catchupKinds.contains(DailySchedule.WORK_WB),
                    )
                    val msgs = mutableListOf<String>()
                    if (summary.changed) msgs.add(cleanupMessage(summary))
                    if (catchupKinds.isNotEmpty()) msgs.add("检测到自动签到失败，已开始首次打开补签…")
                    if (msgs.isNotEmpty()) toast(msgs.joinToString("；"))
                }
            } catch (e: Exception) {
                runOnUiThread { toast("读取账号失败：${e.message}") }
            }
        }.start()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun cleanupMessage(s: CleanupSummary): String {
        val parts = mutableListOf<String>()
        if (s.invalidRemoved > 0) parts.add("已清理 ${s.invalidRemoved} 条旧版无效凭据")
        if (s.duplicatesMerged > 0) parts.add("已合并 ${s.duplicatesMerged} 条重复账号")
        return parts.joinToString("，")
    }

    private fun enqueueCatchup(kind: String) {
        val chainId = cnToday().toString()
        when (kind) {
            DailySchedule.WORK_TRAE -> DailySchedule.enqueueCatchup(
                applicationContext, kind, TraeWorker::class.java, chainId
            )
            DailySchedule.WORK_WB -> DailySchedule.enqueueCatchup(
                applicationContext, kind, WorkBuddyWorker::class.java, chainId
            )
        }
    }

    /**
     * 按补签唯一任务名观察：任务处于活动态后结束（或本次触发的任务已经结束）时刷新界面。
     * 用唯一名而非请求 id，Activity 重建或 KEEP 复用已有任务时也能正确刷新。
     */
    private fun observeCatchupWork(kind: String, date: String, triggeredNow: Boolean) {
        val name = "${kind}_${date}_open_catchup"
        var sawActive = false
        var refreshed = false
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(name).observe(this) { infos ->
            if (refreshed || infos.isNullOrEmpty()) return@observe
            val active = infos.any { !it.state.isFinished }
            if (active) {
                sawActive = true
            } else if (sawActive || triggeredNow) {
                refreshed = true
                refreshAccountLists()
            }
        }
    }

    // ---------- 布局 ----------

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(UiKit.PageBg) }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(28))
        }

        // ===== 顶部标题区 =====
        val topbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "签到助手"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        })
        titleCol.addView(TextView(this).apply {
            text = "Trae · WorkBuddy 每日签到"
            textSize = 12f
            setTextColor(UiKit.Sub)
            includeFontPadding = false
            setPadding(0, dp(5), 0, 0)
        })
        topbar.addView(
            titleCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val today = cnToday()
        val weekdays = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        val topRight = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        // 顶栏：检查更新圆形图标（有新版本时右上角红点；手动检查时转圈）
        updateBtn = FrameLayout(this).apply {
            background = UiKit.ripple(this@MainActivity, Color.WHITE, 99, 1, UiKit.Line, 0x14000000)
            isClickable = true
            contentDescription = "检查更新"
            setOnClickListener { manualCheckUpdate() }
        }
        updateBtnIcon = ImageView(this).apply {
            setImageDrawable(UiKit.icon(this@MainActivity, R.drawable.ic_upd, UiKit.Sub, 18))
            scaleType = ImageView.ScaleType.CENTER
        }
        updateBtnProgress = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            indeterminateTintList = ColorStateList.valueOf(UiKit.Sub)
            visibility = View.GONE
        }
        updateBtn.addView(updateBtnIcon, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        updateBtn.addView(updateBtnProgress, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        updateDot = View(this).apply {
            background = UiKit.shape(this@MainActivity, UiKit.Danger, 99, 1, Color.WHITE)
            visibility = View.GONE
        }
        updateBtn.addView(updateDot, FrameLayout.LayoutParams(dp(8), dp(8), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(3)
            marginEnd = dp(3)
        })
        topRight.addView(updateBtn, LinearLayout.LayoutParams(dp(32), dp(32)))
        topRight.addView(TextView(this).apply {
            text = "${today.monthValue}月${today.dayOfMonth}日 · ${weekdays[today.dayOfWeek.value - 1]}"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.TraeDeep)
            background = UiKit.shape(this@MainActivity, Color.WHITE, 99, 1, UiKit.Line)
            setPadding(dp(11), dp(7), dp(11), dp(7))
            includeFontPadding = false
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        topbar.addView(topRight)
        content.addView(topbar)

        // ===== 平台分段切换 =====
        traeTab = buildTab(isTrae = true)
        wbTab = buildTab(isTrae = false)
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = UiKit.shape(this@MainActivity, UiKit.SegBg, 16)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        tabBar.addView(
            traeTab.container,
            LinearLayout.LayoutParams(0, dp(TAB_H), 1f)
        )
        tabBar.addView(
            wbTab.container,
            LinearLayout.LayoutParams(0, dp(TAB_H), 1f)
        )
        content.addView(tabBar, lpWrap(topMarginDp = 16))

        // ===== 检查更新提示区（手动检查中 / 发现新版本时出现） =====
        updateSlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(updateSlot, lpWrap())

        // ===== 余额/额度主卡（内容每次渲染重建） =====
        heroContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(17), dp(18), dp(17))
        }
        content.addView(heroContainer, lpWrap(topMarginDp = 14))

        // ===== 账号列表标题 =====
        val listHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), 0)
        }
        listTitle = TextView(this).apply {
            text = "Trae 账号"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        }
        listHead.addView(listTitle)
        listCount = TextView(this).apply {
            text = "0"
            textSize = 12f
            setTextColor(UiKit.Faint)
            includeFontPadding = false
        }
        listHead.addView(listCount, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) })
        listHead.addView(
            View(this),
            LinearLayout.LayoutParams(0, 1, 1f)
        )
        addLink = TextView(this).apply {
            text = "添加"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            setPadding(dp(8), dp(6), dp(2), dp(6))
            compoundDrawablePadding = dp(2)
            setOnClickListener { openAddSheet(showTrae) }
        }
        listHead.addView(addLink)
        content.addView(listHead, lpWrap(topMarginDp = 20))

        // ===== 账号列表 =====
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listContainer, lpWrap(topMarginDp = 10))

        // ===== 底部说明 =====
        content.addView(TextView(this).apply {
            text = "每天 08:00–08:50 自动签到\n失败自动重试 3 次，仍失败会发通知提醒"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(UiKit.Faint)
            setLineSpacing(dpf(3f), 1f)
            includeFontPadding = false
        }, lpWrap(topMarginDp = 16))
        content.addView(TextView(this).apply {
            text = "当前版本 v${appVersionName()}"
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(UiKit.Faint)
            includeFontPadding = false
        }, lpWrap(topMarginDp = 7))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        root.addView(
            scroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // 应用内底部 Toast（比系统 Toast 更贴合页面配色）
        toastView = TextView(this).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setLineSpacing(dpf(2f), 1f)
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(330)
            background = UiKit.shape(this@MainActivity, 0xF00F1829.toInt(), 15)
            setPadding(dp(15), dp(10), dp(15), dp(10))
            alpha = 0f
            visibility = View.GONE
        }
        root.addView(
            toastView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                leftMargin = dp(20)
                rightMargin = dp(20)
                bottomMargin = dp(26)
            }
        )

        // targetSdk 35 强制 edge-to-edge，用 systemBars insets 给内容留出状态栏/导航栏空间
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        return root
    }

    private fun buildTab(isTrae: Boolean): TabViews {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                if (showTrae != isTrae) {
                    showTrae = isTrae
                    val snap = lastSnapshot
                    if (snap != null) render(snap) else updateTabs()
                }
            }
        }
        val dot = View(this)
        dot.background = UiKit.shape(this, UiKit.DotIdle, 99)
        container.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)))
        val label = TextView(this).apply {
            text = if (isTrae) "Trae" else "WorkBuddy"
            textSize = 13f
            includeFontPadding = false
            isSingleLine = true
            setPadding(dp(6), 0, 0, 0)
        }
        container.addView(label)
        return TabViews(container, dot, label)
    }

    // ---------- 布局参数 ----------

    private fun lpMatch(
        heightDp: Int,
        topMarginDp: Int = 0,
        bottomMarginDp: Int = 0,
    ) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)).apply {
        topMargin = dp(topMarginDp)
        bottomMargin = dp(bottomMarginDp)
    }

    private fun lpWeighted(
        heightDp: Int,
        weight: Float = 1f,
        startMarginDp: Int = 0,
        endMarginDp: Int = 0,
    ) = LinearLayout.LayoutParams(
        0,
        if (heightDp > 0) dp(heightDp) else ViewGroup.LayoutParams.WRAP_CONTENT,
        weight
    ).apply {
        marginStart = dp(startMarginDp)
        marginEnd = dp(endMarginDp)
    }

    private fun lpWrap(
        topMarginDp: Int = 0,
        bottomMarginDp: Int = 0,
    ) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply {
        topMargin = dp(topMarginDp)
        bottomMargin = dp(bottomMarginDp)
    }

    private fun lpCard() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(9) }

    // ---------- 状态提示（应用内 Toast） ----------

    private fun toast(msg: String) {
        val text = msg.trim()
        if (text.isEmpty() || !::toastView.isInitialized) return
        handler.removeCallbacks(hideToastRunnable)
        toastView.animate().cancel()
        toastView.text = text
        toastView.alpha = 0f
        toastView.visibility = View.VISIBLE
        toastView.animate().alpha(1f).setDuration(150).start()
        val stay = (2200L + text.length * 28L).coerceAtMost(6000L)
        handler.postDelayed(hideToastRunnable, stay)
    }

    // ---------- 账号渲染 ----------

    private suspend fun loadSnapshot(): Snapshot {
        val store = TokenStore(applicationContext)
        val trae = store.getTraeAccounts()
        val wb = store.getWbAccounts()
        val state = RunStateStore(applicationContext)
        val today = cnToday()
        val now = ZonedDateTime.now(CN_ZONE)
        val deadline = DailySchedule.lastExpectedFinish(today)
        val hasTrae = trae.hasUsableTrae()
        val hasWb = wb.hasUsableWb()
        val traePhase = OpenCatchupPolicy.dailyPhase(
            state.status(DailySchedule.WORK_TRAE, today), hasTrae, now, deadline
        )
        val wbPhase = OpenCatchupPolicy.dailyPhase(
            state.status(DailySchedule.WORK_WB, today), hasWb, now, deadline
        )
        val todayStr = today.toString()
        val traeToday = summarizeToday(trae.map { it.checkedInDate to it.checkedIn }, todayStr)
        val wbToday = summarizeToday(wb.map { it.checkedInDate to it.checkedIn }, todayStr)
        return Snapshot(trae, wb, traePhase, wbPhase, traeToday, wbToday)
    }

    private fun refreshAccountLists() {
        Thread {
            try {
                val snapshot = runBlocking { loadSnapshot() }
                runOnUiThread { render(snapshot) }
            } catch (e: Exception) {
                runOnUiThread { toast("读取账号失败：${e.message}") }
            }
        }.start()
    }

    private fun render(snapshot: Snapshot) {
        lastSnapshot = snapshot
        val today = cnToday()
        val todayStr = today.toString()
        val traeSum = CreditSummary.summarizeTrae(snapshot.trae, todayStr)
        val wbSum = CreditSummary.summarizeWb(snapshot.wb, todayStr)

        // 页签：名称 + 已签比例 + 状态圆点
        traeTab.label.text = if (snapshot.trae.isEmpty()) "Trae" else "Trae ${traeSum.signedCount}/${traeSum.totalCount}"
        wbTab.label.text = if (snapshot.wb.isEmpty()) "WorkBuddy" else "WorkBuddy ${wbSum.signedCount}/${wbSum.totalCount}"
        styleTab(traeTab, showTrae)
        styleTab(wbTab, !showTrae)
        traeTab.dot.background = UiKit.shape(this, tabDotColor(traeSum.signedCount, traeSum.totalCount, traeSum.reauthCount), 99)
        wbTab.dot.background = UiKit.shape(this, tabDotColor(wbSum.signedCount, wbSum.totalCount, wbSum.reauthCount), 99)

        renderHero(snapshot, today, traeSum, wbSum)
        renderList(snapshot, todayStr)
    }

    private fun tabDotColor(signed: Int, total: Int, reauth: Int): Int = when {
        reauth > 0 -> UiKit.Danger
        total > 0 && signed == total -> UiKit.Ok
        signed > 0 -> UiKit.DotWarn
        else -> UiKit.DotIdle
    }

    private fun styleTab(tab: TabViews, active: Boolean) {
        if (active) {
            tab.container.background = UiKit.ripple(this, Color.WHITE, 12, rippleColor = 0x14000000)
            tab.label.setTextColor(UiKit.Ink)
            tab.label.setTypeface(null, Typeface.BOLD)
            tab.container.elevation = dpf(1.5f)
        } else {
            tab.container.background = null
            tab.label.setTextColor(UiKit.Sub)
            tab.label.setTypeface(null, Typeface.NORMAL)
            tab.container.elevation = 0f
        }
    }

    private fun updateTabs() {
        styleTab(traeTab, showTrae)
        styleTab(wbTab, !showTrae)
    }

    // ---------- 主卡 ----------

    private fun renderHero(
        snapshot: Snapshot,
        today: java.time.LocalDate,
        traeSum: com.example.checkin.data.TraeCreditSummary,
        wbSum: com.example.checkin.data.WbCreditSummary,
    ) {
        val isTrae = showTrae
        val accent = UiKit.accent(isTrae)
        val container = heroContainer
        container.removeAllViews()
        container.background = UiKit.gradient(this, accent.gradStart, accent.gradEnd, 24)

        val available = if (isTrae) traeSum.availableCount else wbSum.availableCount
        val reauth = if (isTrae) traeSum.reauthCount else wbSum.reauthCount
        val todayCredit = if (isTrae) traeSum.todayCredit else wbSum.todayCredit
        val updatedAt = if (isTrae) traeSum.updatedAt else wbSum.updatedAt
        val phase = if (isTrae) snapshot.traePhase else snapshot.wbPhase
        val todaySummary = if (isTrae) snapshot.traeToday else snapshot.wbToday

        // 顶部：指标名 + 更新时间
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labelText = if (isTrae) "Trae · 额度已用（$available 个账号合计）" else "WorkBuddy · 剩余积分合计"
        topRow.addView(TextView(this).apply {
            text = labelText
            textSize = 12f
            setTextColor(Color.argb(224, 255, 255, 255))
            includeFontPadding = false
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(TextView(this).apply {
            text = CreditSummary.formatUpdated(updatedAt, today)
            textSize = 10.5f
            setTextColor(Color.argb(168, 255, 255, 255))
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        })
        container.addView(topRow)

        // 大数字
        val bigTv = TextView(this).apply {
            textSize = 36f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        if (isTrae) {
            if (traeSum.hasQuota) {
                bigTv.text = heroValue(
                    CreditSummary.formatNumber(traeSum.quotaUsed!!),
                    " / " + CreditSummary.formatNumber(traeSum.quotaTotal!!),
                    0.46f,
                )
            } else {
                bigTv.text = heroValue("—", " 尚未查询", 0.35f)
            }
        } else {
            if (wbSum.balanceTotal != null) {
                bigTv.text = heroValue(CreditSummary.formatNumber(wbSum.balanceTotal), " 积分", 0.35f)
            } else {
                bigTv.text = heroValue("—", " 积分", 0.35f)
            }
        }
        container.addView(bigTv, lpWrap(topMarginDp = 9))

        // Trae 额度进度条
        if (isTrae && traeSum.hasQuota) {
            val pct = traeSum.quotaPercent
            val track = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = UiKit.shape(this@MainActivity, Color.argb(56, 255, 255, 255), 99)
            }
            if (pct > 0) {
                track.addView(View(this).apply {
                    background = UiKit.shape(this@MainActivity, Color.WHITE, 99)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, pct.toFloat()))
            }
            if (pct < 100) {
                track.addView(View(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (100 - pct).toFloat()))
            }
            container.addView(track, lpMatch(5, topMarginDp = 11))
        }

        // 信息 chips
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val creditText = if (isTrae) "今日已到账 +$todayCredit 积分" else "今日已到账 +$todayCredit"
        chips.addView(heroChip(creditText, Color.WHITE, accent.deep))
        val availText = "${available} 个可用账号" + if (reauth > 0) " · $reauth 个需重授" else ""
        chips.addView(heroChip(availText, Color.argb(38, 255, 255, 255), Color.argb(232, 255, 255, 255)), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) })
        container.addView(chips, lpWrap(topMarginDp = 11))

        // 当日任务阶段提示（待执行 / 重试中 / 失败 / 待查询等，避免与已签数量重复）
        val state = OpenCatchupPolicy.overviewState(todaySummary, phase)
        val phaseText = when (state) {
            OverviewState.WAITING -> "待执行 08:00–08:50"
            OverviewState.RETRYING -> "自动任务重试中"
            OverviewState.FAILED -> "自动签到失败，请手动签到"
            OverviewState.INCOMPLETE -> "自动任务未完成，可手动签到"
            OverviewState.NEED_QUERY -> "待查询签到状态"
            OverviewState.SUCCESS -> "定时任务已完成"
            OverviewState.UNSIGNED -> "今日未签到，可手动签到"
            else -> null
        }
        if (phaseText != null) {
            val alert = state == OverviewState.FAILED || state == OverviewState.INCOMPLETE ||
                state == OverviewState.UNSIGNED || state == OverviewState.RETRYING
            val chip = if (alert) {
                heroChip(phaseText, UiKit.WarnChipBg, UiKit.WarnChipInk)
            } else {
                heroChip(phaseText, Color.argb(38, 255, 255, 255), Color.argb(222, 255, 255, 255))
            }
            container.addView(chip, lpWrap(topMarginDp = 6))
        }

        // 操作：立即签到 + 查询积分
        val busySign = signing.contains(if (isTrae) "trae" else "wb")
        val signBtn = TextView(this).apply {
            text = if (busySign) "签到中…" else "立即签到"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accent.deep)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            background = UiKit.ripple(this@MainActivity, Color.WHITE, 14, rippleColor = 0x33000000)
            isEnabled = !busySign && !querying
            alpha = if (isEnabled) 1f else 0.78f
            if (!busySign) {
                setCompoundDrawables(UiKit.icon(this@MainActivity, R.drawable.ic_check, accent.deep, 16), null, null, null)
                compoundDrawablePadding = dp(7)
            }
            setOnClickListener { runPlatformSign(isTrae) }
        }
        val queryBtn = TextView(this).apply {
            text = if (querying) "查询中…" else "查询积分"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            background = RippleDrawable(
                ColorStateList.valueOf(0x33FFFFFF),
                UiKit.shape(this@MainActivity, Color.argb(34, 255, 255, 255), 14, 1, Color.argb(87, 255, 255, 255)),
                null,
            )
            setPadding(dp(15), 0, dp(15), 0)
            isEnabled = !querying
            alpha = if (isEnabled) 1f else 0.75f
            setCompoundDrawables(UiKit.icon(this@MainActivity, R.drawable.ic_refresh, Color.WHITE, 14), null, null, null)
            compoundDrawablePadding = dp(6)
            setOnClickListener { queryCredits() }
        }
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(signBtn, lpWeighted(HERO_SIGN_H, 1f, endMarginDp = 9))
        actionRow.addView(queryBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(HERO_SIGN_H)
        ))
        container.addView(actionRow, lpWrap(topMarginDp = 15))
    }

    private fun heroValue(big: String, small: String, smallScale: Float): CharSequence {
        val ssb = SpannableStringBuilder()
        ssb.append(big)
        if (small.isNotEmpty()) {
            val start = ssb.length
            ssb.append(small)
            ssb.setSpan(RelativeSizeSpan(smallScale), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ssb.setSpan(ForegroundColorSpan(Color.argb(190, 255, 255, 255)), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ssb
    }

    private fun heroChip(text: String, bg: Int, fg: Int): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTypeface(null, Typeface.BOLD)
        includeFontPadding = false
        maxLines = 1
        setTextColor(fg)
        background = UiKit.shape(this@MainActivity, bg, 99)
        setPadding(dp(9), dp(4), dp(9), dp(4))
    }

    // ---------- 账号列表 ----------

    private fun renderList(snapshot: Snapshot, todayStr: String) {
        val isTrae = showTrae
        val accent = UiKit.accent(isTrae)
        val accounts = if (isTrae) snapshot.trae else snapshot.wb
        listTitle.text = if (isTrae) "Trae 账号" else "WorkBuddy 账号"
        listCount.text = accounts.size.toString()
        addLink.setTextColor(accent.deep)
        addLink.setCompoundDrawables(UiKit.icon(this, R.drawable.ic_plus, accent.deep, 15), null, null, null)
        addLink.contentDescription = "添加${accent.name}账号"
        listContainer.removeAllViews()
        if (accounts.isEmpty()) {
            listContainer.addView(
                emptyHint(
                    if (isTrae) "还没有 Trae 账号\n点右上「＋ 添加」浏览器授权或粘贴 JSON"
                    else "还没有 WorkBuddy 账号\n点右上「＋ 添加」浏览器授权或粘贴 JSON"
                ),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            return
        }
        if (isTrae) {
            snapshot.trae.forEach { acc -> listContainer.addView(traeAccountCard(acc, todayStr), lpCard()) }
        } else {
            snapshot.wb.forEach { acc -> listContainer.addView(wbAccountCard(acc, todayStr), lpCard()) }
        }
    }

    private fun emptyHint(msg: String): TextView = TextView(this).apply {
        text = msg
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(UiKit.Faint)
        setLineSpacing(dpf(3f), 1f)
        background = UiKit.shape(this@MainActivity, Color.WHITE, 18, 1, UiKit.Line)
        setPadding(dp(16), dp(24), dp(16), dp(24))
    }

    private fun wbAccountCard(acc: WbAccount, todayStr: String): View {
        val reauth = acc.needsReauthAttention()
        val checkedToday = if (acc.checkedInDate == todayStr) acc.checkedIn else null
        // 卡片不再重复「今日已签到/未签到」：已签只看 ✓ 角标，未签由「未签」标签表达
        val sub = when {
            reauth -> acc.authErrorMsg.ifBlank { "登录凭据需重新授权" }
            acc.periodCredits != null -> "本期累计 ${CreditSummary.formatNumber(acc.periodCredits.toDouble())} 积分"
            else -> "尚未查询本期积分"
        }
        return accountCard(
            isTrae = false,
            display = acc.display(),
            signedToday = checkedToday,
            reauth = reauth,
            tagText = if (!reauth && checkedToday == false) "未签" else null,
            sub = sub,
            valueText = acc.balance?.let { CreditSummary.formatNumber(it) } ?: "—",
            valueLabel = "剩余积分",
            onManage = { showWbManageSheet(acc) },
            onReauth = { startReauthWb(acc) },
        )
    }

    private fun traeAccountCard(acc: TraeAccount, todayStr: String): View {
        val reauth = acc.needsReauthAttention()
        val checkedToday = if (acc.checkedInDate == todayStr) acc.checkedIn else null
        val credit = if (acc.creditDate == todayStr) acc.todayCredit else null
        val sub = when {
            reauth -> acc.authErrorMsg.ifBlank { "登录凭据需重新授权" }
            checkedToday == true && credit != null && credit > 0 -> "今日到账 +$credit 积分"
            else -> ""
        }
        val quota = if (acc.quotaUsed != null && acc.quotaTotal != null) {
            "${CreditSummary.formatNumber(acc.quotaUsed)} / ${CreditSummary.formatNumber(acc.quotaTotal)}"
        } else "—"
        return accountCard(
            isTrae = true,
            display = acc.display(),
            signedToday = checkedToday,
            reauth = reauth,
            tagText = if (!reauth && checkedToday == false) "未签" else null,
            sub = sub,
            valueText = quota,
            valueLabel = "已用额度",
            onManage = { showTraeManageSheet(acc) },
            onReauth = { startReauthTrae(acc) },
        )
    }

    private fun accountCard(
        isTrae: Boolean,
        display: AccountDisplay,
        signedToday: Boolean?,
        reauth: Boolean,
        tagText: String?,
        sub: String,
        valueText: String,
        valueLabel: String,
        onManage: () -> Unit,
        onReauth: () -> Unit,
    ): View {
        val accent = UiKit.accent(isTrae)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (reauth) {
                UiKit.ripple(this@MainActivity, UiKit.DangerCard, 18, 1, UiKit.DangerCardLine, 0x14000000)
            } else {
                UiKit.ripple(this@MainActivity, Color.WHITE, 18, 1, UiKit.Line, 0x14000000)
            }
            setPadding(dp(12), dp(11), dp(12), dp(11))
            isClickable = true
            setOnClickListener { onManage() }
        }

        // 头像 + 状态角标：已签 ✓ / 未签琥珀点 / 需重授 ! / 未知灰点
        val avatarWrap = FrameLayout(this).apply { clipChildren = false }
        val letter = TextView(this).apply {
            text = accent.letter
            textSize = 15f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            if (reauth) {
                setTextColor(UiKit.DangerInk)
                background = UiKit.shape(this@MainActivity, UiKit.DangerAvatarBg, 13)
            } else {
                setTextColor(accent.deep)
                background = UiKit.shape(this@MainActivity, accent.soft, 13)
            }
        }
        avatarWrap.addView(letter, FrameLayout.LayoutParams(dp(40), dp(40)))
        val badgeColor = when {
            reauth -> UiKit.Danger
            signedToday == true -> UiKit.Ok
            signedToday == false -> UiKit.DotWarn
            else -> UiKit.BadgeUnknown
        }
        val badge = FrameLayout(this).apply {
            background = UiKit.shape(this@MainActivity, badgeColor, 99, 2, Color.WHITE)
        }
        if (!reauth && signedToday == true) {
            badge.addView(ImageView(this).apply {
                setImageDrawable(UiKit.icon(this@MainActivity, R.drawable.ic_check, Color.WHITE, 9))
                scaleType = ImageView.ScaleType.CENTER
            }, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
        } else if (reauth) {
            badge.addView(TextView(this).apply {
                text = "!"
                textSize = 9f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                includeFontPadding = false
            }, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
        }
        badge.translationX = dpf(3f)
        badge.translationY = dpf(3f)
        avatarWrap.addView(
            badge,
            FrameLayout.LayoutParams(dp(17), dp(17), Gravity.END or Gravity.BOTTOM)
        )
        card.addView(avatarWrap, LinearLayout.LayoutParams(dp(40), dp(40)))

        // 中间：昵称 + 尾号徽标 + 异常标签 / 副说明
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameTv = TextView(this).apply {
            text = display.title
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.Ink)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            maxWidth = dp(84)
        }
        titleRow.addView(nameTv)
        if (display.hint.isNotBlank()) {
            titleRow.addView(TextView(this).apply {
                text = display.hint
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (reauth) UiKit.DangerInk else accent.deep)
                background = UiKit.shape(
                    this@MainActivity,
                    if (reauth) UiKit.DangerHintBg else accent.soft, 99
                )
                setPadding(dp(7), dp(2), dp(7), dp(2))
                includeFontPadding = false
                maxLines = 1
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) })
        }
        val resolvedTag = if (reauth) "需重授" else tagText
        if (!resolvedTag.isNullOrBlank()) {
            titleRow.addView(TextView(this).apply {
                text = resolvedTag
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                includeFontPadding = false
                maxLines = 1
                setTextColor(if (reauth) UiKit.DangerInk else UiKit.WarnInk)
                background = UiKit.shape(
                    this@MainActivity,
                    if (reauth) UiKit.DangerTagBg else UiKit.WarnSoft, 99
                )
                setPadding(dp(7), dp(2), dp(7), dp(2))
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(5) })
        }
        body.addView(titleRow)
        if (sub.isNotBlank()) {
            body.addView(TextView(this).apply {
                text = sub
                textSize = 11.5f
                setTextColor(if (reauth) UiKit.DangerInk else UiKit.Sub)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(3), 0, 0)
            })
        }
        card.addView(body, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(11)
            marginEnd = dp(4)
        })

        // 右侧：该号余额/额度，或失效号直接给「重新授权」
        if (reauth) {
            val btn = TextView(this).apply {
                text = "重新授权"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(UiKit.DangerInk)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                background = UiKit.ripple(this@MainActivity, Color.WHITE, 11, 1, UiKit.DangerBtnLine, 0x1FDC2626)
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { onReauth() }
            }
            card.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        } else {
            val side = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            }
            side.addView(TextView(this).apply {
                text = valueText
                textSize = 15.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(UiKit.Ink)
                includeFontPadding = false
                fontFeatureSettings = "tnum"
                isSingleLine = true
                gravity = Gravity.END
            })
            side.addView(TextView(this).apply {
                text = valueLabel
                textSize = 10.5f
                setTextColor(UiKit.Faint)
                includeFontPadding = false
                gravity = Gravity.END
                setPadding(0, dp(2), 0, 0)
            })
            card.addView(side, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4) })
        }
        return card
    }

    // ---------- 底部弹层 ----------

    private fun sheetShell(build: (LinearLayout) -> Unit): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(28))
        }
        col.addView(View(this).apply {
            background = UiKit.shape(this@MainActivity, UiKit.HandleBg, 99)
        }, LinearLayout.LayoutParams(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(4)
            bottomMargin = dp(16)
        })
        build(col)
        return col
    }

    @Suppress("DEPRECATION")
    private fun showBottomSheetDialog(dlg: Dialog, content: View) {
        val wrap = FrameLayout(this).apply {
            background = UiKit.topRoundedShape(this@MainActivity, Color.WHITE, 26)
        }
        wrap.addView(content)
        dlg.setContentView(wrap)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.45f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        ViewCompat.setOnApplyWindowInsetsListener(wrap) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun sheetTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 17f
        setTypeface(null, Typeface.BOLD)
        setTextColor(UiKit.Ink)
        includeFontPadding = false
    }

    private fun sheetDesc(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(UiKit.Sub)
        setLineSpacing(dpf(3f), 1f)
        setPadding(0, dp(7), 0, dp(14))
    }

    private fun actionRow(
        iconRes: Int,
        title: String,
        subtitle: String,
        iconTint: Int,
        titleColor: Int,
        fill: Int,
        iconBg: Int = Color.WHITE,
        iconStroke: Int = UiKit.Line,
        subtitleColor: Int = UiKit.Sub,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.ripple(this@MainActivity, fill, 15, rippleColor = 0x14000000)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true
            setOnClickListener { onClick() }
        }
        val icBox = FrameLayout(this).apply {
            background = UiKit.shape(this@MainActivity, iconBg, 11, 1, iconStroke)
        }
        icBox.addView(ImageView(this).apply {
            setImageDrawable(UiKit.icon(this@MainActivity, iconRes, iconTint, 17))
            scaleType = ImageView.ScaleType.CENTER
        }, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
        row.addView(icBox, LinearLayout.LayoutParams(dp(34), dp(34)))
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(titleColor)
            includeFontPadding = false
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(subtitleColor)
            includeFontPadding = false
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(12)
        })
        return row
    }

    private fun addActionRow(parent: LinearLayout, row: View, bottomMarginDp: Int = 7) {
        parent.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(bottomMarginDp) })
    }

    // ---------- 添加账号弹层 ----------

    private fun openAddSheet(isTrae: Boolean) {
        val accent = UiKit.accent(isTrae)
        val dlg = Dialog(this)
        val content = sheetShell { col ->
            col.addView(sheetTitle("添加账号"))
            col.addView(sheetDesc("推荐用浏览器独立授权：每个账号一条独立会话，切号不互顶。当前平台：${accent.name}"))

            val authBtn = TextView(this).apply {
                text = "浏览器授权添加 ${accent.name} 新账号"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                background = UiKit.ripple(this@MainActivity, accent.main, 15, rippleColor = 0x33FFFFFF)
                setCompoundDrawables(UiKit.icon(this@MainActivity, R.drawable.ic_external, Color.WHITE, 16), null, null, null)
                compoundDrawablePadding = dp(8)
                setOnClickListener {
                    dlg.dismiss()
                    if (isTrae) authFlow().startTrae(null) else authFlow().startWb(null)
                }
            }
            col.addView(authBtn, lpMatch(48, topMarginDp = 0, bottomMarginDp = 4))

            // 「粘贴 JSON 批量导入」折叠区
            val jsonBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val chevron = ImageView(this).apply {
                setImageDrawable(UiKit.icon(this@MainActivity, R.drawable.ic_chevron_right, UiKit.Faint, 16))
                scaleType = ImageView.ScaleType.CENTER
            }
            val toggleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(13), dp(2), dp(13))
                isClickable = true
                setOnClickListener {
                    val show = jsonBox.visibility == View.GONE
                    jsonBox.visibility = if (show) View.VISIBLE else View.GONE
                    chevron.animate().rotation(if (show) 90f else 0f).setDuration(160).start()
                }
            }
            toggleRow.addView(ImageView(this).apply {
                setImageDrawable(UiKit.icon(this@MainActivity, R.drawable.ic_doc, UiKit.Sub, 18))
                scaleType = ImageView.ScaleType.CENTER
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            val toggleText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            toggleText.addView(TextView(this).apply {
                text = "粘贴 JSON 批量导入"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(UiKit.Ink)
                includeFontPadding = false
            })
            toggleText.addView(TextView(this).apply {
                text = "备份恢复 / 电脑 run.cmd 批量授权结果"
                textSize = 11.5f
                setTextColor(UiKit.Sub)
                includeFontPadding = false
                setPadding(0, dp(2), 0, 0)
            })
            toggleRow.addView(toggleText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(11)
            })
            toggleRow.addView(chevron, LinearLayout.LayoutParams(dp(16), dp(16)))
            col.addView(toggleRow)

            val input = EditText(this).apply {
                hint = "粘贴 checkin_auth.json 全部内容"
                textSize = 12.5f
                gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setTextColor(UiKit.Ink)
                setHintTextColor(UiKit.Faint)
                background = UiKit.shape(this@MainActivity, UiKit.FieldBg, 14, 1, UiKit.Line)
                setPadding(dp(12), dp(11), dp(12), dp(11))
            }
            jsonBox.addView(input, lpMatch(96))
            val importBtn = TextView(this).apply {
                text = "导入凭据"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(accent.deep)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                background = UiKit.ripple(this@MainActivity, accent.soft, 13, rippleColor = 0x14000000)
            }
            importBtn.setOnClickListener { addAccounts(dlg, input, importBtn) }
            jsonBox.addView(importBtn, lpMatch(42, topMarginDp = 8))
            col.addView(jsonBox)

            col.addView(View(this).apply { setBackgroundColor(UiKit.Hair) }, lpMatch(1, topMarginDp = 8, bottomMarginDp = 4))

            // X-Device-Token 留档开关
            val switchRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(10), dp(2), dp(2))
            }
            val switchText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            switchText.addView(TextView(this).apply {
                text = "附带 X-Device-Token 留档"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(UiKit.Ink)
                includeFontPadding = false
            })
            switchText.addView(TextView(this).apply {
                text = "WorkBuddy 高级选项，留档 Token 可能过期，默认关"
                textSize = 11.5f
                setTextColor(UiKit.Sub)
                includeFontPadding = false
                setPadding(0, dp(2), 0, 0)
            })
            switchRow.addView(switchText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val sw = Switch(this).apply {
                isEnabled = false
                text = ""
                showText = false
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                trackTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(UiKit.Wb, UiKit.SwitchTrackOff),
                )
            }
            switchRow.addView(sw, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) })
            col.addView(switchRow)

            // 异步读开关状态，读完后绑监听（避免初始化时误触发写库）
            Thread {
                val on = runBlocking { TokenStore(applicationContext).getWbSendDeviceToken() }
                runOnUiThread {
                    sw.isChecked = on
                    sw.isEnabled = true
                    sw.setOnCheckedChangeListener { _, checked ->
                        Thread {
                            runBlocking { TokenStore(applicationContext).setWbSendDeviceToken(checked) }
                            runOnUiThread {
                                toast(if (checked) "已开启 X-Device-Token 留档" else "已关闭 X-Device-Token 留档")
                            }
                        }.start()
                    }
                }
            }.start()
        }
        showBottomSheetDialog(dlg, content)
    }

    // ---------- 管理弹层 ----------

    private fun showTraeManageSheet(acc: TraeAccount) {
        val accent = UiKit.TraeAccent
        val todayStr = cnToday().toString()
        val reauth = acc.needsReauthAttention()
        val checkedToday = if (acc.checkedInDate == todayStr) acc.checkedIn else null
        val status = when {
            reauth -> "Trae · 登录会话已失效，需重新授权"
            checkedToday == true -> "Trae · 今日已签到" + quotaSuffix(acc)
            checkedToday == false -> "Trae · 今日未签到" + quotaSuffix(acc)
            else -> "Trae · 待刷新签到状态" + quotaSuffix(acc)
        }
        showManageSheet(
            isTrae = true,
            display = acc.display(),
            statusLine = status,
            reauth = reauth,
            accent = accent,
            onSign = { runSingleTrae(acc.id) },
            onReauth = { startReauthTrae(acc) },
            diagBody = buildString {
                append("账号：${acc.display().fullLabel}\n")
                append("凭据来源：${acc.authSource}\n")
                append("授权状态：${acc.authState}（错误码 ${acc.authErrorCode}）\n")
                append("自动签到跳过：${if (acc.isAutoSkipped()) "是（死链隔离）" else "否"}\n")
                append("设备号：${acc.device.ifBlank { "-" }}\n")
                append("设备私钥已保存：${if (acc.devicePriv.isNotBlank()) "是" else "否（旧提取凭据，续期可能需重授补齐）"}\n")
                append("最近结果：${acc.lastResult.ifBlank { "-" }}")
            },
            onDelete = { confirmRemoveTrae(acc) },
        )
    }

    private fun quotaSuffix(acc: TraeAccount): String =
        if (acc.quotaUsed != null && acc.quotaTotal != null) {
            " · 已用额度 ${CreditSummary.formatNumber(acc.quotaUsed)} / ${CreditSummary.formatNumber(acc.quotaTotal)}"
        } else ""

    private fun showWbManageSheet(acc: WbAccount) {
        val accent = UiKit.WbAccent
        val todayStr = cnToday().toString()
        val reauth = acc.needsReauthAttention()
        val checkedToday = if (acc.checkedInDate == todayStr) acc.checkedIn else null
        val balanceSuffix = acc.balance?.let { " · 剩余 ${CreditSummary.formatNumber(it)} 积分" } ?: ""
        val status = when {
            reauth -> "WorkBuddy · 登录会话已失效，需重新授权"
            checkedToday == true -> "WorkBuddy · 今日已签到$balanceSuffix"
            checkedToday == false -> "WorkBuddy · 今日未签到$balanceSuffix"
            else -> "WorkBuddy · 待刷新签到状态$balanceSuffix"
        }
        showManageSheet(
            isTrae = false,
            display = acc.display(),
            statusLine = status,
            reauth = reauth,
            accent = accent,
            onSign = { runSingleWb(acc.id) },
            onReauth = { startReauthWb(acc) },
            diagBody = buildString {
                append("账号：${acc.display().fullLabel}\n")
                append("凭据来源：${acc.authSource}\n")
                append("授权状态：${acc.authState}（错误码 ${acc.authErrorCode}）\n")
                append("自动签到跳过：${if (acc.isAutoSkipped()) "是（死链隔离）" else "否"}\n")
                append("最近结果：${acc.lastResult.ifBlank { "-" }}")
            },
            onDelete = { confirmRemoveWb(acc) },
        )
    }

    private fun showManageSheet(
        isTrae: Boolean,
        display: AccountDisplay,
        statusLine: String,
        reauth: Boolean,
        accent: UiKit.Accent,
        onSign: () -> Unit,
        onReauth: () -> Unit,
        diagBody: String,
        onDelete: () -> Unit,
    ) {
        val dlg = Dialog(this)
        val content = sheetShell { col ->
            // 头部：头像 + 昵称尾号 + 状态说明
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), 0, dp(2), dp(14))
            }
            head.addView(TextView(this).apply {
                text = accent.letter
                textSize = 16f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                includeFontPadding = false
                setTextColor(if (reauth) UiKit.DangerInk else accent.deep)
                background = UiKit.shape(
                    this@MainActivity,
                    if (reauth) UiKit.DangerAvatarBg else accent.soft, 14
                )
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            val headText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val nameRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            nameRow.addView(TextView(this).apply {
                text = display.title
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(UiKit.Ink)
                includeFontPadding = false
                isSingleLine = true
            })
            if (display.hint.isNotBlank()) {
                nameRow.addView(TextView(this).apply {
                    text = display.hint
                    textSize = 10.5f
                    setTypeface(null, Typeface.BOLD)
                    includeFontPadding = false
                    maxLines = 1
                    setTextColor(if (reauth) UiKit.DangerInk else accent.deep)
                    background = UiKit.shape(
                        this@MainActivity,
                        if (reauth) UiKit.DangerHintBg else accent.soft, 99
                    )
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) })
            }
            headText.addView(nameRow)
            headText.addView(TextView(this).apply {
                text = statusLine
                textSize = 11.5f
                setTextColor(UiKit.Sub)
                includeFontPadding = false
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
            head.addView(headText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            })
            col.addView(head)

            val primaryFill = accent.soft
            val primaryStroke = accent.line
            if (reauth) {
                addActionRow(col, actionRow(
                    iconRes = R.drawable.ic_lock,
                    title = "浏览器重新授权",
                    subtitle = "换一条独立登录凭据，不影响其它账号",
                    iconTint = accent.deep, titleColor = accent.deep,
                    fill = primaryFill, iconStroke = primaryStroke,
                    onClick = { dlg.dismiss(); onReauth() },
                ))
            } else {
                addActionRow(col, actionRow(
                    iconRes = R.drawable.ic_check,
                    title = "单账号签到",
                    subtitle = "立即执行并查看结果",
                    iconTint = accent.deep, titleColor = accent.deep,
                    fill = primaryFill, iconStroke = primaryStroke,
                    onClick = { dlg.dismiss(); onSign() },
                ))
                addActionRow(col, actionRow(
                    iconRes = R.drawable.ic_lock,
                    title = "浏览器重新授权",
                    subtitle = "换一条独立登录凭据，不影响其它账号",
                    iconTint = UiKit.Sub, titleColor = UiKit.Ink,
                    fill = UiKit.Panel,
                    onClick = { dlg.dismiss(); onReauth() },
                ))
            }
            addActionRow(col, actionRow(
                iconRes = R.drawable.ic_doc,
                title = "查看诊断摘要",
                subtitle = "排查问题用，不含凭据原文",
                iconTint = UiKit.Sub, titleColor = UiKit.Ink,
                fill = UiKit.Panel,
                onClick = { dlg.dismiss(); showDiagDialog(if (isTrae) "Trae 账号诊断摘要" else "WorkBuddy 账号诊断摘要", diagBody) },
            ))
            addActionRow(col, actionRow(
                iconRes = R.drawable.ic_trash,
                title = "删除账号",
                subtitle = "只删本机凭据，不注销云端会话",
                iconTint = UiKit.Danger, titleColor = UiKit.Danger,
                fill = Color.TRANSPARENT,
                iconBg = UiKit.DangerSoft, iconStroke = UiKit.DangerIconStroke,
                subtitleColor = UiKit.DangerSubInk,
                onClick = { dlg.dismiss(); onDelete() },
            ), bottomMarginDp = 0)
        }
        showBottomSheetDialog(dlg, content)
    }

    // ---------- 重新授权入口 ----------

    private fun startReauthTrae(acc: TraeAccount) {
        val keys = (acc.identityKeys + AccountIdentity.traeKeys(acc.access, acc.refresh)).distinct()
        authFlow().startTrae(
            AccountAuthFlow.ReauthTarget(
                platform = "trae", accountId = acc.id, label = acc.display().fullLabel, identityKeys = keys,
                traeDevice = acc.device, traeMachineId = acc.machineId,
                traeDevicePub = acc.devicePub, traeDevicePriv = acc.devicePriv,
            )
        )
    }

    private fun startReauthWb(acc: WbAccount) {
        val keys = (acc.identityKeys + AccountIdentity.wbKeys(acc.token)).distinct()
        authFlow().startWb(
            AccountAuthFlow.ReauthTarget(
                platform = "wb", accountId = acc.id, label = acc.display().fullLabel, identityKeys = keys,
            )
        )
    }

    // ---------- 删除 ----------

    private fun removeTrae(id: String) {
        Thread {
            runBlocking { TokenStore(applicationContext).removeTraeAccount(id) }
            runOnUiThread { refreshAccountLists() }
        }.start()
    }

    private fun removeWbuddy(id: String) {
        Thread {
            runBlocking { TokenStore(applicationContext).removeWbAccount(id) }
            runOnUiThread { refreshAccountLists() }
        }.start()
    }

    private fun confirmRemoveTrae(acc: TraeAccount) {
        confirmRemoveCommon("Trae·${acc.display().fullLabel}") { removeTrae(acc.id) }
    }

    private fun confirmRemoveWb(acc: WbAccount) {
        confirmRemoveCommon("WorkBuddy·${acc.display().fullLabel}") { removeWbuddy(acc.id) }
    }

    private fun confirmRemoveCommon(label: String, onConfirm: () -> Unit) {
        val dlg = Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(this@MainActivity, Color.WHITE, 22)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        card.addView(TextView(this).apply {
            text = "移除账号"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.Ink)
        })
        card.addView(TextView(this).apply {
            text = "确定从 App 移除「$label」吗？\n\n只删除手机本地保存的凭据，不会注销云端会话，不影响电脑客户端或其它设备。"
            textSize = 13f
            setTextColor(UiKit.Sub)
            setLineSpacing(dpf(3f), 1f)
            setPadding(0, dp(10), 0, dp(6))
        })
        card.addView(UiKit.button(this, "确认移除（仅删本地）", UiKit.Btn.DANGER) {
            dlg.dismiss()
            onConfirm()
        }, lpMatch(44, topMarginDp = 10))
        card.addView(UiKit.button(this, "取消", UiKit.Btn.OUTLINE) { dlg.dismiss() }, lpMatch(42, topMarginDp = 8))
        dlg.setContentView(card)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.45f)
        }
    }

    // ---------- 导入 ----------

    private fun outcomeLabel(outcome: ImportOutcome): String = when (outcome) {
        ImportOutcome.ADDED -> "已添加"
        ImportOutcome.UPDATED -> "已更新"
    }

    private fun addAccounts(dlg: Dialog, input: EditText, importBtn: TextView) {
        if (importing) return
        val text = input.text.toString().trim()
        if (text.isEmpty()) {
            toast("输入为空，请先粘贴 checkin_auth.json 的内容")
            return
        }
        importing = true
        importBtn.isEnabled = false
        importBtn.alpha = 0.6f
        Thread {
            try {
                val parsed = AuthImportParser.parse(text)
                val store = TokenStore(applicationContext)
                val results = mutableListOf<String>()
                val errors = parsed.errors.toMutableList()
                runBlocking {
                    parsed.trae.forEach { t ->
                        try {
                            val r = store.addTraeAccount(
                                access = t.access, refresh = t.refresh, device = t.device,
                                nickname = t.nickname, phoneHint = t.phoneHint, userId = t.userId,
                                machineId = t.machineId, devicePub = t.devicePub, devicePriv = t.devicePriv,
                                platformCode = t.platformCode, clientId = t.clientId, appVersion = t.appVersion,
                                authSource = t.authSource,
                            )
                            results.add("${outcomeLabel(r.outcome)} Trae·${r.label}")
                        } catch (e: Exception) {
                            errors.add("Trae 导入失败：${e.message}")
                        }
                    }
                    parsed.wb.forEach { w ->
                        try {
                            val r = store.addWbAccount(
                                token = w.token, domain = w.domain, refresh = w.refresh,
                                nickname = w.nickname, phoneTail = w.phoneTail, uid = w.uid,
                                enterpriseId = w.enterpriseId, deviceToken = w.deviceToken, deviceTokenAt = w.deviceTokenAt,
                                authSource = w.authSource,
                            )
                            results.add("${outcomeLabel(r.outcome)} WorkBuddy·${r.label}")
                        } catch (e: Exception) {
                            errors.add("WorkBuddy 导入失败：${e.message}")
                        }
                    }
                }
                runOnUiThread {
                    importing = false
                    importBtn.isEnabled = true
                    importBtn.alpha = 1f
                    if (results.isEmpty()) {
                        val msg = errors.joinToString("；").ifBlank { "JSON 中没有可导入的 Trae / WorkBuddy 凭据" }
                        dlg.dismiss()
                        showResultDialog("导入失败", listOf(msg))
                    } else {
                        input.setText("")
                        dlg.dismiss()
                        val errSuffix = if (errors.isNotEmpty()) "；注意：" + errors.joinToString("；") else ""
                        toast(results.joinToString("、") + "（同账号自动覆盖更新）" + errSuffix)
                        refreshAccountLists()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    importing = false
                    importBtn.isEnabled = true
                    importBtn.alpha = 1f
                    dlg.dismiss()
                    showResultDialog("导入失败", listOf("解析失败：${e.message}"))
                }
            }
        }.start()
    }

    // ---------- 手动操作 ----------

    private fun runPlatformSign(isTrae: Boolean) {
        val key = if (isTrae) "trae" else "wb"
        if (key in signing || querying) return
        val accounts = if (isTrae) lastSnapshot?.trae.orEmpty() else lastSnapshot?.wb.orEmpty()
        if (accounts.isEmpty()) {
            toast("还没有 ${if (isTrae) "Trae" else "WorkBuddy"} 账号，先添加一个吧")
            openAddSheet(isTrae)
            return
        }
        signing.add(key)
        lastSnapshot?.let { render(it) }
        val worker: Class<out ListenableWorker> = if (isTrae) TraeWorker::class.java else WorkBuddyWorker::class.java
        val name = if (isTrae) "trae_once" else "wb_once"
        // 手动签到不加网络/电量约束（用户点了就是要现在试），并打上 manual 标记：
        // Worker 会把结果当场通知，不进入 10 分钟重试链。
        val request = OneTimeWorkRequest.Builder(worker)
            .setInputData(
                Data.Builder()
                    .putBoolean(DailySchedule.KEY_MANUAL, true)
                    .putString(DailySchedule.KEY_ORIGIN, DailySchedule.ORIGIN_MANUAL)
                    .build()
            )
            .build()
        WorkManager.getInstance(this).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
        toast("已提交${if (isTrae) " Trae" else " WorkBuddy"} 签到任务，结果稍后通过通知播报")
        WorkManager.getInstance(this).getWorkInfoByIdLiveData(request.id).observe(this) { info ->
            // 只在确认任务结束时恢复按钮：刚入队时 LiveData 可能先发 null，不能据此提前解禁
            if (info != null && info.state.isFinished && signing.remove(key)) {
                lastSnapshot?.let { render(it) }
                refreshAccountLists()
            }
        }
    }

    private fun queryCredits() {
        if (querying) return
        val snap = lastSnapshot
        if (snap != null && snap.trae.isEmpty() && snap.wb.isEmpty()) {
            toast("还没有账号，点「＋ 添加」先导入一个")
            return
        }
        querying = true
        lastSnapshot?.let { render(it) }
        Thread {
            val lines = mutableListOf<String>()
            var fresh: Snapshot? = null
            try {
                runBlocking {
                    val store = TokenStore(applicationContext)
                    val traeService = TraeAuthService(store)
                    val wbService = WbAuthService(store)

                    val traeAccounts = store.getTraeAccounts()
                    traeAccounts.forEach { acc ->
                        if (acc.access.isBlank() || AccountIdentity.isLegacyInvalidToken(acc.access)) return@forEach
                        // 确认死链（12153/过期）不查，卡片已显示「需重授」；NEEDS_REAUTH 仍尝试一次以便恢复
                        if (acc.isAutoSkipped()) return@forEach
                        try {
                            lines.add(traeService.queryStatusLine(acc))
                        } catch (e: Exception) {
                            lines.add("Trae·${acc.display().fullLabel}：查询失败 ${e.message}")
                        }
                    }

                    val wbAccounts = store.getWbAccounts()
                    wbAccounts.forEach { acc ->
                        if (acc.token.isBlank() || acc.domain.isBlank() ||
                            AccountIdentity.isLegacyInvalidToken(acc.token)
                        ) return@forEach
                        if (acc.isAutoSkipped()) return@forEach
                        try {
                            // 查询与手动/定时签到共用同一把全局互斥锁，锁内读取最新凭据
                            val line = WbCheckinGate.mutex.withLock { wbService.queryStatusLine(acc) }
                            if (line.isNotBlank()) lines.add(line)
                        } catch (e: Exception) {
                            lines.add("WorkBuddy·${acc.display().fullLabel}：查询失败 ${e.message}")
                        }
                    }
                    fresh = loadSnapshot()
                }
                runOnUiThread {
                    querying = false
                    val newSnap = fresh
                    if (newSnap != null) {
                        render(newSnap)
                    } else {
                        refreshAccountLists()
                    }
                    val stateSnap = newSnap ?: lastSnapshot
                    val issue = lines.any {
                        it.contains("失败") || it.contains("需重新授权") || it.contains("鉴权失效") ||
                            it.contains("被拒") || it.contains("未完成") || it.contains("已失效")
                    }
                    if (issue) {
                        // 正常全部成功只弹一句 Toast；有异常才弹详情供排查
                        showResultDialog("查询结果（部分账号需处理）", lines)
                    } else if (stateSnap != null) {
                        toast(buildQueryToast(stateSnap))
                    } else {
                        toast("查询完成")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    querying = false
                    lastSnapshot?.let { render(it) }
                    showResultDialog("查询失败", listOf(e.message ?: "未知错误"))
                }
            }
        }.start()
    }

    private fun buildQueryToast(snapshot: Snapshot): String {
        val todayStr = cnToday().toString()
        val wbSum = CreditSummary.summarizeWb(snapshot.wb, todayStr)
        val traeSum = CreditSummary.summarizeTrae(snapshot.trae, todayStr)
        val bits = mutableListOf<String>()
        if (snapshot.wb.isNotEmpty()) {
            bits.add(wbSum.balanceTotal?.let { "WorkBuddy 剩余 ${CreditSummary.formatNumber(it)}" } ?: "WorkBuddy 余额未查到")
        }
        if (snapshot.trae.isNotEmpty()) {
            val used = traeSum.quotaUsed
            val total = traeSum.quotaTotal
            bits.add(
                if (used != null && total != null) {
                    "Trae 已用 ${CreditSummary.formatNumber(used)}/${CreditSummary.formatNumber(total)}"
                } else "Trae 额度未查到"
            )
        }
        return if (bits.isEmpty()) "没有可查询的账号" else "积分已更新 · " + bits.joinToString(" · ")
    }

    private fun runSingleTrae(id: String) {
        if (!singleRunning.add("t$id")) {
            toast("该账号正在签到中，请稍候…")
            return
        }
        lifecycleScope.launch {
            val (ok, text) = withContext(Dispatchers.IO) {
                try {
                    val store = TokenStore(applicationContext)
                    val fresh = store.getTraeAccounts().firstOrNull { it.id == id }
                        ?: return@withContext false to "该账号已被删除"
                    val (latest, res) = TraeAuthService.signInOne(
                        store, TraeAuthService(store), fresh, manual = true, attempt = 1,
                    )
                    store.patchTraeAccount(latest.id) { cur -> cur.withAttempt(res, cnToday().toString()) }
                    Notifier.notify(applicationContext, "${res.title} · ${latest.display().fullLabel}", res.message)
                    val success = res.outcome == CheckinOutcome.OK
                    success to if (success) "${latest.display().fullLabel} 签到完成：${res.message}"
                    else "${latest.display().fullLabel} 签到未完成：${res.message}"
                } catch (e: Exception) {
                    false to "签到异常：${e.message}"
                }
            }
            singleRunning.remove("t$id")
            refreshAccountLists()
            if (ok) toast(text) else showResultDialog("Trae 单账号签到结果", listOf(text))
        }
    }

    private fun runSingleWb(id: String) {
        if (!singleRunning.add("w$id")) {
            toast("该账号正在签到中，请稍候…")
            return
        }
        lifecycleScope.launch {
            val (ok, text) = withContext(Dispatchers.IO) {
                try {
                    val store = TokenStore(applicationContext)
                    WbCheckinGate.mutex.withLock {
                        val fresh = store.getWbAccounts().firstOrNull { it.id == id }
                            ?: return@withLock false to "该账号已被删除"
                        val (latest, res) = WbAuthService.signInOne(store, WbAuthService(store), fresh)
                        store.patchWbAccount(latest.id) { cur -> cur.withAttempt(res, cnToday().toString()) }
                        Notifier.notify(applicationContext, "${res.title} · ${latest.display().fullLabel}", res.message)
                        val success = res.outcome == CheckinOutcome.OK
                        success to if (success) "${latest.display().fullLabel} 签到完成：${res.message}"
                        else "${latest.display().fullLabel} 签到未完成：${res.message}"
                    }
                } catch (e: Exception) {
                    false to "签到异常：${e.message}"
                }
            }
            singleRunning.remove("w$id")
            refreshAccountLists()
            if (ok) toast(text) else showResultDialog("WorkBuddy 单账号签到结果", listOf(text))
        }
    }

    // ---------- 结果 / 诊断弹窗 ----------

    private fun showDiagDialog(title: String, body: String) {
        showResultDialog(title, listOf(body), copyable = true)
    }

    private fun showResultDialog(title: String, lines: List<String>, copyable: Boolean = false) {
        val metrics = resources.displayMetrics
        val cardWidth = (metrics.widthPixels * 0.88f).toInt()
        val cardPaddingH = dp(20)
        val bodyWidth = cardWidth - cardPaddingH * 2

        val dlg = Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(this@MainActivity, Color.WHITE, 22)
            setPadding(cardPaddingH, dp(18), cardPaddingH, dp(16))
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        })

        val body = TextView(this).apply {
            text = lines.joinToString("\n\n").ifBlank { "（无结果）" }
            textSize = 13f
            setTextColor(UiKit.Ink)
            setLineSpacing(dpf(4f), 1f)
            setTextIsSelectable(true)
        }
        body.measure(
            View.MeasureSpec.makeMeasureSpec(bodyWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val maxBodyHeight = (metrics.heightPixels * 0.5f).toInt().coerceAtLeast(dp(120))
        val scroll = ScrollView(this).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                minOf(body.measuredHeight, maxBodyHeight),
            ).apply { topMargin = dp(12) }
        }
        card.addView(scroll)

        val bodyText = lines.joinToString("\n\n").ifBlank { "（无结果）" }
        if (copyable) {
            val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val copyBtn = UiKit.button(this, "复制诊断摘要", UiKit.Btn.SOFT) {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("诊断摘要", bodyText))
                toast("诊断摘要已复制（不含凭据原文）")
            }
            actionRow.addView(copyBtn, lpWeighted(44, 1f, endMarginDp = 8))
            actionRow.addView(UiKit.button(this, "关闭", UiKit.Btn.OUTLINE) { dlg.dismiss() }, lpWeighted(44, 1f))
            card.addView(actionRow, lpWrap(topMarginDp = 16))
        } else {
            val closeBtn = UiKit.button(this, "关闭", UiKit.Btn.SOFT) { dlg.dismiss() }
            card.addView(closeBtn, lpMatch(44, topMarginDp = 16))
        }

        dlg.setContentView(card)
        dlg.setCanceledOnTouchOutside(true)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.45f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }

    // ---------- 检查更新（顶栏图标 + 每日自动检查一次） ----------

    @Suppress("DEPRECATION")
    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName?.takeIf { it.isNotBlank() } ?: "1.0.0"
    } catch (e: Exception) {
        "1.0.0"
    }

    private fun loadSavedUpdateState() {
        val prefs = getSharedPreferences(PREFS_UPDATE, MODE_PRIVATE)
        val storedVersion = prefs.getString(KEY_AVAILABLE_VERSION, null) ?: return
        val current = appVersionName()
        if (UpdateChecker.isNewer(storedVersion, current)) {
            updateInfo = AppUpdate(
                latestVersion = storedVersion,
                currentVersion = UpdateChecker.cleanVersionText(current),
                releaseUrl = prefs.getString(KEY_AVAILABLE_RELEASE_URL, null) ?: UpdateChecker.RELEASES_PAGE,
                downloadUrl = prefs.getString(KEY_AVAILABLE_DOWNLOAD_URL, null) ?: UpdateChecker.RELEASES_PAGE,
            )
            updateDismissed = prefs.getString(KEY_DISMISSED_VERSION, null) == storedVersion
        } else {
            // 已经升级到该版本或更高，清掉旧的「可用更新」记录
            prefs.edit()
                .remove(KEY_AVAILABLE_VERSION)
                .remove(KEY_AVAILABLE_DOWNLOAD_URL)
                .remove(KEY_AVAILABLE_RELEASE_URL)
                .remove(KEY_DISMISSED_VERSION)
                .apply()
        }
    }

    /** 每天首次进入 App 时静默检查一次更新（不自动下载/安装，失败不打扰用户）。 */
    private fun maybeAutoCheckUpdate() {
        if (updateChecking) return
        val prefs = getSharedPreferences(PREFS_UPDATE, MODE_PRIVATE)
        val today = cnToday().toString()
        if (prefs.getString(KEY_LAST_CHECK_DATE, "") == today) return
        startUpdateCheck(manual = false)
    }

    private fun manualCheckUpdate() {
        if (updateChecking) return
        startUpdateCheck(manual = true)
    }

    private fun startUpdateCheck(manual: Boolean) {
        if (updateChecking) return
        updateChecking = true
        updateCheckManual = manual
        renderUpdateUi()
        val current = appVersionName()
        val checkedDate = cnToday().toString()
        Thread {
            val result = UpdateChecker.fetchLatest(current)
            runOnUiThread {
                updateChecking = false
                updateCheckManual = false
                val prefs = getSharedPreferences(PREFS_UPDATE, MODE_PRIVATE)
                var toastMsg: String? = null
                when (result) {
                    is UpdateCheckResult.Available -> {
                        val up = result.update
                        val prevDismissed = prefs.getString(KEY_DISMISSED_VERSION, null)
                        // 手动检查时清掉「以后再说」重新展示；自动检查只在未忽略该版本时展示
                        updateDismissed = if (manual) false else (prevDismissed == up.latestVersion)
                        updateInfo = up
                        val editor = prefs.edit()
                            .putString(KEY_LAST_CHECK_DATE, checkedDate)
                            .putString(KEY_AVAILABLE_VERSION, up.latestVersion)
                            .putString(KEY_AVAILABLE_DOWNLOAD_URL, up.downloadUrl)
                            .putString(KEY_AVAILABLE_RELEASE_URL, up.releaseUrl)
                        if (manual) editor.remove(KEY_DISMISSED_VERSION)
                        editor.apply()
                        if (manual) toastMsg = "发现新版本 v${up.latestVersion}"
                    }
                    is UpdateCheckResult.UpToDate -> {
                        updateInfo = null
                        updateDismissed = false
                        prefs.edit()
                            .putString(KEY_LAST_CHECK_DATE, checkedDate)
                            .remove(KEY_AVAILABLE_VERSION)
                            .remove(KEY_AVAILABLE_DOWNLOAD_URL)
                            .remove(KEY_AVAILABLE_RELEASE_URL)
                            .remove(KEY_DISMISSED_VERSION)
                            .apply()
                        if (manual) toastMsg = "已是最新版本 v${UpdateChecker.cleanVersionText(current)}"
                    }
                    is UpdateCheckResult.Failed -> {
                        // 无论成败都记一次日期：自动检查失败当天不反复重试，手动随时可重试
                        prefs.edit().putString(KEY_LAST_CHECK_DATE, checkedDate).apply()
                        if (manual) toastMsg = "检查更新失败，请稍后重试"
                    }
                }
                renderUpdateUi()
                toastMsg?.let { toast(it) }
            }
        }.start()
    }

    private fun dismissUpdate() {
        val up = updateInfo ?: return
        updateDismissed = true
        getSharedPreferences(PREFS_UPDATE, MODE_PRIVATE).edit()
            .putString(KEY_DISMISSED_VERSION, up.latestVersion)
            .apply()
        renderUpdateUi()
    }

    private fun openUpdateDownload() {
        val up = updateInfo ?: return
        val url = up.downloadUrl.ifBlank { up.releaseUrl }.ifBlank { UpdateChecker.RELEASES_PAGE }
        toast("正在打开浏览器下载…")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("没有可用的浏览器打开下载链接")
        }
    }

    private fun renderUpdateUi() {
        if (!::updateBtn.isInitialized) return
        val spinning = updateChecking && updateCheckManual
        updateBtnIcon.visibility = if (spinning) View.GONE else View.VISIBLE
        updateBtnProgress.visibility = if (spinning) View.VISIBLE else View.GONE
        updateBtn.isEnabled = !updateChecking
        updateBtn.alpha = if (updateChecking && !spinning) 0.82f else 1f
        updateDot.visibility = if (!spinning && updateInfo != null && !updateDismissed) View.VISIBLE else View.GONE

        updateSlot.removeAllViews()
        if (spinning) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = UiKit.shape(this@MainActivity, Color.WHITE, 14, 1, UiKit.Line)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            row.addView(ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
                indeterminateTintList = ColorStateList.valueOf(UiKit.Sub)
            }, LinearLayout.LayoutParams(dp(16), dp(16)))
            row.addView(TextView(this).apply {
                text = "正在检查更新…"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(UiKit.Sub)
                includeFontPadding = false
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(7) })
            updateSlot.addView(row, lpWrap(topMarginDp = 12))
            return
        }
        val up = updateInfo
        if (up == null || updateDismissed) return

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(this@MainActivity, Color.WHITE, 20, 1, UiKit.Line)
            setPadding(dp(13), dp(13), dp(13), dp(12))
            elevation = dpf(2f)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        head.addView(TextView(this).apply {
            text = "NEW"
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            background = UiKit.shape(this@MainActivity, UiKit.Ink, 99)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            letterSpacing = 0.04f
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(TextView(this).apply {
            text = "发现新版本 v${up.latestVersion}"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        })
        textCol.addView(TextView(this).apply {
            text = "当前 v${up.currentVersion} · 来自 GitHub Releases · 仅提示，不自动安装"
            textSize = 11f
            setTextColor(UiKit.Sub)
            includeFontPadding = false
            setLineSpacing(dpf(2f), 1f)
            setPadding(0, dp(3), 0, 0)
        })
        head.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(9)
        })
        val close = TextView(this).apply {
            text = "×"
            textSize = 15f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(UiKit.Sub)
            background = UiKit.ripple(this@MainActivity, UiKit.CloseBg, 99, rippleColor = 0x14000000)
            contentDescription = "以后再说"
            setOnClickListener { dismissUpdate() }
        }
        head.addView(close, LinearLayout.LayoutParams(dp(24), dp(24)))
        card.addView(head)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val download = TextView(this).apply {
            text = "前往浏览器下载"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            background = UiKit.ripple(this@MainActivity, UiKit.Ink, 12, rippleColor = 0x33FFFFFF)
            setCompoundDrawables(UiKit.icon(this@MainActivity, R.drawable.ic_external, Color.WHITE, 15), null, null, null)
            compoundDrawablePadding = dp(6)
            setOnClickListener { openUpdateDownload() }
        }
        actions.addView(download, lpWeighted(40, 1f, endMarginDp = 8))
        val later = TextView(this).apply {
            text = "以后再说"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.Sub)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            background = UiKit.ripple(this@MainActivity, Color.WHITE, 12, 1, UiKit.Line, 0x14000000)
            setPadding(dp(13), 0, dp(13), 0)
            setOnClickListener { dismissUpdate() }
        }
        actions.addView(later, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        card.addView(actions, lpWrap(topMarginDp = 11))
        updateSlot.addView(card, lpWrap(topMarginDp = 12))
    }

    // ---------- 定时任务 ----------

    /**
     * 每日排程：只确保「下一次定时」在队列里，不再在打开 App 时补签。
     * 同时取消 1.2.0 之前的周期任务与 1.4.x 的旧 `_catchup` 遗留任务。
     */
    private fun registerDaily() {
        Thread {
            DailySchedule.cancelLegacyPeriodic(this)
            DailySchedule.cancelLegacyCatchup(this, DailySchedule.WORK_TRAE)
            DailySchedule.cancelLegacyCatchup(this, DailySchedule.WORK_WB)
            DailySchedule.ensureScheduled(this, DailySchedule.WORK_TRAE, TraeWorker::class.java)
            DailySchedule.ensureScheduled(this, DailySchedule.WORK_WB, WorkBuddyWorker::class.java)
        }.start()
    }
}
