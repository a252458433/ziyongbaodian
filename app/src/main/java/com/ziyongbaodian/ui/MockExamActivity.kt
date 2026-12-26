package com.ziyongbaodian.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ziyongbaodian.R
import com.ziyongbaodian.data.Bank
import com.ziyongbaodian.data.Db
import com.ziyongbaodian.data.MockExamSession
import com.ziyongbaodian.data.Question
import com.ziyongbaodian.data.Tiku
import com.ziyongbaodian.databinding.ActivityMockExamBinding
import com.ziyongbaodian.databinding.ItemOptionBinding
import com.ziyongbaodian.util.setupStatusBar
import com.ziyongbaodian.util.Themes
import com.ziyongbaodian.util.toast

/**
 * 模拟考试：从选中的题库随机抽卷（题型完整时按 单选 80 / 多选 10 / 判断 10，
 * 每题 1 分共 100 分；题型不全时用剩余题自动补足 100 道）。
 * 整卷在一张可滚动列表里作答，答题卡跳题，交卷后自动评分并把错题收进错题本。
 */
class MockExamActivity : BaseActivity() {

    private lateinit var binding: ActivityMockExamBinding
    private val paper = ArrayList<Question>()
    /** 每道题已选的原始选项下标 */
    private val picks = HashMap<Int, MutableSet<Int>>()
    private var submitted = false
    private var startAt = 0L
    private var timerRun = false
    /** 每道题的打乱结果缓存，来回滚动时顺序不会乱跳 */
    private val orderCache = HashMap<Long, List<Int>>()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var adapter: PaperAdapter

