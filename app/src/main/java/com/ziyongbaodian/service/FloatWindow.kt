package com.ziyongbaodian.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import com.ziyongbaodian.R
import com.ziyongbaodian.data.Bank
import com.ziyongbaodian.data.Prefs
import com.ziyongbaodian.data.Question
import com.ziyongbaodian.databinding.ViewFloatBallBinding
import com.ziyongbaodian.databinding.ViewFloatCardBinding
import com.ziyongbaodian.databinding.ViewFloatRangeBinding
import com.ziyongbaodian.search.ScreenOptions
import com.ziyongbaodian.util.DeepSeekClient
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 悬浮答案卡片 / 收起后的小球 / 检测范围框 */
class FloatWindow(private val service: AccessibilityService) {

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val ctx = ContextThemeWrapper(service, R.style.Theme_ZiyongBaodian)

    private var card: ViewFloatCardBinding? = null
    private var ball: ViewFloatBallBinding? = null
    private var range: ViewFloatRangeBinding? = null

    private var cardParams: WindowManager.LayoutParams? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var rangeParams: WindowManager.LayoutParams? = null

    private var buttonsHidden = false
    private var cardHiddenForRange = false
    private var currentQuestion: Question? = null
    private var currentQuery: String = ""

    /** 题型提示（detectOnce 从识别文本检测），AI 请求时拼在题目文本后 */
    private var currentTypeHint: String = ""

    // ---------------- DeepSeek AI 兜底 ----------------
    private val mainHandler = Handler(Looper.getMainLooper())
    private val aiExecutor = Executors.newSingleThreadExecutor()

    /** AI 请求序号：新题出现或卡片重建时旧响应作废 */
    private var aiSeq = 0

    /** AI 是否在途（展示"思考中"期间，别的状态不得覆盖卡片） */
    private var aiPending = false

    /** 当前 query 的 AI 尝试次数（临时性失败自动重试 1 次） */
    private var aiAttempts = 0

    /** 在途 AI 请求的稳定键：同一道题（键相同）在途时不重复排队 */
    private var aiInFlightKey: String? = null

