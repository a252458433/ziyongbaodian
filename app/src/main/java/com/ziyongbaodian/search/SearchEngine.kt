package com.ziyongbaodian.search

import com.ziyongbaodian.data.Question
import com.ziyongbaodian.data.SearchHit
import kotlin.math.log10
import kotlin.math.max

/**
 * 本地题库检索引擎。
 * 思路与原版一致：字符级倒排索引 + IDF/TF 打分 → 候选集 → 最长公共子串二次打分。
 */
class SearchEngine {

    private val postings = HashMap<String, MutableSet<Long>>()
    private val tf = HashMap<Long, Double>()
    private val fullText = HashMap<Long, String>()
    private val byId = HashMap<Long, Question>()
    /** 每道题的归一化题干（题干包含直连扫描用） */
    private val stemNorms = HashMap<Long, String>()

    @Volatile
    var size: Int = 0
        private set

    @Volatile
    var ready: Boolean = false
        private set

    fun build(questions: List<Question>) {
        ready = false
        postings.clear()
        tf.clear()
        fullText.clear()
        byId.clear()
        stemNorms.clear()
        size = 0

        for (q in questions) {
            val text = buildText(q)
            if (text.isBlank()) continue
            val tokens = Segmenter.cut(text)
            if (tokens.isEmpty()) continue
            tf[q.id] = 1.0 / tokens.size
            fullText[q.id] = text
            byId[q.id] = q
            stemNorms[q.id] = norm(stripMeta(q.q))
            for (t in tokens) {
                postings.getOrPut(t) { HashSet(4) }.add(q.id)
            }
            size++
        }
        ready = true
    }

    fun update(question: Question) {
        byId[question.id] = question
    }

    fun get(id: Long): Question? = byId[id]

    /** 用于 LCS 的全文：题干 + 选项 */
    fun buildText(q: Question): String {
        val sb = StringBuilder(norm(stripMeta(q.q)))
        for (o in q.options) {
            sb.append('\n').append(norm(o))
        }
        return sb.toString()
    }

