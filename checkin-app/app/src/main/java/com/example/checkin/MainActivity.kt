package com.example.checkin

import android.Manifest
import android.app.Dialog
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.example.checkin.data.AccountDisplay
import com.example.checkin.data.AccountIdentity
import com.example.checkin.data.CleanupSummary
import com.example.checkin.data.ImportOutcome
import com.example.checkin.data.RunStateStore
import com.example.checkin.data.TodaySignSummary
import com.example.checkin.data.TokenStore
import com.example.checkin.data.TraeAccount
import com.example.checkin.data.WbAccount
import com.example.checkin.data.hasUsableTrae
import com.example.checkin.data.hasUsableWb
import com.example.checkin.data.summarizeToday
import com.example.checkin.network.ApiClient
import com.example.checkin.ui.UiKit
import com.example.checkin.worker.CN_ZONE
import com.example.checkin.worker.DailyPhase
import com.example.checkin.worker.DailySchedule
import com.example.checkin.worker.OpenCatchup
import com.example.checkin.worker.OpenCatchupPolicy
import com.example.checkin.worker.OverviewState
import com.example.checkin.worker.TraeApi
import com.example.checkin.worker.TraeStatus
import com.example.checkin.worker.TraeWorker
import com.example.checkin.worker.WorkBuddyApi
import com.example.checkin.worker.WbCheckinGate
import com.example.checkin.worker.WorkBuddyWorker
import com.example.checkin.worker.cnToday
import com.example.checkin.worker.intOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.ZonedDateTime

/**
 * 单页 UI（1.5.0 视觉重构）：白底 + 低饱和柔和蓝主按钮。
 *
 * - 顶部：标题 / 日期胶囊 / 两个平台概览卡片（账号数 + 当日自动签到状态）
 * - 操作：Trae / WorkBuddy 蓝色签到按钮 + 浅蓝「查询积分」
 * - 列表：平台分段切换；单平台账号列表最多显示 3 张卡片，超出在列表内部滚动
 * - 账号卡片：昵称 + 尾号（取不到昵称回退为「账号N」）+ 最近结果
 * - 打开 App 不再自动补签：只有「当日首次打开 + 自动签到最终失败」才由 [OpenCatchup]
 *   投递一次补签任务（origin=catchup），其余情况只展示状态。
 */
class MainActivity : ComponentActivity() {

    private data class TileViews(val count: TextView, val status: TextView)

    private data class Snapshot(
        val trae: List<TraeAccount>,
        val wb: List<WbAccount>,
        val traePhase: DailyPhase,
        val wbPhase: DailyPhase,
        val traeToday: TodaySignSummary,
        val wbToday: TodaySignSummary,
    )

    private enum class Tone { INFO, OK, ERROR }

    private companion object {
        const val BTN_H = 48
        const val BTN_H_SUB = 44
        const val BTN_H_SOFT = 44
        const val CARD_H = 64
        const val CARD_GAP = 8
        const val MAX_VISIBLE_ACCOUNTS = 3
    }

    // ---------- 视图 ----------
    private lateinit var traePanel: LinearLayout
    private lateinit var wbPanel: LinearLayout
    private lateinit var traeList: LinearLayout
    private lateinit var wbList: LinearLayout
    private lateinit var traeScroll: ScrollView
    private lateinit var wbScroll: ScrollView
    private lateinit var traeListHint: TextView
    private lateinit var wbListHint: TextView
    private lateinit var traeTab: TextView
    private lateinit var wbTab: TextView
    private lateinit var addToggle: TextView
    private lateinit var importBox: LinearLayout
    private lateinit var tokenInput: EditText
    private lateinit var confirmImportBtn: TextView
    private lateinit var statusBanner: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var traeBtn: TextView
    private lateinit var wbBtn: TextView
    private lateinit var queryBtn: TextView
    private lateinit var traeTile: TileViews
    private lateinit var wbTile: TileViews
    private var showTrae = true
    private var importing = false
    private var querying = false

    private val handler = Handler(Looper.getMainLooper())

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

