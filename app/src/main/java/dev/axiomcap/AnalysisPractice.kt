package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal enum class ShopLesson(
    val tab: AnalysisTab, val tool: String, val question: String, val hint: String, val answer: String,
) {
    ORDERS(AnalysisTab.SITES, "接口画像", "三次查询，查了几笔订单？",
        "打开 /v2/orders/{id}，点「记录 3」看原始路径。返回后在「筛选接口」里关闭「合并动态路径」，再数一次。",
        "共两笔。8721 查了两次，状态从 created 变为 paid。8722 只查了一次。{id} 把不同订单的查询归到同一个接口。"),
    ORDER_ID(AnalysisTab.DATA, "字段追踪", "订单号还出现在哪里？",
        "点 orderId，选 8721。先看同名字段，再关闭「仅看同名字段」。点一条「接收」记录，看看推送里的订单状态。",
        "HTTP、gRPC 和 WebSocket 中有 5 处 orderId。再算上两条请求路径里的 8721，一共 7 处，仍是 5 条记录。"),
    LINES(AnalysisTab.DATA, "字段索引", "组合里有几种商品？",
        "点 lines[].sku，切换上方的商品编号。分别点开响应和请求，看看每个编号是怎样从组合详情进入购物篮的。",
        "两种。P-10 是白桃，T-14 是乌龙茶。每种都在详情响应和购物篮请求里各出现一次。[] 汇总了数组里不同位置的元素。"),
    COUPON(AnalysisTab.DATA, "值追踪", "同一张券用了几个字段名？",
        "点「值追踪」里的 SAVE8，按顺序查看可用券列表、用券表单和购物篮。留意每行显示的字段名和来源。",
        "三个。可用券列表的 offers[].ref、用券表单的 voucher、购物篮响应的 applied[].code 都保存了 SAVE8。字段改名后仍能按值查找。"),
    APPLY(AnalysisTab.COMPARE, "报文对比", "两次都返回 200，哪张券生效了？",
        "对比两次 /v1/apply 的「响应正文」，看 code、minSpend 和 payable。再切到「请求」查看两次提交的 voucher。",
        "SAVE8 生效了。原价 34 元，没达到 SAVE15 的 50 元门槛，业务码为 1203。换券后业务码变为 0，应付降到 26 元。"),
    SHIPPING(AnalysisTab.COMPARE, "操作对比", "换成次日达，为什么贵了 6 元？",
        "在「普通配送」和「改为次日达」中找到 /v2/checkout/quote，核对运费和应付金额。向下看 B 多了哪些请求。",
        "优惠仍是 8 元。shippingFee 从 0 变为 6，payable 从 26 变为 32。B 还多了查询配送时段和确认结算两条请求。"),
    REFUND(AnalysisTab.OPERATIONS, "操作顺序", "退款成功，推送和查询谁先知道？",
        "看「查看退款进度」里的三条记录，按顺序找第一个 stage = refunded。点开它，再回到上一个操作看看连接何时建立。",
        "WebSocket 的第 3 条消息先到。前一次查询仍是 reviewing，后一次查询才变为 refunded。同一条连接的消息按各自的时间归入不同操作。"),
    SESSIONS(AnalysisTab.COMPARE, "会话对比", "完整购物流程多了哪些接口？",
        "以精简版商城 HAR 为 A，当前示例为 B。先看新增接口，再到「已有接口的变化」打开 /v2/cart/preview，核对两边的样本。",
        "接口从 3 个增至 20 个，新增 17 个，涵盖订单、优惠、配送和退款。购物车预览还多了一次把数量从 2 改为 1 的尝试。"),
    ;

    // Record and marker IDs are assigned at import. Resolve them from this
    // session's chronological index, never from the bundled file's IDs.
    fun start(view: AnalysisView, index: AnalysisIndex, actions: List<OperationWindow>, current: String, baseline: String?): Boolean {
        fun marker(label: String) = actions.singleOrNull { it.moment.label == label }?.moment?.id
        when (this) {
            ORDERS -> {
                view.protocol = ""
                view.search = "/v2/orders/"
            }
            ORDER_ID, LINES -> {
                view.byValue = false
                view.fieldSearch = if (this == ORDER_ID) "orderId" else "lines[].sku"
            }
            COUPON -> {
                view.byValue = true
                view.valueSearch = "SAVE8"
            }
            APPLY -> {
                val pair = index.records.filter { it.path == "/v1/apply" }
                if (pair.size != 2) return false
                view.records = pair.first().id to pair.last().id
                view.compareMode = 0
            }
            SHIPPING -> {
                val a = marker("普通配送") ?: return false
                val b = marker("改为次日达") ?: return false
                view.operations = a to b
                view.compareMode = 1
            }
            REFUND -> view.operation = marker("查看退款进度") ?: return false
            SESSIONS -> {
                view.sessions = (baseline ?: return false) to current
                view.compareMode = 2
            }
        }
        view.trace = null
        view.route = null
        view.visiting = null
        view.merge = true
        view.lesson = this
        view.lessonRun++
        return true
    }
}