    /**
     * 检索与索引共用的归一化：去掉空格与常见标点、统一小写。
     * 必须两侧对称处理，否则「1 KB」与「1KB」会在最长公共子串处被空格截断，
     * 导致几乎完全相同的题目只拿到很低的相似度。
     */
    fun norm(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text) {
            if (PUNCT.indexOf(c) >= 0) continue
            sb.append(if (c in 'A'..'Z') c + 32 else c)
        }
        return sb.toString()
    }

    private fun stripMeta(text: String): String {
        var t = text.replace(':', '：')
        val keys = arrayOf("来源：", "出题：", "推荐：")
        for (k in keys) {
            val i = t.indexOf(k)
            if (i > 0) t = t.substring(0, i)
        }
        return t
    }

    /** 检索 TopN，返回按置信度排序的结果 */
    fun search(query: String, topN: Int = 3, noOpts: Boolean = false): List<SearchHit> {
        if (!ready || size == 0) return emptyList()
        val clean = normQuery(query)
        if (clean.length < 2) return emptyList()
        // 题干覆盖率的 haystack：剔除选项行内容后单独归一化一份。
        // 浮窗场景下屏幕上的选项文字会喂假命中——题干滚出框只剩选项时，
        // 兄弟题的题干关键词（往往就写在选项里）把覆盖率顶过门槛造成错配。
        // 手动搜索（SearchActivity）保持 noOpts=false，行为不变。
        val cleanMatch = if (noOpts) normQueryNoOpts(query) else clean

        val scores = HashMap<Long, Double>()
        val n = size.toDouble()
        // 浮窗路径（noOpts）粗排两处关键调整：
        // 1. 用剔除选项后的文本做倒排计分——选项行的字会把「跟题干无关、
        //    但共享常用字」的短题刷进候选，把真正的对题挤出名额；
        // 2. 去掉 tf（1/题目token数）权重——题目越长权重越低，
        //    长题干题（恰恰是浮窗最容易识别不全的）会被短题集体挤出候选。
        // 手动搜索（SearchActivity）保持 noOpts=false，沿用原 IDF/TF 行为。
        val coarseText = if (noOpts) cleanMatch else clean
        for (seg in Segmenter.cut(coarseText)) {
            val set = postings[seg] ?: continue
            if (set.isEmpty()) continue
            val idf = if (n == set.size.toDouble()) 0.0 else log10(n / (set.size + 1.0))
            if (idf <= 0.0) continue
            for (id in set) {
                val w = if (noOpts) 1.0 else (tf[id] ?: 1.0)
                scores[id] = (scores[id] ?: 0.0) + w * idf
            }
        }
        if (scores.isEmpty()) return emptyList()

        // 粗排：取分数最高的候选，交给精排。题库上千题后 12 个候选容易把
        // 「题干整体匹配」的对题挤出去，放宽到 32（精排针很便宜，见下）。
        val candidates = scores.entries
            .sortedByDescending { it.value }
            .take(max(topN * 8, 32))
            .map { it.key }

        val hits = ArrayList<SearchHit>(candidates.size)
        for (id in candidates) {
            val q = byId[id] ?: continue
            // 精排用「题干覆盖率」而不是旧版的单一最长公共子串：
            // 旧算法下两道共享开头几字的题（如「患者大面积烧伤合并休克…」），
            // 干扰题靠一段长前缀就能压过题干整体匹配的对题。
            // 现在以题干为针、屏幕文本为 haystack，迭代提取多段公共子串，
            // 累计覆盖的字数 / 题干总字数 = coverage。针只有几十字，
            // DP 开销远小于旧版的整屏 × 题库全文。
            val stem = norm(stripMeta(q.q))
            if (stem.isEmpty()) continue
            if (cleanMatch.isEmpty()) continue
            val m = coverScore(stem, cleanMatch)
            hits.add(SearchHit(q, m.covered.toDouble(), m.longest, m.covered.toDouble() / stem.length))
        }
        android.util.Log.d(
            "ScreenSearch",
            "search: clean=${clean.length} cleanMatch=${cleanMatch.length} cand=${candidates.size} hits=${hits.size} " +
                "kept=" + cleanMatch.take(80)
        )
        return hits.sortedWith(
            compareByDescending<SearchHit> { it.ratio }
                .thenByDescending { it.lcsLen }
                .thenByDescending { it.score }
        ).take(topN)
    }

    /**
     * 指定题目池内按「题干完整出现在查询文本里」直连匹配（模拟考试试卷用）。
     * 试卷题目、答案、屏幕顺序全部已知，只要识别到题干就能锁定题目，
     * 不依赖框到多少选项，也不受兄弟题共享前缀干扰。
     */
    fun bestFromPool(query: String, pool: List<Question>): SearchHit? {
        if (pool.isEmpty()) return null
        val clean = normQuery(query)
        if (clean.length < 6) return null
        for (q in pool) {
            val stem = norm(stripMeta(q.q))
            if (stem.length >= 6 && clean.contains(stem)) {
                return SearchHit(q, 0.0, stem.length, 1.0)
            }
        }
        return null
    }

    /** 题库选项里有几个还没出现在识别文本里（判断是否需要向下补采选项） */
    fun missingOptions(q: Question, query: String): Int {
        val clean = normQuery(query)
        return q.options.count {
            val n = norm(it)
            n.isNotEmpty() && !clean.contains(n)
        }
    }

    /** 浮窗用：命中一道最可信的题 */
    fun best(query: String): SearchHit? {
        // ① 直连：题干完整包含在「剔除选项行」的识别文本里 → 精确命中。
        // 全库扫一遍归一化题干（缓存在 stemNorms），3701 题也只是几十万次
        // 字符比较，毫秒级；彻底消除倒排粗排对长题干题的召回损失。
        // 多个题干都被包含（嵌套/前缀题）时按「题干长度 + 选项命中数」决胜：
        // 真实题的选项就在屏幕上，嵌套干扰题的选项对不上。
        val cleanMatch = normQueryNoOpts(query)
        val clean = normQuery(query)
        if (cleanMatch.length >= 6) {
            var pick: SearchHit? = null
            var pickScore = -1
            for ((id, stem) in stemNorms) {
                if (stem.length < 6 || !cleanMatch.contains(stem)) continue
                val q = byId[id] ?: continue
                val optHit = q.options.count { opt -> clean.contains(norm(opt)) }
                val score = stem.length * 2 + optHit * 3
                if (score > pickScore) {
                    pick = SearchHit(q, stem.length.toDouble(), stem.length, 1.0)
                    pickScore = score
                }
            }
            if (pick != null) return pick
        }

        // ② 模糊路径：题干没被完整识别（缺字 / 换行拆断 / 同义改写）时，
        // 倒排粗排 + 覆盖率精排兜底
        val list = search(query, 8, noOpts = true)
        android.util.Log.d(
            "ScreenSearch",
            "best: list=${list.size} " + list.take(3).joinToString("; ") { "id=${it.question.id} cov=%.2f".format(it.ratio) }
        )
        if (list.isEmpty()) return null
        // 短题干兜底：题干完整出现在屏幕文本里就认。
        // 例：「每块椎骨均具有」只有 7 个字，而 App 打乱选项后 LCS 最长也就是这 7 个字，
        // 永远到不了普通门槛，会被误判成「未匹配到」。
        stemMatched(clean, list)?.let { return it }

        // 选项决胜：屏幕上能看到的选项文字是强信号——真实题的选项一定出现在
        // 屏幕里（哪怕顺序被打乱），共享前缀的干扰题选项完全不同。
        // 只在 coverage 接近的候选之间比，避免长尾噪声翻盘。
        val optHits = HashMap<SearchHit, Int>()
        for (h in list) {
            optHits[h] = h.question.options.count { clean.contains(norm(it)) }
        }
        val top = list[0]
        var pick = top
        var pickOpt = optHits[top] ?: 0
        for (h in list.drop(1)) {
            if (top.ratio - h.ratio > 0.12) break
            val oh = optHits[h] ?: 0
            // coverage 差距小的时候，选项命中数多者优先；再多才回到原排序
            if (oh > pickOpt + 1 || (oh == pickOpt + 1 && h.ratio > top.ratio - 0.04)) {
                pick = h
                pickOpt = oh
            }
        }

        // 门槛（按题干覆盖率，替代旧版 lcsLen ≥ 8 的一刀切）：
        // - coverage ≥ 0.62：题干大部分出现在屏幕上，直接认
        // - 0.45 ≤ coverage < 0.62：需要最长片段 ≥ 12 且屏幕上至少见到 1 个选项，
        //   防止纯前缀蹭分
        // - 极短题干（<6 字）容易到处蹭中，必须有选项命中兜底
        val stemLen = norm(stripMeta(pick.question.q)).length
        if (pick.ratio >= 0.62) {
            if (stemLen < 6 && (optHits[pick] ?: 0) == 0) return null
            return pick
        }
        if (pick.ratio >= 0.45 && pick.lcsLen >= 12 && (optHits[pick] ?: 0) >= 1) return pick
        return null
    }

    /**
     * 题干完整命中的兜底匹配：屏幕文本里必须原样包含题库题干（归一化后），
     * 多个候选时按「题干长度 + 选项文字命中数」排优先级。
     * 题干太短（<6 字）且一个选项文字都没对上时宁可不出结果，避免张冠李戴。
     */
    private fun stemMatched(clean: String, list: List<SearchHit>): SearchHit? {
        var pick: SearchHit? = null
        var pickScore = -1
        var pickStemLen = 0
        var pickOptHit = 0
        for (h in list) {
            val stem = norm(stripMeta(h.question.q))
            if (stem.length < 5 || !clean.contains(stem)) continue
            val optHit = h.question.options.count { clean.contains(norm(it)) }
            val score = stem.length * 2 + optHit * 3
            if (score > pickScore) {
                pick = h
                pickScore = score
                pickStemLen = stem.length
                pickOptHit = optHit
            }
        }
        if (pick == null) return null
        if (pickStemLen < 6 && pickOptHit == 0) return null
        return pick
    }

    /**
     * 查询文本归一化：先把独立成行的选项标记（屏幕上「A」「B」单独一个节点）丢掉，
     * 否则这些字母会插进相邻选项之间，把最长公共子串切断。
     * 只影响匹配，ScreenOptions 解析屏幕选项时仍用原始文本。
     */
    private fun normQuery(text: String): String {
        val sb = StringBuilder(text.length)
        for (line in text.split('\n')) {
            val t = line.trim()
            if (t.length == 1 && t[0] in 'A'..'Z') continue
            sb.append(t)
        }
        return norm(sb.toString())
    }

    /** 选项行标记：「A.」「B、」「C：」等，字母后紧跟分隔符才算，避免误杀「B超…」开头的题干 */
    private val OPT_LINE = Regex("^[A-Ha-h](?=[.．、,，:：)）\\]]|\\s|\u3000|$)")

    /**
     * 剔除选项行后的归一化文本（题干匹配专用）。
     * 屏幕上「A. 经批准开展…」这类行是选项，不是题干证据；留着它们会让
     * 兄弟题的题干关键词（往往就写在别的题的选项里）在「题干滚出框、
     * 只剩选项」的场景下凑出假覆盖率，造成错配。
     * 选项内容仍保留在 [normQuery] 的完整文本里，供选项命中/乱序换算使用。
     */
    private fun normQueryNoOpts(text: String): String {
        val sb = StringBuilder(text.length)
        for (line in text.split('\n')) {
            val t = line.trim()
            if (t.isEmpty()) continue
            if (t.length == 1 && t[0] in 'A'..'Z') continue
            if (OPT_LINE.containsMatchIn(t)) continue
            sb.append(t)
        }
        return norm(sb.toString())
    }

    fun lcsString(a: String, b: String): String {
        val (len, ai, _) = lcsPos(a, b)
        if (len == 0) return ""
        return a.substring(ai - len, ai)
    }

    private data class LcsMatch(val len: Int, val aEnd: Int, val bEnd: Int)

    /** 最长公共子串：返回长度与两个串中的结束下标（含）。 */
    private fun lcsPos(aIn: String, bIn: String): LcsMatch {
        if (aIn.isEmpty() || bIn.isEmpty()) return LcsMatch(0, 0, 0)
        // 超长文本截断，避免内存与耗时过大
        val aa = if (aIn.length > 1200) aIn.substring(0, 1200) else aIn
        val bb = if (bIn.length > 1200) bIn.substring(0, 1200) else bIn
        val dp = Array(aa.length + 1) { IntArray(bb.length + 1) }
        var maxLen = 0
        var endI = 0
        var endJ = 0
        for (i in 1..aa.length) {
            val ai = aa[i - 1]
            val row = dp[i]
            val prev = dp[i - 1]
            for (j in 1..bb.length) {
                if (ai == bb[j - 1]) {
                    val v = prev[j - 1] + 1
                    row[j] = v
                    if (v > maxLen) {
                        maxLen = v
                        endI = i
                        endJ = j
                    }
                }
            }
        }
        return LcsMatch(maxLen, endI, endJ)
    }

    private class CoverMatch(val covered: Int, val longest: Int)

    /**
     * 迭代提取公共子串并累计覆盖长度：命中一段后把该段从两边剔除，再找下一段。
     * 解决单一 LCS 的缺陷——「题干整体 90% 匹配但被打散」的得分远低于
     * 「共享 15 字前缀」的干扰题。最多提取 [rounds] 段。
     */
    private fun coverScore(needleIn: String, hayIn: String, rounds: Int = 3): CoverMatch {
        var needle = needleIn
        var hay = hayIn
        var covered = 0
        var longest = 0
        var guard = 0
        while (guard++ < rounds && needle.isNotEmpty() && hay.isNotEmpty()) {
            val m = lcsPos(needle, hay)
            if (m.len == 0) break
            covered += m.len
            if (m.len > longest) longest = m.len
            needle = needle.removeRange(m.aEnd - m.len, m.aEnd)
            hay = hay.removeRange(m.bEnd - m.len, m.bEnd)
        }
        return CoverMatch(covered, longest)
    }

    private companion object {
        /** 归一化时丢弃的字符：空白 + 中英文常见标点 */
        const val PUNCT = " \t\r\n\u3000，,。.、；;：:？?！!\"“”'‘’（）()【】[]《》〈〉…—~～·|/\\-_+*#@&%^$="
    }
}