    /** AI 答案短期缓存：key=归一化 query，value=(答案, 时间戳)。避免滚动回看同一题重复烧 token */
    private data class AiCacheEntry(val answer: String, val at: Long)
    private val aiCache = object : LinkedHashMap<String, AiCacheEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AiCacheEntry>): Boolean =
            size > 30
    }
    private val aiCacheTtlMs = 10 * 60 * 1000L

    /**
     * 识别文本是否「像一道题」：至少 2 个选项行（A./B. 标记 或 独立的对/错行）
     * 且剔除选项行后题干 ≥ 10 字。不满足 → 大概率是设置页/首页等无题界面，
     * 不触发 AI 兜底，省 token。
     */
    private fun looksLikeQuestion(raw: String): Boolean {
        var letterOpts = 0
        var judgeA = false
        var judgeB = false
        for (line in raw.split('\n')) {
            val t = line.trim()
            when {
                t.length >= 2 && t[0] in 'A'..'H' &&
                    (t.length == 2 || t[1] in ".．、,，:：)）]" || t[1] == '　' || t[1] == ' ') ->
                    letterOpts++
                t == "对" || t == "正确" || t == "√" -> judgeA = true
                t == "错" || t == "错误" || t == "×" -> judgeB = true
            }
        }
        val optCount = maxOf(letterOpts, if (judgeA && judgeB) 2 else 0)
        if (optCount < 2) return false
        val stemLen = Bank.engine.normQueryNoOpts(raw).length
        return stemLen >= 10
    }

    private fun aiCacheKey(query: String): String = aiKey(query)

    /**
     * AI 请求/缓存的稳定键：剔除选项行 + 去掉数字。
     * 考试页的「计时 00:12:18」每秒都在变，不去数字的话同一道题每秒
     * 都会被当成新题，请求队列被塞满、缓存永远命不中。
     */
    private fun aiKey(query: String): String =
        Bank.engine.normQueryNoOpts(query).filter { !it.isDigit() }.take(120)

    /** 查缓存：命中且未过期返回答案文本（按稳定键） */
    private fun aiCacheGet(query: String): String? {
        synchronized(aiCache) {
            val e = aiCache[aiCacheKey(query)] ?: return null
            return if (System.currentTimeMillis() - e.at <= aiCacheTtlMs) e.answer else null
        }
    }

    private fun aiCachePut(query: String, answer: String) {
        synchronized(aiCache) {
            aiCache[aiCacheKey(query)] = AiCacheEntry(answer, System.currentTimeMillis())
        }
    }

    /**
     * 真实屏幕尺寸（把状态栏 / 导航条算进去）。
     * resources.displayMetrics 给的是「应用可用区域」，比真机屏幕矮一条导航条
     * （本机 2154 vs 2280），拿它当拖动上限，窗口就会永远停在导航条上方一点、
     * 到不了屏幕最底下。这里取 displayMetrics 与真实尺寸的较大值，两种口径都覆盖。
     */
    private val realSize: Point by lazy {
        val dm = service.resources.displayMetrics
        val size = Point(dm.widthPixels, dm.heightPixels)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                size.x = max(size.x, b.width())
                size.y = max(size.y, b.height())
            } else {
                val real = Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealSize(real)
                size.x = max(size.x, real.x)
                size.y = max(size.y, real.y)
            }
        }
        size
    }

    private val screenW: Int get() = realSize.x
    private val screenH: Int get() = realSize.y
    private val density: Float get() = service.resources.displayMetrics.density

    // ---------------- 窗口 ----------------

    fun attach() {
        if (card != null || ball != null) return
        buttonsHidden = Prefs.hideButtons
        addCard()
    }

    fun detach() {
        aiSeq++                       // 作废在途的 AI 响应
        card?.let { runCatching { wm.removeView(it.root) } }
        ball?.let { runCatching { wm.removeView(it.root) } }
        range?.let { runCatching { wm.removeView(it.root) } }
        card = null
        ball = null
        range = null
        cardParams = null
        ballParams = null
        rangeParams = null
    }

    private fun baseFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    private fun newParams(w: Int, h: Int, x: Int, y: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1)
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(w, h, type, baseFlags(), PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.START
        p.x = x
        p.y = y
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            p.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return p
    }

    private fun addCard() {
        if (card != null) return
        val b = ViewFloatCardBinding.inflate(LayoutInflater.from(ctx))
        // 保存的是上一次的像素尺寸，换设备或改了系统显示大小/分辨率后可能超出屏幕，
        // 这里统一夹到当前屏幕范围内，保证任何机型上卡片都能完整显示
        val maxW = (screenW - (8 * density).toInt()).coerceAtLeast(minW())
        val maxH = (screenH - (8 * density).toInt()).coerceAtLeast(minH())
        val w = if (Prefs.floatW > 0) Prefs.floatW.coerceIn(minW(), maxW)
        else (screenW * 0.64f).toInt().coerceIn(minW(), maxW)
        val h = if (Prefs.floatH > 0) Prefs.floatH.coerceIn(minH(), maxH)
        else (screenH * 0.28f).toInt().coerceIn(minH(), maxH)
        val x = Prefs.floatX.coerceIn(0, max(0, screenW - w))
        val y = Prefs.floatY.coerceIn(0, max(0, screenH - h))
        val p = newParams(w, h, x, y)
        cardParams = p
        card = b
        applyTheme()
        bindCardActions(b, p)
        // 恢复原有题目，没有题才显示空闲提示
        val q = currentQuestion
        if (q != null) renderQuestion(q) else showIdle()
        runCatching { wm.addView(b.root, p) }
    }

    private fun saveGeometry() {
        val p = cardParams ?: return
        Prefs.floatX = p.x
        Prefs.floatY = p.y
        Prefs.floatW = p.width
        Prefs.floatH = p.height
    }

    private fun removeCard() {
        card?.let { runCatching { wm.removeView(it.root) } }
        card = null
    }

    private fun addBall() {
        if (ball != null) return
        val b = ViewFloatBallBinding.inflate(LayoutInflater.from(ctx))
        val size = (Prefs.ballSize * density).toInt()
        // 小球位置与卡片位置分开存：没拖过小球（ball_x/ball_y 还没写入）时落到卡片收起前的位置
        val defX = Prefs.floatX.coerceIn(0, max(0, screenW - size))
        val defY = Prefs.floatY.coerceIn(0, max(0, screenH - size))
        val x = if (Prefs.ballX >= 0) Prefs.ballX.coerceIn(0, max(0, screenW - size)) else defX
        val y = if (Prefs.ballY >= 0) Prefs.ballY.coerceIn(0, max(0, screenH - size)) else defY
        val p = newParams(size, size, x, y)
        ballParams = p
        ball = b
        b.root.setOnTouchListener(
            DragTouch(p, b.root, savePos = true, onTap = {
                removeBall()
                addCard()
            }, onLong = null, saveBall = true)
        )
        applyBallStyle()
        runCatching { wm.addView(b.root, p) }
    }

    /** 悬浮球（小爱心 / 小花朵 / 自定义文字）的透明度、大小与颜色：设置改动后即时生效 */
    private fun applyBallStyle() {
        val b = ball ?: return
        val p = ballParams ?: return
        val size = (Prefs.ballSize * density).toInt()
        when (Prefs.ballStyle) {
            Prefs.BALL_STYLE_TEXT -> {
                // 自定义文字 / 符号：白色阴影当描边光晕，任何壁纸上都看得清
                b.ballHalo.visibility = View.GONE
                b.ballIcon.visibility = View.GONE
                b.ballText.visibility = View.VISIBLE
                b.ballText.text = Prefs.ballText
                b.ballText.setTextSize(
                    TypedValue.COMPLEX_UNIT_PX,
                    (size * 0.52f).coerceAtLeast(14 * density)
                )
                b.ballText.setTextColor(Prefs.ballColor)
                b.ballText.setShadowLayer(size * 0.08f, 0f, 0f, 0xE6FFFFFF.toInt())
            }
            else -> {
                b.ballText.visibility = View.GONE
                b.ballHalo.visibility = View.VISIBLE
                b.ballIcon.visibility = View.VISIBLE
                val res = when (Prefs.ballStyle) {
                    Prefs.BALL_STYLE_FLOWER -> R.drawable.ic_flower
                    Prefs.BALL_STYLE_STAR -> R.drawable.ic_ball_star
                    Prefs.BALL_STYLE_CIRCLE -> R.drawable.ic_ball_circle
                    else -> R.drawable.ic_ball_heart
                }
                b.ballHalo.setImageResource(res)
                b.ballIcon.setImageResource(res)
                // 图形占球体的近九成，光晕比本体大一圈（白色描边，浅色壁纸上也能看清）
                val icon = (size * 0.88f).toInt().coerceAtLeast((16 * density).toInt())
                val halo = (icon * 1.18f).toInt()
                b.ballHalo.layoutParams =
                    android.widget.FrameLayout.LayoutParams(halo, halo, Gravity.CENTER)
                b.ballIcon.layoutParams =
                    android.widget.FrameLayout.LayoutParams(icon, icon, Gravity.CENTER)
                b.ballIcon.imageTintList = android.content.res.ColorStateList.valueOf(Prefs.ballColor)
                b.ballHalo.imageTintList = android.content.res.ColorStateList.valueOf(0xE6FFFFFF.toInt())
            }
        }
        if (p.width != size || p.height != size) {
            p.width = size
            p.height = size
            p.x = p.x.coerceIn(0, max(0, screenW - size))
            p.y = p.y.coerceIn(0, max(0, screenH - size))
            runCatching { wm.updateViewLayout(b.root, p) }
        }
        // 0% 也保留一点点可点性，避免完全看不见
        b.root.alpha = (Prefs.ballAlpha / 100f).coerceIn(0.08f, 1f)
    }

    fun refreshBall() = applyBallStyle()

    /** 恢复默认设置后：浮窗按默认位置与外观重建（当前题目保留，重新搜题时还在） */
    fun onSettingsReset() {
        if (ball != null) {
            removeBall()
            addBall()
        } else if (card != null) {
            removeCard()
            addCard()
        }
    }

    private fun removeBall() {
        ball?.let { runCatching { wm.removeView(it.root) } }
        ball = null
    }

    // ---------------- 内容 ----------------

    fun showIdle() {
        val b = card ?: return
        b.tvAnswerLabel.text = "答案"
        b.tvAnswer.setTextColor(idleColor())
        b.tvAnswer.text = "—"
        b.tvContent.text = when {
            !Bank.ready -> "题库初始化中，请稍等…"
            Bank.questions.isEmpty() ->
                "还没有题库。\n\n回到 App 首页导入题库（支持 txt / json / csv），导入后这里会自动开始识别。"
            else ->
                "题库已就绪（${Bank.questions.size} 道题）\n\n打开任意题目页面，让题目出现在屏幕中间，浮窗会自动识别并给出答案。"
        }
    }

    /** 保留接口：卡片已不显示状态文字 */
    fun setStatus(text: String) {
    }

    fun showNoMatch(query: String, typeHint: String = "") {
        val b = card ?: return
        currentQuestion = null
        currentQuery = query
        currentTypeHint = typeHint
        b.tvAnswerLabel.text = "答案"
        b.tvAnswer.setTextColor(idleColor())
        b.tvAnswer.text = "未匹配到"
        val preview = if (query.length > 70) query.take(70) + "…" else query
        b.tvContent.text =
            "已识别：\n$preview\n\n本地题库里没有找到这道题。\n\n可以试试：\n· 拖动浮窗，让题干完整出现在屏幕上\n· 点左上角框选图标，把检测范围限定在题目区域\n· 导入包含这道题的题库"
        maybeAskAi(query)
    }

    /** 屏幕上没有读到足够的文字（范围未设置 / 范围过小 / 图片题）时的提示 */
    fun showTooFewText() {
        val b = card ?: return
        if (currentQuestion != null || aiPending) return
        b.tvAnswerLabel.text = "答案"
        b.tvAnswer.setTextColor(idleColor())
        b.tvAnswer.text = "文字过少"
        b.tvContent.text =
            "识别到的文字太少。\n\n请点浮窗左上角的框选图标，把识别范围框住题目区域后再试。\n\n若题目是图片渲染，无障碍读不到文字，需要文字版页面。"
    }

    /**
     * 本地未命中时的 DeepSeek 兜底：开关开启且 Key 已填才发起请求。
     * 展示期间来了新题目（aiSeq 变化）或卡片被收起，旧响应直接丢弃。
     * 临时性失败（网络 / 5xx）30 秒后自动重试 1 次；40x 类（Key 无效 / 余额）不重试。
     */
    private fun maybeAskAi(query: String, isRetry: Boolean = false) {
        if (!Prefs.aiReady()) return
        val b = card ?: return
        // 无题界面（设置页/首页等）不触发 AI，省 token
        if (!looksLikeQuestion(query)) return
        val key = aiKey(query)
        // 10 分钟内问过的题直接用缓存答案，不重复提交
        if (!isRetry) {
            val cached = aiCacheGet(query)
            if (cached != null) {
                showAiAnswer(currentQuery, cached, dark = Prefs.floatDark, cached = true)
                return
            }
        }
        // 同一道题（稳定键相同）已在请求中：不再排队，保持「思考中」状态。
        // 考试页的计时器每秒都变，没有这道防线的话每秒都会排一个新请求。
        if (!isRetry && aiInFlightKey == key) {
            val dark2 = Prefs.floatDark
            b.tvAnswerLabel.text = "AI 解答"
            b.tvAnswerLabel.setTextColor(if (dark2) 0x8FFFFFFF.toInt() else 0xFF8A94A6.toInt())
            b.tvAnswer.setTextColor(idleColor())
            b.tvAnswer.text = "${Prefs.aiProviderLabel} 思考中…"
            return
        }
        val token = ++aiSeq
        val apiKey = Prefs.aiApiKey
        val model = Prefs.aiModel
        val dark = Prefs.floatDark
        aiInFlightKey = key

        aiAttempts = if (isRetry) aiAttempts + 1 else 1
        aiPending = true

        b.tvAnswerLabel.text = "AI 解答"
        b.tvAnswerLabel.setTextColor(if (dark) 0x8FFFFFFF.toInt() else 0xFF8A94A6.toInt())
        b.tvAnswer.setTextColor(idleColor())
        b.tvAnswer.text =
            if (isRetry) "${Prefs.aiProviderLabel} 重试中（第 $aiAttempts 次）…" else "${Prefs.aiProviderLabel} 思考中…"

        aiExecutor.execute {
            val result = DeepSeekClient.ask(apiKey, model, query, currentTypeHint)
            mainHandler.post {
                aiPending = false
                if (aiInFlightKey == key) aiInFlightKey = null
                val cb = card ?: return@post
                // 已被新题覆盖或卡片已收起 → 丢弃；但计时器导致的文本微变
                // （稳定键相同）不算新题，答案照常显示
                if (token != aiSeq || currentQuestion != null) return@post
                if (currentQuery != null && aiKey(currentQuery) != key) return@post
                if (result.error == null && !result.answer.isNullOrBlank()) {
                    aiCachePut(query, result.answer.trim())
                    showAiAnswer(currentQuery ?: query, result.answer.trim(), dark)
                } else {
                    cb.tvAnswer.setTextColor(idleColor())
                    cb.tvAnswer.text = "AI 未答出"
                    val reason = result.error ?: "未知错误"
                    val preview = if (query.length > 70) query.take(70) + "…" else query
                    cb.tvContent.text =
                        "已识别：\n$preview\n\n${Prefs.aiProviderLabel} 调用失败：$reason\n\n· 请在 设置 → AI 兜底 检查网络与 API Key\n· Key 余额不足或模型名有误也会导致失败"
                    // 临时性错误（网络 / 5xx）30 秒后自动重试 1 次；40x 类不重试
                    val transient = !reason.contains("HTTP 4") && aiAttempts < 2
                    if (transient) {
                        android.util.Log.w("FloatWindow", "AI retry in 30s: $reason")
                        mainHandler.postDelayed({
                            val c2 = card ?: return@postDelayed
                            if (currentQuestion == null && aiKey(currentQuery ?: "") == key && Prefs.aiReady()) {
                                maybeAskAi(query, isRetry = true)
                            }
                        }, 30_000)
                    }
                }
            }
        }
    }

    /**
     * 渲染 AI 答案卡片（网络返回与缓存命中共用）。
     * cached=true 时标题标注「（缓存）」，让用户知道没有重新请求。
     */
    private fun showAiAnswer(query: String, ansText: String, dark: Boolean, cached: Boolean = false) {
        val cb = card ?: return
        val answerColor = Prefs.answerColor
        val lines = ansText.lines()
        val first = lines.firstOrNull()
            ?.removePrefix("答案：")
            ?.removePrefix("答案:")
            ?.trim()
        cb.tvAnswerLabel.text = "AI 解答" + if (cached) "（缓存）" else ""
        cb.tvAnswerLabel.setTextColor(if (dark) 0x8FFFFFFF.toInt() else 0xFF8A94A6.toInt())
        cb.tvAnswer.setTextColor(answerColor)
        cb.tvAnswer.text = if (first.isNullOrBlank()) ansText else first

        // ---- 内容区：识别到的题目 + AI 解答，上下对照 ----
        val normalColor = if (dark) Prefs.questionColor else 0xFF111827.toInt()
        val hintColor = if (dark) 0x8FFFFFFF.toInt() else 0xFF8A94A6.toInt()
        val qPreview = if (query.length > 400) query.take(400) + "…" else query

        val sb = StringBuilder()
        sb.append("识别到的题目：\n")
        val h1End = sb.length
        sb.append(qPreview)
        val qEnd = sb.length
        sb.append("\n\n")
        sb.append("${Prefs.aiProviderLabel} 解答 · 仅供参考" + (if (cached) "（缓存）" else "") + "：\n")
        val h2End = sb.length
        sb.append(ansText)
        val ansEnd = sb.length

        // 模型表示无法确定题目 → 大概率识别范围裁掉了题干 / 题目未完整出现在屏幕。
        // 引导文字必须在 SpannableString 创建之前追加，否则 setSpan 位置越界会崩溃。
        val uncertain = ansText.contains("无法确定") || ansText.contains("无法作答") ||
            ansText.contains("信息不完整") || ansText.contains("无法判断")
        if (uncertain) {
            sb.append(
                if (Prefs.range() != null)
                    "\n\n· 已框选识别范围：题目可能被裁掉，点左上角框选图标调整范围"
                else
                    "\n\n· 点左上角框选图标，把识别范围框住题目区域后重试"
            )
        }

        val sp = SpannableString(sb.toString())
        sp.setSpan(ForegroundColorSpan(hintColor), 0, h1End, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sp.setSpan(ForegroundColorSpan(hintColor), qEnd, h2End, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val firstLineLen = ansText.lines().firstOrNull()?.length ?: 0
        if (firstLineLen > 0) {
            sp.setSpan(
                ForegroundColorSpan(answerColor), h2End, h2End + firstLineLen,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sp.setSpan(
                StyleSpan(Typeface.BOLD), h2End, h2End + firstLineLen,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        if (h2End + firstLineLen < ansEnd) {
            sp.setSpan(
                ForegroundColorSpan(normalColor), h2End + firstLineLen, ansEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        if (uncertain && sb.length > ansEnd) {
            sp.setSpan(
                ForegroundColorSpan(hintColor), ansEnd, sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        cb.tvContent.setTextColor(normalColor)
        cb.tvContent.textSize = Prefs.textSize.toFloat()
        cb.tvContent.text = sp
        cb.scroll.scrollTo(0, 0)
    }

    fun showQuestion(q: Question, query: String) {
        currentQuestion = q
        currentQuery = query
        renderQuestion(q)
    }

    private fun renderQuestion(q: Question) {
        val b = card ?: return
        val dark = Prefs.floatDark
        val answerColor = Prefs.answerColor
        val normalColor = if (dark) Prefs.questionColor else 0xFF111827.toInt()

        // ---- 选项与答案：以屏幕实际显示为准 ----
        // 有些 App 会打乱选项顺序，题库里的「B」到屏幕上可能已经是「C」。
        // 这里从屏幕文字里解析出真实选项，用答案内容反查屏幕上的字母。
        val answerTexts = q.answerIndexes.mapNotNull { q.options.getOrNull(it) }
        val answerNorms = answerTexts.map { ScreenOptions.canon(it) }
        val bankNorms = q.options.map { ScreenOptions.canon(it) }

        // 判断题专用：与单选题同框时，识别文本里必有 A/B/C 字母标记，
        // 通用解析会拿单选的选项顶掉「对/错」行，导致严格模式永远等待。
        // 判断题的选项固定为 正确/错误（canon 同义），直接在识别文本里找
        // 独立成行的对/错，绕过通用解析。
        val isJudgeQ = q.options.size == 2 &&
            bankNorms.toSet() == setOf("正确", "错误")
        val screen: List<ScreenOptions.Opt> = if (isJudgeQ) {
            val judgeOpts = ArrayList<ScreenOptions.Opt>()
            for (line in (currentQuery ?: "").split('\n')) {
                val t = line.trim()
                val canon = ScreenOptions.canon(t)
                when (canon) {
                    "正确" -> if (judgeOpts.none { it.label == 'A' }) judgeOpts.add(ScreenOptions.Opt('A', t))
                    "错误" -> if (judgeOpts.none { it.label == 'B' }) judgeOpts.add(ScreenOptions.Opt('B', t))
                }
            }
            if (judgeOpts.size == 2) judgeOpts else emptyList()
        } else {
            ScreenOptions.parse(currentQuery).filter { it.text.isNotBlank() }
        }
        // 选项匹配：先精确，再前缀容错——选项在框边被截断时，
        // 屏幕文字是题库选项的前缀（两边都 ≥8 字才认，避免短选项误配）
        fun optMatched(sn: String, norms: List<String>): Boolean {
            if (sn.isBlank()) return false
            if (norms.contains(sn)) return true
            return norms.any { (sn.length >= 8 && it.startsWith(sn)) || (it.length >= 8 && sn.startsWith(it)) }
        }
        val screenHits = screen.count { optMatched(ScreenOptions.canon(it.text), bankNorms) }
        val screenAnswers = screen.filter { optMatched(ScreenOptions.canon(it.text), answerNorms) }
        android.util.Log.d(
            "ScreenSearch",
            "render: q=${q.id} opts=${q.options.size} screen=${screen.size} hits=$screenHits " +
                "ans=${screenAnswers.size}/${answerNorms.size} texts=" +
                screen.joinToString("|") { "${it.label}:${ScreenOptions.canon(it.text)}" } +
                " bank=[" + bankNorms.joinToString("|") + "]"
        )
        // 只要答案内容在屏幕上被完整找到就按屏幕字母换算（题目匹配已由引擎确认，
        // 内容精确命中屏幕选项即为该选项的真实字母）。
        // 不再要求「认出 ≥2 个选项」——打乱选项 / 只框到部分选项时同样生效。
        val useScreen = answerNorms.isNotEmpty() &&
            screenAnswers.size == answerNorms.size

        val options: List<Pair<Char, String>> =
            if (useScreen) screen.map { it.label to it.text }
            else q.options.mapIndexed { i, t -> q.optionLabel(i)[0] to t }
        val answerLabels: String =
            if (useScreen) screenAnswers.joinToString("") { it.label.toString() }
            else q.answerLabel()
        val answerContent: String =
            if (useScreen) screenAnswers.joinToString("；") { it.text }
            else q.answerContent()
        val answerSet: Set<Char> = if (useScreen) screenAnswers.map { it.label }.toSet()
        else q.answerIndexes.map { q.optionLabel(it)[0] }.toSet()

        // 乱序模式：题干已由引擎命中，但要求「全部选项都识别到」才出答案
        var strictBlock = false
        var missingOpts: List<String> = emptyList()
        if (Prefs.strictShuffleMode && !(useScreen && screenHits == q.options.size)) {
            strictBlock = true
            val matchedNs = screen.map { ScreenOptions.canon(it.text) }
            missingOpts = q.options.filter { t ->
                val n = ScreenOptions.canon(t)
                n.isNotEmpty() && matchedNs.none { m ->
                    m == n || (m.length >= 8 && n.startsWith(m)) || (n.length >= 8 && m.startsWith(n))
                }
            }
        }

        if (!useScreen && screenHits > 0) {
            // 屏幕上见过题库选项但没认全：记录到日志，便于排查换算失败的场景
            android.util.Log.d(
                "FloatWindow",
                "remap skipped: screen=${screen.size} hits=$screenHits answers=${screenAnswers.size}/${answerNorms.size}"
            )
        }

        // ---- 乱序模式等待选项状态：不出答案，提示补全 ----
        if (strictBlock) {
            b.tvAnswerLabel.text = "答案"
            b.tvAnswerLabel.setTextColor(if (dark) 0x8FFFFFFF.toInt() else 0xFF8A94A6.toInt())
            b.tvAnswer.setTextColor(idleColor())
            b.tvAnswer.text = "等待选项"
            val missText = missingOpts.take(2)
                .joinToString("；") { it.take(14) + if (it.length > 14) "…" else "" }
            b.tvContent.setTextColor(normalColor)
            b.tvContent.textSize = Prefs.textSize.toFloat()
            b.tvContent.text = buildString {
                append(q.q.trim()).append("\n")
                append("\n· 乱序模式：识别到题干与全部选项才出答案，保证字母不标错\n")
                if (missingOpts.isEmpty()) {
                    append("\n· 选项还没识别到，请调整识别范围或滚动屏幕")
                } else {
                    append("\n· 还差 ").append(missingOpts.size).append(" 个选项：").append(missText)
                    append("\n\n· 请滚动屏幕让选项进入识别范围，或调整框选范围")
                }
            }
            b.scroll.scrollTo(0, 0)
            return
        }

        // ---- 顶部答案区 ----
        b.tvAnswerLabel.text = "答案"
        b.tvAnswerLabel.setTextColor(if (dark) 0x8FFFFFFF.toInt() else 0xFF8A94A6.toInt())
        b.tvAnswer.setTextColor(answerColor)
        b.tvAnswer.text =
            if (answerContent.isBlank()) answerLabels else "$answerLabels　$answerContent"

        // ---- 下方题目与选项 ----
        val sb = StringBuilder()
        sb.append(q.q.trim()).append("\n")
        val spans = ArrayList<Pair<Int, Int>>()
        for ((label, text) in options) {
            sb.append("\n")
            val start = sb.length
            sb.append(label).append("  ").append(text)
            if (answerSet.contains(label)) spans.add(start to sb.length)
        }
        if (q.answerIndexes.isEmpty()) sb.append("\n\n答案：").append(q.ans)
        if (useScreen && !q.isJudge && answerLabels != q.answerLabel()) {
            sb.append("\n\n· 该应用打乱了选项顺序，已按屏幕上的顺序标出正确答案")
        }
        if (!useScreen && answerContent.isNotBlank()) {
            sb.append("\n\n· 屏幕上未框全选项（或顺序与题库不同），答案字母为题库顺序；请按答案内容对照屏幕选项")
        }

        val sp = SpannableString(sb.toString())
        for ((start, end) in spans) {
            sp.setSpan(ForegroundColorSpan(answerColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        b.tvContent.setTextColor(normalColor)
        b.tvContent.textSize = Prefs.textSize.toFloat()
        b.tvContent.text = sp
        b.scroll.scrollTo(0, 0)
    }

    private fun idleColor(): Int =
        if (Prefs.floatDark) 0x66FFFFFF else 0xFFB4BCC8.toInt()

    // ---------------- 主题 ----------------

    private fun applyTheme() {
        val b = card ?: return
        val dark = Prefs.floatDark
        b.root.setBackgroundResource(if (dark) R.drawable.bg_float_card else R.drawable.bg_float_card_light)
        // 背景单独一层透明度：调到 0 只剩文字浮在屏幕上，文字本身依旧清晰
        b.root.background?.mutate()?.alpha = (Prefs.bgAlpha * 255 / 100).coerceIn(0, 255)
        // 只给文字单独一层透明度：背景由上面那行控制，两者互不牵连，
        // 这样既能「只要文字不要背景」，也能把文字调淡避免挡屏（最低 5%）
        val textAlpha = (Prefs.textAlpha / 100f)
            .coerceIn(Prefs.MIN_TEXT_ALPHA / 100f, 1f)
        b.tvContent.alpha = textAlpha
        b.tvAnswer.alpha = textAlpha
        b.tvAnswerLabel.alpha = textAlpha
        val contentColor = if (dark) Prefs.questionColor else 0xFF111827.toInt()
        val btnText = if (dark) 0xB3FFFFFF.toInt() else 0xFF8A94A6.toInt()

        b.tvContent.setTextColor(contentColor)
        // 题目字号跟随设置（题干与选项统一）
        b.tvContent.textSize = Prefs.textSize.toFloat()
        b.tvAnswerLabel.setTextColor(if (dark) 0x8FFFFFFF.toInt() else 0xFF8A94A6.toInt())
        val tint = android.content.res.ColorStateList.valueOf(btnText)
        b.btnRange.imageTintList = tint
        b.btnMin.imageTintList = tint
        b.btnClose.imageTintList = tint
        b.resizeIcon.imageTintList = tint

        // 未匹配到题目时答案区是灰色的，重新渲染时再套用用户颜色
        if (currentQuestion == null) b.tvAnswer.setTextColor(idleColor())

        // 隐藏按钮时保留「框」（长按可恢复），只做淡出
        val vis = if (buttonsHidden) View.GONE else View.VISIBLE
        b.btnRange.visibility = View.VISIBLE
        b.btnRange.alpha = if (buttonsHidden) 0.3f else 1f
        b.btnMin.visibility = vis
        b.btnClose.visibility = vis
        b.resize.visibility = vis
    }

    /** 设置里改了颜色 / 主题后即时生效 */
    fun refreshTheme() {
        applyTheme()
        currentQuestion?.let { renderQuestion(it) }
    }

    // ---------------- 交互 ----------------

    private fun bindCardActions(b: ViewFloatCardBinding, p: WindowManager.LayoutParams) {
        // 右上角关闭：单击提示（防误触），长按才真正关闭
        b.btnClose.setOnClickListener {
            Toast.makeText(service, "长按关闭浮窗", Toast.LENGTH_SHORT).show()
        }
        b.btnClose.setOnLongClickListener {
            (service as? ScreenSearchService)?.closeSelf()
            true
        }
        b.btnMin.setOnClickListener { minimize() }
        // 长按左下角最小化按钮 = AI 兜底开关（点击仍是收起小球）
        b.btnMin.setOnLongClickListener {
            toggleAiFallback()
            true
        }
        b.btnRange.setOnClickListener { openRange() }
        // 长按「框」：隐藏 / 显示其余按钮
        b.btnRange.setOnLongClickListener {
            toggleButtons()
            true
        }
        // 答案区占满顶栏，必须自己接管拖动
        b.answerBox.setOnTouchListener(
            DragTouch(p, b.root, savePos = true, onTap = null, onLong = null)
        )

        // 标题栏剩余空隙也可拖动
        b.header.setOnTouchListener(
            DragTouch(p, b.root, savePos = true, onTap = null, onLong = null)
        )
        // 右下角缩放：拖动改尺寸；长按 = 乱序模式开关（识别到题干与全部选项才出答案）
        b.resize.setOnTouchListener(
            ResizeTouch(p, b.root, minW(), minH(), onLongPress = { toggleShuffleMode() })
        )
    }

    /** 乱序模式开关：开启后浮窗必须识别到题干与全部选项才出答案，保证字母与屏幕一一对应 */
    private fun toggleShuffleMode() {
        val next = !Prefs.strictShuffleMode
        Prefs.strictShuffleMode = next
        Toast.makeText(
            service,
            if (next) "乱序模式已开启：识别到题干与全部选项才出答案"
            else "乱序模式已关闭：未框全时按题库字母 + 内容显示",
            Toast.LENGTH_SHORT
        ).show()
        // 当前正显示题库命中的题，立刻按新模式重渲染
        currentQuestion?.let { renderQuestion(it) }
    }

    /** 长按「框」切换按钮显隐，长按后仍能点「框」恢复 */
    private fun toggleButtons() {
        buttonsHidden = !buttonsHidden
        Prefs.hideButtons = buttonsHidden
        applyTheme()
        Toast.makeText(
            service,
            if (buttonsHidden) "按钮已隐藏，长按左上角框选图标可恢复" else "按钮已显示",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * 长按浮窗左下角最小化按钮：切换 DeepSeek AI 兜底开关。
     * 开启时若本地未命中的题目正显示在卡片上，立即补发一次 AI 请求；
     * 关闭时作废在途请求，恢复纯离线。
     */
    private fun toggleAiFallback() {
        val turningOn = !Prefs.aiEnabled
        if (turningOn && Prefs.aiApiKey.isEmpty()) {
            Toast.makeText(
                service,
                "先到 设置 → AI 兜底 填入 DeepSeek API Key 再开启",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        Prefs.aiEnabled = turningOn
        if (turningOn) {
            Toast.makeText(
                service,
                "AI 兜底已开启：本地没找到的题会问 DeepSeek",
                Toast.LENGTH_SHORT
            ).show()
            // 当前正显示「未匹配到」→ 立刻补问一次
            if (currentQuestion == null && currentQuery.isNotEmpty()) {
                maybeAskAi(currentQuery)
            }
        } else {
            aiSeq++   // 作废在途的 AI 请求
            Toast.makeText(service, "AI 兜底已关闭：恢复纯本地答题", Toast.LENGTH_SHORT).show()
        }
    }

    private fun minimize() {
        val p = cardParams
        if (p != null) {
            Prefs.floatW = p.width
            Prefs.floatH = p.height
            Prefs.floatX = p.x
            Prefs.floatY = p.y
        }
        removeCard()
        addBall()
    }

    /** 最小尺寸：只保留顶栏 + 底栏可用，缩放不再做明显限制 */
    private fun minW(): Int = (72 * density).toInt()
    private fun minH(): Int = (68 * density).toInt()

    /** 拖动 + 点击 / 长按 */
    private inner class DragTouch(
        private val p: WindowManager.LayoutParams,
        private val root: View,
        private val savePos: Boolean,
        private val onTap: (() -> Unit)?,
        private val onLong: (() -> Unit)?,
        private val onMove: (() -> Unit)? = null,
        // 小球专用：松手时把位置写进 ball_x/ball_y，不碰卡片的 float_x/float_y，
        // 这样「收起 → 随便拖小球 → 展开」时卡片总能回到收起前的位置
        private val saveBall: Boolean = false
    ) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(service).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var originX = 0
        private var originY = 0
        private var moved = false
        private var longFired = false
        private val longRunnable = Runnable {
            if (!moved) {
                longFired = true
                onLong?.invoke()
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    originX = p.x
                    originY = p.y
                    moved = false
                    longFired = false
                    v.postDelayed(longRunnable, 520)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        v.removeCallbacks(longRunnable)
                    }
                    if (moved) {
                        p.x = (originX + dx).toInt().coerceIn(-6, max(0, screenW - p.width + 6))
                        p.y = (originY + dy).toInt().coerceIn(0, max(0, screenH - p.height))
                        runCatching { wm.updateViewLayout(root, p) }
                        onMove?.invoke()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longRunnable)
                    if (moved && savePos) {
                        if (saveBall) {
                            Prefs.ballX = p.x
                            Prefs.ballY = p.y
                        } else {
                            Prefs.floatX = p.x
                            Prefs.floatY = p.y
                        }
                    }
                    if (!moved && !longFired) onTap?.invoke()
                }
                MotionEvent.ACTION_CANCEL -> v.removeCallbacks(longRunnable)
            }
            return true
        }
    }

    private inner class ResizeTouch(
        private val p: WindowManager.LayoutParams,
        private val root: View,
        private val minW: Int,
        private val minH: Int,
        private val saveSize: Boolean = true,
        private val onMove: (() -> Unit)? = null,
        private val onLongPress: (() -> Unit)? = null
    ) : View.OnTouchListener {
        // 按下时手指距窗口右下角的距离，缩放过程中保持不变
        private var rightGap = 0f
        private var bottomGap = 0f
        // 长按：按住不动超过 500ms 触发一次；期间移动超 12px 或抬手即取消
        private var longPending = false
        private var longFired = false
        private var downX = 0f
        private var downY = 0f

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rightGap = p.width - (e.rawX - p.x)
                    bottomGap = p.height - (e.rawY - p.y)
                    downX = e.rawX
                    downY = e.rawY
                    longFired = false
                    if (onLongPress != null) {
                        longPending = true
                        v.postDelayed({
                            if (longPending) {
                                longPending = false
                                longFired = true
                                onLongPress?.invoke()
                            }
                        }, 500)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPending &&
                        (abs(e.rawX - downX) > 12 || abs(e.rawY - downY) > 12)
                    ) {
                        longPending = false
                    }
                    if (longFired) return true
                    // 用「手指位置 + 固定余量」算尺寸，窗口右下角始终跟手，
                    // 避免缩小过程中手指跑到窗口外导致手势被系统取消
                    p.width = ((e.rawX - p.x) + rightGap).toInt()
                        .coerceIn(minW, max(minW, screenW - p.x))
                    p.height = ((e.rawY - p.y) + bottomGap).toInt()
                        .coerceIn(minH, max(minH, screenH - p.y))
                    runCatching { wm.updateViewLayout(root, p) }
                    onMove?.invoke()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPending = false
                    if (longFired) return true
                    if (saveSize) {
                        Prefs.floatW = p.width
                        Prefs.floatH = p.height
                    }
                    onMove?.invoke()
                }
            }
            return true
        }
    }

    // ---------------- 范围 ----------------

    private fun openRange() {
        if (range != null) return
        // 先收起答案卡片，否则会挡住选框
        if (card != null) {
            saveGeometry()
            card?.let { runCatching { wm.removeView(it.root) } }
            card = null
            cardParams = null
            cardHiddenForRange = true
        }
        val b = ViewFloatRangeBinding.inflate(LayoutInflater.from(ctx))
        // 选区只保留边框、中间全透明，边框颜色随应用主题
        // （代码生成而非 bg_range.xml，方便按主题主色即时着色）
        val border = com.ziyongbaodian.util.Themes.color(service)
        val gd = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 6 * density
            setColor(android.graphics.Color.TRANSPARENT)
            setStroke((2 * density).toInt(), border)
        }
        b.root.background = gd
        // 工具条「完成」胶囊同步主题色（默认模板色是旧品牌蓝）
        b.btnDone.background.mutate().setTint(border)
        val preset = Prefs.range()
        val w = (preset?.width() ?: (screenW - (80 * density).toInt()))
            .coerceIn((120 * density).toInt().coerceAtMost(screenW), screenW)
        val h = (preset?.height() ?: (screenH / 3))
            .coerceIn((100 * density).toInt().coerceAtMost(screenH), screenH)
        val x = (preset?.left ?: (40 * density).toInt()).coerceIn(0, max(0, screenW - w))
        val y = (preset?.top ?: (screenH / 4)).coerceIn(0, max(0, screenH - h))
        val p = newParams(w, h, x, y)
        rangeParams = p
        range = b

        val updateSize = {
            b.tvRangeSize.text = "${p.width} × ${p.height}"
        }
        updateSize()

        // 整块框内任意位置都能拖动（完成/取消按钮、右下角缩放柄除外）
        b.root.setOnTouchListener(
            DragTouch(p, b.root, savePos = false, onTap = null, onLong = null, onMove = updateSize)
        )
        b.rangeHandle.setOnTouchListener(
            ResizeTouch(
                p, b.root,
                (200 * density).toInt(), (160 * density).toInt(),
                saveSize = false,
                onMove = updateSize
            )
        )
        b.btnDone.setOnClickListener {
            Prefs.setRange(Rect(p.x, p.y, p.x + p.width, p.y + p.height))
            closeRange()
            setStatus("已限定检测范围 ${p.width}×${p.height}")
            Toast.makeText(service, "已保存检测范围 ${p.width}×${p.height}", Toast.LENGTH_SHORT).show()
        }
        b.btnCancel.setOnClickListener { closeRange() }
        runCatching { wm.addView(b.root, p) }
    }

    private fun closeRange() {
        range?.let { runCatching { wm.removeView(it.root) } }
        range = null
        rangeParams = null
        if (cardHiddenForRange) {
            cardHiddenForRange = false
            if (ball == null) addCard()
        }
    }

    fun isRangeOpen(): Boolean = range != null
}