@Composable
internal fun ShopPractice(
    app: CapApp, view: AnalysisView, index: AnalysisIndex?, actions: List<OperationWindow>,
    catalog: Boolean, closeCatalog: () -> Unit, select: (AnalysisTab) -> Unit,
) {
    var detail by rememberSaveable { mutableStateOf<ShopLesson?>(null) }
    val lessons = ShopLesson.entries
    val active = view.lesson
    if (active != null) {
        HLine(Modifier.fillMaxWidth().background(Wash).padding(start = 16.dp, end = 4.dp), 2) {
            HLine(Modifier.weight(1f).clickable { detail = active }.heightIn(min = 46.dp), 8) {
                Label("${active.ordinal + 1}/${lessons.size}", size = 12, color = Active, bold = true)
                Label(active.question, Modifier.weight(1f), 13, Body)
                Label("提示", size = 13, color = Active, bold = true)
            }
            TinyButton(Glyph.X, "退出练习", Muted, box = 44, size = 17) { view.lesson = null }
        }
    }
    if (catalog) Sheet("商城分析练习", closeCatalog) {
        Note("任选一题。开始后会定位到相关记录，点题目可看提示和答案。")
        GroupCard {
            for (lesson in lessons) {
                if (lesson.ordinal > 0) DividerLine()
                HLine(Modifier.fillMaxWidth().clickable {
                    closeCatalog()
                    detail = lesson
                }.heightIn(min = 56.dp).padding(horizontal = 13.dp, vertical = 9.dp), 8) {
                    Label((lesson.ordinal + 1).toString(), size = 13, color = Muted, mono = true)
                    Label(lesson.question, Modifier.weight(1f), 14, if (lesson == active) Active else Ink, bold = true)
                    Tag(lesson.tool, if (lesson == active) Tone.BLUE else Tone.NEUTRAL)
                    IconLine(Glyph.ChevronRight, Faint, 15)
                }
            }
        }
    }
    val lesson = detail ?: return
    key(lesson) {
        val current = app.viewedSession
        val scope = rememberCoroutineScope()
        val baseline = if (lesson == ShopLesson.SESSIONS) app.sessions().firstOrNull {
            it.sample == SessionFormat.HAR.sample && it.saved?.status?.closing != true
        }?.id else null
        var reveal by rememberSaveable { mutableStateOf(false) }
        var issue by remember { mutableStateOf("") }
        fun start(har: String?) {
            if (index != null && lesson.start(view, index, actions, current, har)) {
                detail = null
                select(lesson.tab)
            } else issue = "示例记录或时间标记不完整。请从「历史」重新打开商城示例。"
        }
        val next = lessons.getOrNull(lesson.ordinal + 1)
        val needsImport = lesson == ShopLesson.SESSIONS && baseline == null
        Sheet("练习 ${lesson.ordinal + 1} / ${lessons.size}", { detail = null },
            headerAction = { Tag(lesson.tool, Tone.BLUE) },
            footer = {
                if (issue.isNotEmpty()) Note(issue, true)
                if (needsImport) PracticeBaseline(app, index != null) { if (scope.isActive) start(it) }
                else Footer(if (lesson == active) "重新定位" else "去分析",
                    if (!reveal) "查看答案" else if (next != null) "下一题" else "结束练习",
                    {
                        if (!reveal) reveal = true
                        else {
                            detail = next
                            if (next == null) view.lesson = null
                        }
                    }, enabled = index != null) { start(baseline) }
            }) {
            Label(lesson.question, Modifier.gutter().padding(vertical = 8.dp), 18, bold = true)
            Label(lesson.hint, Modifier.gutter(), 15, Body)
            if (reveal) Notice(lesson.answer, Tone.GREEN, Glyph.CircleCheck)
            if (needsImport) {
                Note("对比需要另一份内置示例 shop.har。确认后会单独保存到「历史」，下次练习直接复用。")
                if (!reveal) Box(Modifier.gutter()) { Link("查看答案", Active) { reveal = true } }
            }
        }
    }
}

@Composable
private fun PracticeBaseline(app: CapApp, ready: Boolean, compare: (String) -> Unit) {
    var preview by remember { mutableStateOf<Json?>(null) }
    var issue by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        issue = ""
        try {
            preview = withContext(Dispatchers.IO) { app.readSessionFile(SessionFormat.HAR, null) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { issue = "无法预览内置 HAR。" }
    }
    val report = preview
    if (issue.isNotEmpty()) Note(issue, true)
    if (report == null) {
        Footer(if (issue.isEmpty()) "正在预览…" else "重新预览", enabled = issue.isNotEmpty()) { attempt++ }
        return
    }
    EvictionWarning(report)
    Footer(if (busy) "正在导入…" else "导入 ${report.optInt("Count")} 条并对比", enabled = ready && !busy) {
        if (busy) return@Footer
        busy = true
        app.work {
            try {
                val result = withContext(Dispatchers.IO) { app.readSessionFile(SessionFormat.HAR, null, report) }
                app.refresh()
                compare(result.getString("Session"))
            } catch (e: Exception) {
                preview = null
                issue = mutationMessage(e.message ?: "导入失败，请重新预览")
            } finally {
                busy = false
            }
        }
    }
}