    private val timerTick = object : Runnable {
        override fun run() {
            if (!timerRun) return
            binding.tvTime.text = fmtTime((System.currentTimeMillis() - startAt) / 1000)
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupStatusBar()
        binding = ActivityMockExamBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnCard.setOnClickListener { showAnswerCard() }
        binding.btnSubmit.setOnClickListener { confirmSubmit() }
        adapter = PaperAdapter()
        binding.rvQuestions.layoutManager = LinearLayoutManager(this)
        binding.rvQuestions.adapter = adapter

        startAt = System.currentTimeMillis()
        timerRun = true
        handler.post(timerTick)
        pickBank()
    }

    override fun onDestroy() {
        MockExamSession.clear()
        timerRun = false
        handler.removeCallbacks(timerTick)
        super.onDestroy()
    }

    // ==================== 选库 / 抽卷 ====================

    private fun pickBank() {
        Thread {
            val tikus = Db.tikuList().filter { it.enabled && it.count > 0 }
            runOnUiThread {
                when {
                    tikus.isEmpty() -> MaterialAlertDialogBuilder(this)
                        .setTitle("模拟考试")
                        .setMessage("还没有可用题库，先导入一份吧")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("去导入") { _, _ ->
                            startActivity(Intent(this, ImportActivity::class.java))
                        }
                        .setOnDismissListener { if (Db.tikuList().none { it.enabled && it.count > 0 }) finish() }
                        .show()
                    tikus.size == 1 -> draw(tikus[0])
                    else -> MaterialAlertDialogBuilder(this)
                        .setTitle("选择题库")
                        .setItems(tikus.map { "${it.name}（${it.count} 道）" }.toTypedArray()) { _, w ->
                            draw(tikus[w])
                        }
                        .setNegativeButton("取消") { _, _ -> finish() }
                        .show()
                }
            }
        }.start()
    }

    /** 抽卷：单选 80 / 多选 10 / 判断 10，题型不全时从剩余题里补足 100 道 */
    private fun draw(tiku: Tiku) {
        Thread {
            val all = Db.questionsOf(tiku.id).shuffled()
            if (all.isEmpty()) {
                runOnUiThread { toast("这个题库没有题目"); finish() }
                return@Thread
            }
            val pickedIds = HashSet<Long>()
            fun take(key: String, n: Int): List<Question> {
                val out = all.filter { it.id !in pickedIds && it.typeKey() == key }.take(n)
                out.forEach { pickedIds.add(it.id) }
                return out
            }
            val singles = take(Question.TYPE_KEY_SINGLE, 80)
            val multis = take(Question.TYPE_KEY_MULTI, 10)
            val judges = take(Question.TYPE_KEY_JUDGE, 10)
            val short = 100 - singles.size - multis.size - judges.size
            val fill = if (short > 0) all.filter { it.id !in pickedIds }.take(short) else emptyList()
            fill.forEach { pickedIds.add(it.id) }

            val composed = singles + multis + judges + fill
            // 试卷直连：浮窗识别到题干后与内存试卷对号，答案与屏幕选项顺序全已知
            val displayOrders = composed.associate { it.id to displayOrder(it) }
            MockExamSession.setPaper(composed, displayOrders)
            val info = "单选 ${singles.size} · 多选 ${multis.size} · 判断 ${judges.size}" +
                (if (fill.isNotEmpty()) " · 补充 ${fill.size}" else "") +
                " · 每题 1 分，共 ${composed.size} 分"
            runOnUiThread {
                paper.clear()
                paper.addAll(composed)
                binding.tvPaperInfo.text = info
                updateAnsweredCount()
                adapter.notifyDataSetChanged()
            }
        }.start()
    }

    // ==================== 作答 ====================

    private fun pickedAt(i: Int): Set<Int> = picks[i] ?: emptySet()

    private fun isCorrectAt(i: Int): Boolean {
        val p = picks[i] ?: return false
        if (p.isEmpty()) return false
        return p == paper[i].answerIndexes.toSet()
    }

    private fun onPick(qi: Int, opt: Int) {
        if (submitted) return
        val q = paper[qi]
        val set = picks.getOrPut(qi) { LinkedHashSet() }
        if (q.isMultiple) {
            if (set.contains(opt)) set.remove(opt) else set.add(opt)
        } else {
            set.clear()
            set.add(opt)
        }
        adapter.notifyItemChanged(qi)
        updateAnsweredCount()
    }

    private fun updateAnsweredCount() {
        val n = paper.indices.count { (picks[it]?.size ?: 0) > 0 }
        binding.tvAnswered.text = "已答 $n / ${paper.size}"
    }

    // ==================== 答题卡 ====================

    private fun showAnswerCard() {
        if (paper.isEmpty()) return

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val cell = dp(29)
        var row: LinearLayout? = null
        paper.indices.forEach { i ->
            if (i % 10 == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                wrap.addView(row)
            }
            val tv = TextView(this).apply {
                text = (i + 1).toString()
                gravity = Gravity.CENTER
                textSize = 10.5f
                styleCell(i)
                setOnClickListener {
                    cardDialog?.dismiss()
                    (binding.rvQuestions.layoutManager as LinearLayoutManager)
                        .scrollToPositionWithOffset(i, dp(6))
                }
            }
            row!!.addView(tv, LinearLayout.LayoutParams(cell, cell).apply {
                setMargins(dp(1), dp(2), dp(1), dp(2))
            })
        }
        val unanswered = paper.indices.count { (picks[it]?.size ?: 0) == 0 }
        val note = TextView(this).apply {
            text = if (submitted) "绿 = 答对　红 = 答错/未答　点题号跳转"
            else "已答 ${paper.size - unanswered} · 未答 $unanswered　点题号跳转"
            textSize = 11f
            setTextColor(ContextCompat.getColor(this@MockExamActivity, R.color.text_hint))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        }
        wrap.addView(note)

        cardDialog = MaterialAlertDialogBuilder(this)
            .setTitle("答题卡 · 共 ${paper.size} 题")
            .setView(wrap)
            .setNegativeButton("关闭", null)
            .show()
    }

    private var cardDialog: android.app.Dialog? = null

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    private fun TextView.styleCell(i: Int) {
        val q = paper[i]
        val answered = (picks[i]?.size ?: 0) > 0
        when {
            submitted && isCorrectAt(i) -> {
                background = ContextCompat.getDrawable(context, R.drawable.bg_option_ok)
                setTextColor(ContextCompat.getColor(context, R.color.ok))
            }
            submitted -> {
                background = ContextCompat.getDrawable(context, R.drawable.bg_option_err)
                setTextColor(ContextCompat.getColor(context, R.color.err))
            }
            answered -> {
                background = ContextCompat.getDrawable(context, R.drawable.bg_search_go)
                setTextColor(Color.WHITE)
            }
            else -> {
                background = ContextCompat.getDrawable(context, R.drawable.bg_option)
                setTextColor(ContextCompat.getColor(context, R.color.text_sub))
            }
        }
    }

    // ==================== 交卷 ====================

    private fun confirmSubmit() {
        if (submitted || paper.isEmpty()) return
        val unanswered = paper.indices.count { (picks[it]?.size ?: 0) == 0 }
        val msg = if (unanswered > 0) "还有 $unanswered 道题未作答，未答按 0 分计。\n确定交卷吗？" else "确定交卷并评分吗？"
        MaterialAlertDialogBuilder(this)
            .setTitle("交卷")
            .setMessage(msg)
            .setNegativeButton("继续答题", null)
            .setPositiveButton("交卷") { _, _ -> doSubmit() }
            .show()
    }

    private fun doSubmit() {
        if (submitted) return
        submitted = true
        timerRun = false
        handler.removeCallbacks(timerTick)

        var right = 0
        var blank = 0
        val wrongIds = ArrayList<Long>()
        paper.forEachIndexed { i, q ->
            val answered = (picks[i]?.size ?: 0) > 0
            when {
                !answered -> blank++
                isCorrectAt(i) -> right++
                else -> wrongIds.add(q.id)
            }
        }
        if (wrongIds.isNotEmpty()) {
            Thread {
                wrongIds.forEach { Db.setWrong(it, true) }
                Bank.refreshQuestions()
            }.start()
        }
        adapter.notifyDataSetChanged()
        updateAnsweredCount()

        MaterialAlertDialogBuilder(this)
            .setTitle("考试结束")
            .setMessage(
                "得分：$right 分（满分 ${paper.size} 分）\n" +
                    "答对 $right · 答错 ${wrongIds.size} · 未答 $blank · 用时 ${binding.tvTime.text}\n\n" +
                    (if (wrongIds.isNotEmpty()) "错题已自动加入错题本，" else "") +
                    "试卷已进入复核模式，上下滑动查看对错与正确答案。"
            )
            .setPositiveButton("查看试卷", null)
            .setNegativeButton("退出") { _, _ -> finish() }
            .show()
    }

    private fun fmtTime(sec: Long): String {
        val s = sec % 60
        val m = sec / 60 % 60
        val h = sec / 3600
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    // ==================== 整卷 Adapter ====================

    private inner class PaperAdapter : RecyclerView.Adapter<PaperAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvIndex: TextView = v.findViewById(R.id.tv_qindex)
            val tvType: TextView = v.findViewById(R.id.tv_qtype)
            val tvState: TextView = v.findViewById(R.id.tv_qstate)
            val tvStem: TextView = v.findViewById(R.id.tv_qstem)
            val llOptions: LinearLayout = v.findViewById(R.id.ll_qoptions)
            val tvAns: TextView = v.findViewById(R.id.tv_qans)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_mock_question, parent, false))

