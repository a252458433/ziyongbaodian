package com.ziyongbaodian.data

/**
 * 模拟考试进行中的试卷直连：无障碍浮窗识别到题干后优先和内存里的试卷对号，
 * 题目、答案、屏幕选项顺序全部已知，不依赖框到多少选项。
 * 进入考试时 [MockExamActivity] 写入，退出时清空。
 */
object MockExamSession {

    @Volatile
    var paper: List<Question> = emptyList()
        private set

    /** 题目 id → 屏幕选项顺序（下标=显示位置，值=题库选项下标），与考试界面完全一致 */
    private val orders = HashMap<Long, List<Int>>()

    val active: Boolean get() = paper.isNotEmpty()

    fun setPaper(list: List<Question>, displayOrders: Map<Long, List<Int>>) {
        paper = list
        synchronized(orders) {
            orders.clear()
            orders.putAll(displayOrders)
        }
    }

    fun orderFor(qid: Long): List<Int>? = synchronized(orders) { orders[qid] }

    fun clear() {
        paper = emptyList()
        synchronized(orders) { orders.clear() }
    }
}