        registerDaily()
        setContentView(buildUi())
        updateTabs()
        // 首次数据加载与「首次打开补签」判定统一在 onResume 里做（onCreate 后必回调）
    }

    override fun onResume() {
        super.onResume()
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
                    if (msgs.isNotEmpty()) setStatus(msgs.joinToString("；"), Tone.INFO, 5000)
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("读取账号失败：${e.message}", Tone.ERROR) }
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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.PageBg)
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(24))
        }

        // ===== 顶部标题区 =====
        val topbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "签到助手"
            textSize = 24f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        })
        titleCol.addView(TextView(this).apply {
            text = "Trae · WorkBuddy 每日自动签到"
            textSize = 12.5f
            setTextColor(UiKit.Sub)
            setPadding(0, dp(4), 0, 0)
        })
        topbar.addView(
            titleCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val today = cnToday()
        val weekdays = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        topbar.addView(TextView(this).apply {
            text = "${today.monthValue}月${today.dayOfMonth}日 · ${weekdays[today.dayOfWeek.value - 1]}"
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.BlueDeep)
            background = UiKit.shape(this@MainActivity, UiKit.BlueSoft, 99)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            includeFontPadding = false
        })
        content.addView(topbar)

        // ===== 状态提示条 =====
        statusBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        statusText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(UiKit.Sub)
            includeFontPadding = false
        }
        statusBanner.addView(
            statusText,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        content.addView(statusBanner, lpWrap(topMarginDp = 12))

        // ===== 平台概览卡片 =====
        val overview = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val (traeTileView, traeTv) = buildTile("T", "Trae")
        val (wbTileView, wbTv) = buildTile("W", "WorkBuddy")
        traeTile = traeTv
        wbTile = wbTv
        overview.addView(traeTileView, lpWeighted(0, 1f, endMarginDp = 5))
        overview.addView(wbTileView, lpWeighted(0, 1f, startMarginDp = 5))
        content.addView(overview, lpWrap(topMarginDp = 16))

        // ===== 快捷操作 =====
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        traeBtn = UiKit.button(this, "Trae 签到", UiKit.Btn.PRIMARY) {
            runOnce(traeBtn, "Trae 签到", "trae_once", TraeWorker::class.java)
        }
        wbBtn = UiKit.button(this, "WorkBuddy 签到", UiKit.Btn.PRIMARY) {
            runOnce(wbBtn, "WorkBuddy 签到", "wb_once", WorkBuddyWorker::class.java)
        }
        actionRow.addView(traeBtn, lpWeighted(BTN_H, 1f, endMarginDp = 5))
        actionRow.addView(wbBtn, lpWeighted(BTN_H, 1f, startMarginDp = 5))
        content.addView(actionRow, lpWrap(topMarginDp = 13))

        queryBtn = UiKit.button(this, "查询积分", UiKit.Btn.SOFT) { queryCredits() }
        content.addView(queryBtn, lpMatch(BTN_H_SOFT, topMarginDp = 8))

        // ===== 平台分段切换 =====
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = UiKit.shape(this@MainActivity, UiKit.SegBg, 14)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        traeTab = buildTab { showTrae = true; updateTabs() }
        wbTab = buildTab { showTrae = false; updateTabs() }
        seg.addView(traeTab, lpWeighted(44, 1f))
        seg.addView(wbTab, lpWeighted(44, 1f))
        content.addView(seg, lpWrap(topMarginDp = 15))

        // ===== 账号列表（单平台最多显示 3 张，超出内部滚动） =====
        traePanel = buildAccountPanel(isTrae = true)
        wbPanel = buildAccountPanel(isTrae = false)
        content.addView(traePanel, lpWrap(topMarginDp = 12))
        content.addView(wbPanel, lpWrap(topMarginDp = 12))

        // ===== 添加账号 =====
        addToggle = TextView(this).apply {
            text = "＋ 添加账号"
            textSize = 13.5f
            gravity = Gravity.CENTER
            isSingleLine = true
            includeFontPadding = false
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.BlueDeep)
            background = UiKit.dashedShape(this@MainActivity, UiKit.PageBg, 15)
            setOnClickListener { toggleImport() }
        }
        content.addView(addToggle, lpMatch(46, topMarginDp = 10))

        importBox = buildImportBox()
        content.addView(importBox, lpWrap(topMarginDp = 10))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // targetSdk 35 强制 edge-to-edge，用 systemBars insets 给内容留出状态栏/导航栏空间
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        return root
    }

    private fun buildTile(letter: String, name: String): Pair<View, TileViews> {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(this@MainActivity, UiKit.Panel, 16, 1, UiKit.BlueLine)
            setPadding(dp(13), dp(11), dp(13), dp(12))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = letter
            textSize = 10f
            gravity = Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.WHITE)
            background = UiKit.shape(this@MainActivity, UiKit.Blue, 6)
            includeFontPadding = false
        }, LinearLayout.LayoutParams(dp(18), dp(18)))
        head.addView(TextView(this).apply {
            text = name
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Sub)
            setPadding(dp(7), 0, 0, 0)
            includeFontPadding = false
        })
        tile.addView(head)

        val countRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(0, dp(7), 0, 0)
        }
        val countTv = TextView(this).apply {
            text = "0"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        }
        countRow.addView(countTv)
        countRow.addView(TextView(this).apply {
            text = "个账号"
            textSize = 11.5f
            setTextColor(UiKit.Sub)
            setPadding(dp(4), 0, 0, dp(2))
            includeFontPadding = false
        })
        tile.addView(countRow)

        val statusTv = TextView(this).apply {
            text = "未导入账号"
            textSize = 11f
            setTextColor(UiKit.Faint)
            setPadding(0, dp(6), 0, 0)
            includeFontPadding = false
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        tile.addView(statusTv)
        return tile to TileViews(countTv, statusTv)
    }

    private fun buildTab(onClick: () -> Unit): TextView = TextView(this).apply {
        textSize = 13f
        gravity = Gravity.CENTER
        isSingleLine = true
        includeFontPadding = false
        setOnClickListener { onClick() }
    }

    private fun buildAccountPanel(isTrae: Boolean): LinearLayout {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            addView(list)
        }
        val hint = TextView(this).apply {
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(UiKit.Faint)
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
            includeFontPadding = false
        }
        if (isTrae) {
            traeList = list
            traeScroll = scroll
            traeListHint = hint
        } else {
            wbList = list
            wbScroll = scroll
            wbListHint = hint
        }
        panel.addView(scroll, lpWrap())
        panel.addView(hint, lpWrap())
        return panel
    }

    private fun buildImportBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        background = UiKit.shape(this@MainActivity, UiKit.PageBg, 16, 1, UiKit.Line)
        setPadding(dp(14), dp(14), dp(14), dp(14))

        addView(TextView(this@MainActivity).apply {
            text = "添加账号"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
            includeFontPadding = false
        })
        addView(TextView(this@MainActivity).apply {
            text = "粘贴电脑端提取的 checkin_auth.json 内容，同一账号会覆盖更新并保留原编号与昵称。"
            textSize = 12f
            setTextColor(UiKit.Sub)
            setLineSpacing(dpf(3f), 1f)
            setPadding(0, dp(5), 0, 0)
        })
        tokenInput = EditText(this@MainActivity).apply {
            hint = "粘贴 checkin_auth.json 全部内容"
            textSize = 12.5f
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(UiKit.Ink)
            setHintTextColor(UiKit.Faint)
            background = UiKit.shape(this@MainActivity, UiKit.FieldBg, 14, 1, UiKit.Line)
            setPadding(dp(12), dp(11), dp(12), dp(11))
        }
        addView(tokenInput, lpMatch(112, topMarginDp = 12))
        confirmImportBtn = UiKit.button(this@MainActivity, "确认导入", UiKit.Btn.PRIMARY) { addAccounts() }
        addView(confirmImportBtn, lpMatch(BTN_H, topMarginDp = 12))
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
    ) = LinearLayout.LayoutParams(0, if (heightDp > 0) dp(heightDp) else ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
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

    // ---------- 状态条 ----------

    private fun setStatus(msg: String, tone: Tone = Tone.INFO, autoHideMs: Long = 0L) {
        handler.removeCallbacksAndMessages(null)
        if (msg.isEmpty()) {
            statusBanner.visibility = View.GONE
            return
        }
        val (bg, fg) = when (tone) {
            Tone.INFO -> UiKit.BlueSoft to UiKit.BlueDeep
            Tone.OK -> UiKit.OkSoft to UiKit.Ok
            Tone.ERROR -> UiKit.DangerSoft to UiKit.Danger
        }
        statusBanner.background = UiKit.shape(this, bg, 12)
        statusText.setTextColor(fg)
        statusText.text = msg
        statusBanner.visibility = View.VISIBLE
        if (autoHideMs > 0) {
            handler.postDelayed({ statusBanner.visibility = View.GONE }, autoHideMs)
        }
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
                runOnUiThread { setStatus("读取账号失败：${e.message}", Tone.ERROR) }
            }
        }.start()
    }

    private fun render(snapshot: Snapshot) {
        // 概览：优先按账号当天已确认的签到结果展示，不再只依赖定时任务状态
        val todayStr = cnToday().toString()
        traeTile.count.text = snapshot.trae.size.toString()
        wbTile.count.text = snapshot.wb.size.toString()
        renderOverview(traeTile.status, snapshot.traeToday, snapshot.traePhase)
        renderOverview(wbTile.status, snapshot.wbToday, snapshot.wbPhase)

        // Trae 列表
        val traeCards = snapshot.trae.map { acc ->
            accountCard(
                platformLetter = "T",
                display = acc.display(),
                result = acc.lastResult,
                checkedToday = if (acc.checkedInDate == todayStr) acc.checkedIn else null,
                onDelete = { removeTrae(acc.id) },
            )
        }
        renderList(traeScroll, traeList, traeCards, "还没有 Trae 账号\n点下方「添加账号」导入凭据", traeListHint)

        // WorkBuddy 列表
        val wbCards = snapshot.wb.map { acc ->
            accountCard(
                platformLetter = "W",
                display = acc.display(),
                result = acc.lastResult,
                checkedToday = if (acc.checkedInDate == todayStr) acc.checkedIn else null,
                onDelete = { removeWbuddy(acc.id) },
            )
        }
        renderList(wbScroll, wbList, wbCards, "还没有 WorkBuddy 账号\n点下方「添加账号」导入凭据", wbListHint)

        traeTab.text = if (snapshot.trae.isEmpty()) "Trae" else "Trae · ${snapshot.trae.size}"
        wbTab.text = if (snapshot.wb.isEmpty()) "WorkBuddy" else "WorkBuddy · ${snapshot.wb.size}"
        updateTabs()
    }

    private fun renderOverview(view: TextView, summary: TodaySignSummary, phase: DailyPhase) {
        val state = OpenCatchupPolicy.overviewState(summary, phase)
        val (label, color) = when (state) {
            OverviewState.NO_ACCOUNTS -> "未导入账号" to UiKit.Faint
            OverviewState.ALL_SIGNED -> "今日已全部签到" to UiKit.Ok
            OverviewState.PARTIAL_SIGNED -> "今日已签到 ${summary.signed}/${summary.total}" to UiKit.BlueDeep
            OverviewState.WAITING -> "待执行 · 08:00-08:50" to UiKit.Sub
            OverviewState.RETRYING -> "重试中" to UiKit.Warn
            OverviewState.FAILED -> "自动签到失败" to UiKit.Danger
            OverviewState.SUCCESS -> "定时签到已完成" to UiKit.Ok
            OverviewState.INCOMPLETE -> "未完成" to UiKit.Warn
            OverviewState.UNSIGNED -> "今日未签到" to UiKit.Warn
            OverviewState.NEED_QUERY -> "待查询签到状态" to UiKit.Sub
        }
        view.text = label
        view.setTextColor(color)
    }

    private fun renderList(
        scroll: ScrollView,
        list: LinearLayout,
        cards: List<View>,
        emptyMessage: String,
        hint: TextView,
    ) {
        list.removeAllViews()
        if (cards.isEmpty()) {
            list.addView(emptyHint(emptyMessage))
        } else {
            cards.forEach { card ->
                card.layoutParams = lpMatch(CARD_H, bottomMarginDp = CARD_GAP)
                list.addView(card)
            }
        }
        val lp = scroll.layoutParams
        if (cards.size > MAX_VISIBLE_ACCOUNTS) {
            lp.height = dp(CARD_H * MAX_VISIBLE_ACCOUNTS + CARD_GAP * (MAX_VISIBLE_ACCOUNTS - 1))
            scroll.layoutParams = lp
            hint.text = "列表最多展示 3 个 · 共 ${cards.size} 个，上下滑动查看更多"
            hint.visibility = View.VISIBLE
        } else {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            scroll.layoutParams = lp
            hint.visibility = View.GONE
        }
    }

    private fun emptyHint(msg: String): TextView = TextView(this).apply {
        text = msg
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(UiKit.Faint)
        setLineSpacing(dpf(3f), 1f)
        setPadding(0, dp(22), 0, dp(22))
    }

    private fun accountCard(
        platformLetter: String,
        display: AccountDisplay,
        result: String,
        checkedToday: Boolean?,
        onDelete: () -> Unit,
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.shape(this@MainActivity, UiKit.PageBg, 15, 1, UiKit.Line)
            setPadding(dp(11), dp(9), dp(10), dp(9))
        }
        val avatar = TextView(this).apply {
            text = platformLetter
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.BlueDeep)
            background = UiKit.shape(this@MainActivity, UiKit.BlueSoft, 11)
            includeFontPadding = false
        }
        card.addView(avatar, LinearLayout.LayoutParams(dp(36), dp(36)))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = display.title
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(UiKit.Ink)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (display.hint.isNotBlank()) {
            titleRow.addView(TextView(this).apply {
                text = display.hint
                textSize = 10f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(UiKit.BlueDeep)
                background = UiKit.shape(this@MainActivity, UiKit.BlueSoft, 99)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                includeFontPadding = false
                maxLines = 1
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) })
        }
        body.addView(titleRow)

        val resultRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        // 有结构化确认状态时用真实状态色；旧记录/未确认时用中性蓝点，无结果灰点
        val dotColor = when (checkedToday) {
            true -> UiKit.Ok
            false -> UiKit.Warn
            null -> if (result.isBlank()) UiKit.Faint else UiKit.Blue
        }
        resultRow.addView(View(this).apply {
            background = UiKit.shape(this@MainActivity, dotColor, 99)
        }, LinearLayout.LayoutParams(dp(6), dp(6)))
        resultRow.addView(TextView(this).apply {
            text = result.ifBlank { "尚未签到" }
            textSize = 11.5f
            setTextColor(if (result.isBlank()) UiKit.Faint else UiKit.Sub)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(dp(5), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(resultRow)
        card.addView(
            body,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            },
        )

        val deleteBtn = TextView(this).apply {
            text = "删除"
            textSize = 11f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTypeface(null, android.graphics.Typeface.BOLD)
            background = UiKit.ripple(this@MainActivity, UiKit.DangerSoft, 9, rippleColor = 0x1FDC2626)
            setTextColor(UiKit.Danger)
            setOnClickListener { onDelete() }
        }
        card.addView(deleteBtn, LinearLayout.LayoutParams(dp(52), dp(44)))
        return card
    }

    private fun updateTabs() {
        styleTab(traeTab, showTrae)
        styleTab(wbTab, !showTrae)
        traePanel.visibility = if (showTrae) View.VISIBLE else View.GONE
        wbPanel.visibility = if (!showTrae) View.VISIBLE else View.GONE
    }

    private fun styleTab(tab: TextView, active: Boolean) {
        if (active) {
            tab.background = UiKit.shape(this, android.graphics.Color.WHITE, 11)
            tab.setTextColor(UiKit.BlueDeep)
            tab.setTypeface(null, android.graphics.Typeface.BOLD)
            tab.elevation = dpf(1f)
        } else {
            tab.background = null
            tab.setTextColor(UiKit.Sub)
            tab.setTypeface(null, android.graphics.Typeface.NORMAL)
            tab.elevation = 0f
        }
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

    // ---------- 导入 ----------

    private fun toggleImport() {
        val show = importBox.visibility == View.GONE
        importBox.visibility = if (show) View.VISIBLE else View.GONE
        addToggle.text = if (show) "－ 收起导入" else "＋ 添加账号"
        if (show) tokenInput.requestFocus()
    }

    private fun outcomeLabel(outcome: ImportOutcome): String = when (outcome) {
        ImportOutcome.ADDED -> "已添加"
        ImportOutcome.UPDATED -> "已更新"
    }

    private fun addAccounts() {
        if (importing) return
        val text = tokenInput.text.toString().trim()
        if (text.isEmpty()) {
            setStatus("输入为空，请先粘贴 checkin_auth.json 的内容", Tone.ERROR)
            return
        }
        importing = true
        confirmImportBtn.isEnabled = false
        confirmImportBtn.alpha = 0.6f
        Thread {
            try {
                val json = JSONObject(text)
                val store = TokenStore(applicationContext)
                val results = mutableListOf<String>()
                val errors = mutableListOf<String>()
                runBlocking {
                    if (json.has("trae_access")) {
                        try {
                            val access = json.optString("trae_access")
                            if (AccountIdentity.isLegacyInvalidToken(access)) {
                                throw IllegalArgumentException("trae_access 无效（旧版加密格式或为空），请重跑 run.cmd 重新提取")
                            }
                            val r = store.addTraeAccount(
                                access = access,
                                refresh = json.optString("trae_refresh"),
                                device = json.optString("trae_device"),
                                nickname = json.optString("trae_nickname"),
                                phoneHint = json.optString("trae_phone_hint"),
                                userId = json.optString("trae_user_id"),
                            )
                            results.add("${outcomeLabel(r.outcome)} Trae·${r.label}")
                        } catch (e: Exception) {
                            errors.add("Trae 导入失败：${e.message}")
                        }
                    }
                    if (json.has("wb_token")) {
                        try {
                            val token = json.optString("wb_token")
                            if (AccountIdentity.isLegacyInvalidToken(token)) {
                                throw IllegalArgumentException("wb_token 无效（旧版加密格式或为空），请重跑 run.cmd 重新提取")
                            }
                            val r = store.addWbAccount(
                                token = token,
                                domain = json.optString("wb_domain"),
                                refresh = json.optString("wb_refresh"),
                                nickname = json.optString("wb_nickname"),
                                phoneTail = json.optString("wb_phone_tail"),
                                uid = json.optString("wb_uid"),
                            )
                            results.add("${outcomeLabel(r.outcome)} WorkBuddy·${r.label}")
                        } catch (e: Exception) {
                            errors.add("WorkBuddy 导入失败：${e.message}")
                        }
                    }
                }
                runOnUiThread {
                    importing = false
                    confirmImportBtn.isEnabled = true
                    confirmImportBtn.alpha = 1f
                    if (results.isEmpty()) {
                        val msg = if (errors.isNotEmpty()) errors.joinToString("；")
                        else "JSON 中没有 trae_access / wb_token 字段"
                        setStatus(msg, Tone.ERROR)
                    } else {
                        tokenInput.setText("")
                        if (importBox.visibility == View.VISIBLE) toggleImport()
                        val summary = results.joinToString("、") +
                            "（同一账号自动覆盖更新，编号不变）"
                        val errSuffix = if (errors.isNotEmpty()) "；${errors.joinToString("；")}" else ""
                        setStatus(summary + errSuffix, if (errors.isEmpty()) Tone.OK else Tone.ERROR,
                            autoHideMs = if (errors.isEmpty()) 5000 else 0)
                        refreshAccountLists()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    importing = false
                    confirmImportBtn.isEnabled = true
                    confirmImportBtn.alpha = 1f
                    setStatus("解析失败：${e.message}", Tone.ERROR)
                }
            }
        }.start()
    }

    // ---------- 手动操作 ----------

    private fun runOnce(
        button: TextView,
        label: String,
        name: String,
        worker: Class<out ListenableWorker>,
    ) {
        if (!button.isEnabled) return
        button.isEnabled = false
        button.alpha = 0.65f
        button.text = "已提交…"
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
        setStatus("已提交签到任务，结果稍后通过通知播报", Tone.INFO, 4000)
        var restored = false
        WorkManager.getInstance(this).getWorkInfoByIdLiveData(request.id).observe(this) { info ->
            // 只在确认任务结束时恢复按钮：刚入队时 LiveData 可能先发 null，不能据此提前解禁
            if (!restored && info != null && info.state.isFinished) {
                restored = true
                button.isEnabled = true
                button.alpha = 1f
                button.text = label
                refreshAccountLists()
            }
        }
    }

    private fun queryCredits() {
        if (querying) return
        querying = true
        queryBtn.isEnabled = false
        queryBtn.alpha = 0.65f
        queryBtn.text = "查询中…"
        setStatus("正在查询全部账号，请稍候…", Tone.INFO)
        Thread {
            val lines = mutableListOf<String>()
            val todayStr = cnToday().toString()
            try {
                val store = TokenStore(applicationContext)
                runBlocking {
                    // Trae：遍历全部账号
                    val traeAccounts = store.getTraeAccounts()
                    if (traeAccounts.isEmpty()) lines.add("Trae：未导入 Token")
                    traeAccounts.forEach { acc ->
                        if (acc.access.isBlank() || AccountIdentity.isLegacyInvalidToken(acc.access)) {
                            return@forEach
                        }
                        try {
                            // 重新读取最新账号记录，避免拿着循环前快照覆盖并发续期后的 Token
                            var current = store.getTraeAccounts().firstOrNull { it.id == acc.id }
                                ?: return@forEach
                            var api = TraeApi(current.access, current.device)
                            var status = api.status()
                            if (status is TraeStatus.AuthFailed) {
                                val renewed = TraeApi.exchangeToken(current.refresh)
                                if (renewed != null) {
                                    current = current.copy(access = renewed.first, refresh = renewed.second)
                                    store.updateTraeAccount(current)
                                    api = TraeApi(renewed.first, current.device)
                                    status = api.status()
                                }
                            }
                            val label = current.display().fullLabel
                            when (status) {
                                is TraeStatus.AuthFailed -> lines.add(
                                    "Trae·$label：Token 失效，请在电脑上重跑 run.cmd 重新提取"
                                )

                                is TraeStatus.Failed -> lines.add(
                                    "Trae·$label：查询失败 " +
                                        status.message.ifBlank { "code=${status.code}" }
                                )

                                is TraeStatus.Ok -> {
                                    val json = status.json
                                    val checkedIn = json.optBoolean("checked_in")
                                    store.updateTraeAccount(
                                        current.copy(
                                            lastResult = if (checkedIn) "今日已签到" else "今日未签到",
                                            checkedInDate = todayStr,
                                            checkedIn = checkedIn,
                                        )
                                    )
                                    val usage = api.entUsage()
                                    val sb = StringBuilder(
                                        "Trae·$label：今日${if (checkedIn) "已签到" else "未签到"}"
                                    )
                                    json.optInt("credits", -1).takeIf { it >= 0 }
                                        ?.let { sb.append("，今日 +$it") }
                                    usage?.let { sb.append("\n    额度已用 ${it.first} / ${it.second}") }
                                    lines.add(sb.toString())
                                }
                            }
                        } catch (e: Exception) {
                            lines.add("Trae·${acc.display().fullLabel}：查询失败 ${e.message}")
                        }
                    }
                    // WorkBuddy：遍历全部账号
                    val wbAccounts = store.getWbAccounts()
                    if (wbAccounts.isEmpty()) lines.add("WorkBuddy：未导入 Token")
                    wbAccounts.forEach { acc ->
                        if (acc.token.isBlank() || acc.domain.isBlank() ||
                            AccountIdentity.isLegacyInvalidToken(acc.token)
                        ) return@forEach
                        try {
                            // 与定时/手动签到共用同一把互斥锁（RT 每次续期会轮换，并发刷新会互顶失效）；
                            // 锁内重新读取最新账号，避免拿着等待期间的旧 Token/旧 RT 去请求
                            val line = WbCheckinGate.mutex.withLock {
                                val fresh = store.getWbAccounts().firstOrNull { it.id == acc.id }
                                    ?: return@withLock null
                                var current = fresh
                                var resp = ApiClient.postRaw(
                                    "${current.domain}/v2/billing/meter/checkin-activity-status",
                                    "{}", "Bearer ${current.token}",
                                )
                                var json = WorkBuddyApi.parseJson(resp.body)
                                var auth = WorkBuddyApi.isAuthFailure(resp, json)
                                if (auth) {
                                    val renewed = WorkBuddyApi.refreshToken(current.refresh)
                                    if (renewed != null) {
                                        current = current.copy(token = renewed.first, refresh = renewed.second)
                                        store.updateWbAccount(current)
                                        resp = ApiClient.postRaw(
                                            "${current.domain}/v2/billing/meter/checkin-activity-status",
                                            "{}", "Bearer ${current.token}",
                                        )
                                        json = WorkBuddyApi.parseJson(resp.body)
                                        auth = WorkBuddyApi.isAuthFailure(resp, json)
                                    }
                                }
                                val label = current.display().fullLabel
                                val wbJson = json
                                val data = wbJson?.optJSONObject("data")
                                when {
                                    auth -> "WorkBuddy·$label：" +
                                        (if (current.refresh.isBlank())
                                            "Token 失效，且未导入 refreshToken（重跑 run.cmd 后重新粘贴即可启用自动续期）"
                                        else "Token 失效，自动刷新被拒" +
                                            "（code=${wbJson?.optInt("code") ?: resp.code}），" +
                                            "请在电脑上重新运行 run.cmd 提取")
                                    wbJson == null -> "WorkBuddy·$label：查询失败 服务端响应不是合法 JSON" +
                                        "（HTTP ${resp.code}）"
                                    wbJson.optInt("code") == 0 && data != null -> {
                                        val checkedToday = data.optBoolean("today_checked_in")
                                        store.updateWbAccount(
                                            current.copy(
                                                lastResult = if (checkedToday) "今日已签到" else "今日未签到",
                                                checkedInDate = todayStr,
                                                checkedIn = checkedToday,
                                            )
                                        )
                                        wbStatusLine(label, checkedToday, data)
                                    }
                                    else -> "WorkBuddy·$label：查询失败 " +
                                        wbJson.optString("msg").ifBlank { wbJson.optString("message") }
                                            .ifBlank { "服务端返回 code=${wbJson.optInt("code")}" } +
                                        "（HTTP ${resp.code}）"
                                }
                            }
                            if (line != null) lines.add(line)
                        } catch (e: Exception) {
                            lines.add("WorkBuddy·${acc.display().fullLabel}：查询失败 ${e.message}")
                        }
                    }
                }
                // 查询已把最新签到状态写回账号：直接读取快照并同步渲染，避免异步刷新导致概览卡片不更新
                val snapshot = runBlocking { loadSnapshot() }
                runOnUiThread {
                    querying = false
                    queryBtn.isEnabled = true
                    queryBtn.alpha = 1f
                    queryBtn.text = "查询积分"
                    setStatus("")
                    render(snapshot)
                    showResultDialog("查询结果", lines)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    querying = false
                    queryBtn.isEnabled = true
                    queryBtn.alpha = 1f
                    queryBtn.text = "查询积分"
                    setStatus("查询失败：${e.message}", Tone.ERROR)
                    // 异常前可能已有部分账号写回，仍刷新一次避免界面与存储不一致
                    refreshAccountLists()
                }
            }
        }.start()
    }

    private fun wbStatusLine(
        label: String,
        checkedToday: Boolean,
        data: JSONObject,
    ): String {
        val sb = StringBuilder(
            "WorkBuddy·$label：今日${if (checkedToday) "已签到" else "未签到"}"
        )
        (data.intOrNull("today_credit") ?: data.intOrNull("daily_credit"))
            ?.let { sb.append("，今日 +$it") }

        val activity = data.optString("activity_name").ifBlank { "-" }
        val serverStreak = data.intOrNull("streak_days")
        sb.append(
            if (serverStreak != null) "\n    服务端本期累计 $serverStreak 天（活动：$activity）"
            else "\n    活动：$activity"
        )

        val extra = mutableListOf<String>()
        // total_credits 是本期活动口径，不是账号历史总积分，必须标「本期」
        data.intOrNull("total_credits")?.let { extra.add("本期累计 $it 积分") }
        if (extra.isNotEmpty()) sb.append("\n    ").append(extra.joinToString(" · "))
        return sb.toString()
    }

    private fun showResultDialog(title: String, lines: List<String>) {
        val metrics = resources.displayMetrics
        val cardWidth = (metrics.widthPixels * 0.88f).toInt()
        val cardPaddingH = dp(20)
        val bodyWidth = cardWidth - cardPaddingH * 2

        val dlg = Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(this@MainActivity, UiKit.PageBg, 22)
            setPadding(cardPaddingH, dp(18), cardPaddingH, dp(16))
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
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

        val closeBtn = UiKit.button(this, "关闭", UiKit.Btn.SOFT) { dlg.dismiss() }
        card.addView(closeBtn, lpMatch(BTN_H_SUB, topMarginDp = 16))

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