        override fun getItemCount(): Int = paper.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val q = paper[pos]
            h.tvIndex.text = "第 ${pos + 1} 题"
            h.tvType.text = q.typeName()
            h.tvStem.text = q.q

            val picked = pickedAt(pos)
            val ansSet = q.answerIndexes.toSet()
            // 每道题的屏幕选项顺序：抽卷时随机排一次，来回滚动不重排；
            // 判断题的「正确/错误」不打乱。选项内容存原始下标，评分不受影响。
            val order = displayOrder(q)
            h.llOptions.removeAllViews()
            val inflater = LayoutInflater.from(this@MockExamActivity)
            for (i in order.indices) {
                val orig = order[i]
                val row = inflater.inflate(R.layout.item_option, h.llOptions, false)
                val ob = ItemOptionBinding.bind(row)
                ob.tvLetter.text = q.optionLabel(i)
                ob.tvContent.text = q.options[orig]
                if (submitted) {
                    // 复核模式：正确项绿 + 勾，错选项红 + 叉
                    val isAns = ansSet.contains(orig)
                    val isPicked = picked.contains(orig)
                    when {
                        isAns -> {
                            row.setBackgroundResource(R.drawable.bg_option_ok)
                            ob.tvLetter.setTextColor(ContextCompat.getColor(this@MockExamActivity, R.color.ok))
                            ob.ivMark.visibility = View.VISIBLE
                            ob.ivMark.setImageResource(R.drawable.ic_check)
                            ob.ivMark.imageTintList = android.content.res.ColorStateList.valueOf(
                                ContextCompat.getColor(this@MockExamActivity, R.color.ok)
                            )
                        }
                        isPicked -> {
                            row.setBackgroundResource(R.drawable.bg_option_err)
                            ob.tvLetter.setTextColor(ContextCompat.getColor(this@MockExamActivity, R.color.err))
                            ob.ivMark.visibility = View.VISIBLE
                            ob.ivMark.setImageResource(R.drawable.ic_close)
                            ob.ivMark.imageTintList = android.content.res.ColorStateList.valueOf(
                                ContextCompat.getColor(this@MockExamActivity, R.color.err)
                            )
                        }
                        else -> {
                            row.setBackgroundResource(R.drawable.bg_option)
                            ob.ivMark.visibility = View.GONE
                        }
                    }
                } else {
                    // 作答模式：已选高亮
                    if (picked.contains(orig)) {
                        row.setBackgroundResource(R.drawable.bg_option_ok)
                        ob.tvLetter.setTextColor(ContextCompat.getColor(this@MockExamActivity, R.color.ok))
                    } else {
                        row.setBackgroundResource(R.drawable.bg_option)
                        ob.tvLetter.setTextColor(Themes.primary(this@MockExamActivity))
                    }
                    ob.ivMark.visibility = View.GONE
                    row.setOnClickListener { onPick(pos, orig) }
                }
                h.llOptions.addView(row)
            }

