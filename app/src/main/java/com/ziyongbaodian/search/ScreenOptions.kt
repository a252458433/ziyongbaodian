package com.ziyongbaodian.search

/**
 * 从无障碍读到的屏幕文字里解析出「屏幕上真实显示的选项」。
 *
 * 有些 App（如某些刷题/考试 App）每次进入题目都会打乱选项顺序，
 * 题库里记的「答案是 B」到屏幕上可能已经变成 C。
 * 这里把屏幕上的 A/B/C/D 与内容抓出来，浮窗再用答案内容反查屏幕上的字母。
 */
object ScreenOptions {

    data class Opt(val label: Char, val text: String)

    private const val LABELS = "ABCDEFGH"

    /** 选项标记：字母前面不能紧挨着别的字母或数字 */
    private val MARKER = Regex("(?<![A-Za-z0-9])([A-H])(?=[、.．,，:：)）\\]]|\\s|$)")

    /** 去掉标记后面的分隔符与空白 */
    private val LEAD = Regex("^[\\s、.．,，:：)）\\]]+")

    fun parse(raw: String): List<Opt> {
        if (raw.isBlank()) return emptyList()
        val merged = mergeLetterLines(raw)
        val marks = MARKER.findAll(merged).toList()
        // 判断题常见形态：选项没有 A/B 字母，只是独立成行的「对」「错」
        // （或「正确」「错误」「√」「×」）。按屏幕出现顺序映射成 A/B 两项，
        // 配合 canon() 与题库的「正确/错误」等价比对。
        if (marks.isEmpty()) {
            val judge = ArrayList<Opt>()
            for (line in merged.split('\n')) {
                val t = line.trim()
                when (t) {
                    "对", "正确", "√", "是" -> if (judge.none { it.label == 'A' }) judge.add(Opt('A', t))
                    "错", "错误", "×", "否" -> if (judge.none { it.label == 'B' }) judge.add(Opt('B', t))
                }
            }
            if (judge.size == 2) return judge.sortedBy { it.label }
        }
        val out = ArrayList<Opt>()
        var expect = 0
        for (m in marks) {
            if (expect >= LABELS.length) break
            val label = m.groupValues[1][0]
            if (label != LABELS[expect]) continue
            val nextLabel = if (expect + 1 < LABELS.length) LABELS[expect + 1] else null
            // 先按下一个字母标记截断；找不到时（当前已是最后一个实际选项）
            // 截到本行末尾，避免吞掉选项后面的无关行（题库编号/页脚等）
            var end = -1
            if (nextLabel != null) {
                for (m2 in marks) {
                    if (m2.range.first <= m.range.first) continue
                    if (m2.groupValues[1][0] == nextLabel) {
                        end = m2.range.first
                        break
                    }
                }
            }
            if (end < 0) {
                val nl = merged.indexOf('\n', m.range.last + 1)
                end = if (nl >= 0) nl else merged.length
            }
            val text = LEAD.replace(merged.substring(m.range.last + 1, end), "").trim()
            out.add(Opt(label, text))
            expect++
        }
        return out
    }

    /**
     * 有些 App（包括本应用的试卷页）把选项的「字母」和「内容」放在两个独立节点里，
     * 读出来是两行：「A」「肱骨头大，关节盂浅」。先把单字母行与紧随其后的内容行
     * 拼成一行再解析，否则这些 App 的屏幕选项配不上对，答案换算会失效退回题库字母。
     */
    private fun mergeLetterLines(raw: String): String {
        val out = StringBuilder(raw.length)
        var pending: Char? = null
        for (line in raw.split('\n')) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val letterOnly = t.length <= 2 && t[0] in 'A'..'H' &&
                (t.length == 1 || "．.、,，:：)）]".contains(t[1]))
            if (letterOnly) {
                // 连续两个字母行：前一个字母按原样落盘（没有内容就维持旧行为）
                if (pending != null) out.append(pending).append('\n')
                pending = t[0]
                continue
            }
            if (pending != null) {
                out.append(pending).append('　').append(t).append('\n')
                pending = null
            } else {
                out.append(t).append('\n')
            }
        }
        if (pending != null) out.append(pending).append('\n')
        return out.toString()
    }

    /** 判断题同义归一化：不同 App 用「对/错」「正确/错误」「√/×」表示同一选项 */
    fun canon(s: String): String = when (norm(s)) {
        "对", "正确", "√", "是" -> "正确"
        "错", "错误", "×", "否" -> "错误"
        else -> norm(s)
    }

    /** 比较用的归一化：去掉空白与常见标点，忽略大小写 */
    fun norm(s: String): String = s.lowercase()
        .replace(Regex("[\\s\\u3000]"), "")
        .replace(Regex("[，,。.、；;：:（）()\\[\\]【】\"'“”‘’!！?？·…—\\-]"), "")
}