            if (submitted) {
                h.tvState.text = when {
                    !answeredAt(pos) -> "未答"
                    isCorrectAt(pos) -> "答对"
                    else -> "答错"
                }
                h.tvState.setTextColor(
                    ContextCompat.getColor(
                        this@MockExamActivity,
                        when {
                            !answeredAt(pos) -> R.color.text_hint
                            isCorrectAt(pos) -> R.color.ok
                            else -> R.color.err
                        }
                    )
                )
                h.tvAns.visibility = View.VISIBLE
                // 正确答案的字母按屏幕顺序标；带上内容，乱序后照样能对照
                val ansDisp = order.withIndex().filter { ansSet.contains(it.value) }.map { it.index }
                val label = ansDisp.joinToString("") { ('A' + it).toString() }
                val content = ansDisp.mapNotNull { q.options.getOrNull(order[it]) }.joinToString("；")
                h.tvAns.text = "正确答案：$label" + if (content.isBlank()) "" else "　$content"
                h.tvAns.setTextColor(ContextCompat.getColor(this@MockExamActivity, R.color.ok))
            } else {
                h.tvState.text = if (picked.isEmpty()) "未答" else "已答"
                h.tvState.setTextColor(ContextCompat.getColor(this@MockExamActivity, R.color.text_hint))
                h.tvAns.visibility = View.GONE
            }
        }

        private fun answeredAt(i: Int): Boolean = (picks[i]?.size ?: 0) > 0
    }

    /** 屏幕上的选项顺序：下标是显示位置，值是原始选项下标。每题抽卷时随机一次并缓存 */
    private fun displayOrder(q: Question): List<Int> {
        val n = q.options.size
        if (n <= 1 || q.isJudge) return (0 until n).toList()
        val cached = orderCache[q.id]
        if (cached != null && cached.size == n) return cached
        return (0 until n).shuffled().also { orderCache[q.id] = it }
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, MockExamActivity::class.java))
        }
    }
}
