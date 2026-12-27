package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

internal enum class PracticeQuestion(
    val tool: String, val question: String, val hint: String, val answer: String,
    val sample: SessionSample = SessionSample.SHOP,
) {
    ORDERS("接口画像", "三次查询，查了几笔订单？",
        "在「接口」搜索 orders，打开 /v2/orders/{id}，点「记录 3」看原始路径。返回后在「筛选接口」里关闭「合并动态路径」，再数一次。",
        "共两笔。8721 查了两次，状态从 created 变为 paid。8722 只查了一次。{id} 把不同订单的查询归到同一个接口。"),
    ORDER_ID("字段追踪", "订单号 8721 还出现在哪里？",
        "在「数据」搜索 orderId，点开后选 8721。先看同名字段，再关闭「仅看同名字段」。点一条「接收」记录，看看推送里的订单状态。",
        "HTTP、gRPC 和 WebSocket 中有 5 处 orderId。再算上两条请求路径里的 8721，一共 7 处，仍是 5 条记录。"),
    LINES("字段索引", "组合里有几种商品？",
        "在「数据」搜索并点开 lines[].sku，切换上方的商品编号。分别点开响应和请求，看看每个编号是怎样从组合详情进入购物篮的。",
        "两种。P-10 是白桃，T-14 是乌龙茶。每种都在详情响应和购物篮请求里各出现一次。[] 汇总了数组里不同位置的元素。"),
    COUPON("值追踪", "券码 SAVE8 用了几个字段名？",
        "在「数据」切换到「值追踪」，搜索并点开 SAVE8，按顺序查看可用券列表、用券表单和购物篮。留意每行显示的字段名和来源。",
        "三个。可用券列表的 offers[].ref、用券表单的 voucher、购物篮响应的 applied[].code 都保存了 SAVE8。字段改名后仍能按值查找。"),
    APPLY("报文对比", "两次都返回 200，哪张券生效了？",
        "在「对比 → 报文对比」里分别点 A 和 B，选择两次 /v1/apply。对照「响应正文」，看 code、minSpend 和 payable。再切到「请求」查看两次提交的 voucher。",
        "SAVE8 生效了。原价 34 元，没达到 SAVE15 的 50 元门槛，业务码为 1203。换券后业务码变为 0，应付降到 26 元。"),
    SHIPPING("操作对比", "换成次日达，为什么贵了 6 元？",
        "在「对比 → 操作对比」选择「普通配送」和「改为次日达」，找到 /v2/checkout/quote，核对运费和应付金额。向下看 B 多了哪些请求。",
        "优惠仍是 8 元。shippingFee 从 0 变为 6，payable 从 26 变为 32。B 还多了查询配送时段和确认结算两条请求。"),
    REFUND("操作顺序", "退款成功，推送和查询谁先知道？",
        "在「操作」切到「查看退款进度」，查看三条记录，按顺序找第一个 stage = refunded。点开它，再回到上一个操作看看连接何时建立。",
        "WebSocket 的第 3 条消息先到。前一次查询仍是 reviewing，后一次查询才变为 refunded。同一条连接的消息按各自的时间归入不同操作。"),
    SESSIONS("会话对比", "完整购物流程多了哪些接口？",
        "在「对比 → 会话对比」里，选「商城库存与重试」为 A，「商城练习」为 B。先看新增接口，再到「已有接口的变化」打开 /v2/cart/preview，核对两边的样本。",
        "接口从 3 个增至 20 个，新增 17 个，涵盖订单、优惠、配送和退款。购物车预览还多了一次把数量从 2 改为 1 的尝试。"),
    RETRY("接口画像", "哪次商品查询失败了？重试成功了吗？",
        "打开 /v2/items 的记录，比较两次 page=2 的响应状态。点开记录可以查看耗时。",
        "第 2 页第一次请求耗时 910 ms，返回 503。重试耗时 254 ms，返回 200。", SessionSample.STOCK),
    UPDATES("消息历史", "库存订阅连接收发了几条消息？",
        "在「接口」筛选 WebSocket，打开 /updates。区分客户端发送和服务端返回的消息。",
        "共两条消息，客户端发出一条订阅请求，服务端返回一条库存消息。", SessionSample.NETLAB),
}

@Composable
internal fun PracticeLoading(nav: WorkspaceNavigator) {
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(failed) {
        if (!failed) try {
            PracticeSessions.load(nav)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    Column(Modifier.fillMaxSize().background(Paper)) {
        AppBar("分析", nav::back)
        if (failed) Notice("无法载入练习记录，点击重试", Tone.GOLD) { failed = false }
        else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
internal fun QuestionLink(nav: WorkspaceNavigator, compact: Boolean = false) {
    if (nav.practicing) Link("题目", Active, if (compact) null else Glyph.BookOpen) {
        nav.push(WorkspacePage.QUESTIONS)
    }
}

// Questions are a reference sheet. Opening one never changes the analysis
// tab, search, route, scroll position or either side of a comparison.
@Composable
internal fun PracticeQuestions(visit: PracticeSessions, close: () -> Unit) {
    val questions = PracticeQuestion.entries.filter { it.sample == visit.sample }
    val selected = visit.question ?: questions.singleOrNull()
    if (selected == null) {
        Sheet("练习题目", close) {
            GroupCard {
                questions.forEachIndexed { index, item ->
                    if (index > 0) DividerLine()
                    HLine(Modifier.fillMaxWidth().clickable { visit.question = item }
                        .heightIn(min = 54.dp).padding(horizontal = 13.dp, vertical = 9.dp), 8) {
                        Label((index + 1).toString(), size = 13, color = Muted, mono = true)
                        Label(item.question, Modifier.weight(1f), 14, bold = true)
                        Tag(item.tool)
                        IconLine(Glyph.ChevronRight, Faint, 15)
                    }
                }
            }
        }
        return
    }
    key(selected) {
        var hint by rememberSaveable { mutableStateOf(false) }
        var answer by rememberSaveable { mutableStateOf(false) }
        Sheet("练习题目", close, headerAction = {
            if (questions.size > 1) Link("全部题目", Active) { visit.question = null }
        }, footer = {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stack = maxWidth / LocalDensity.current.fontScale < 270.dp
                val controls: @Composable () -> Unit = {
                    Link(if (hint) "收起提示" else "提示", Active) { hint = !hint }
                    Link(if (answer) "收起答案" else "查看答案", Body) { answer = !answer }
                }
                FooterRow {
                    if (stack) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        HLine { controls() }
                        Act("继续分析", Modifier.fillMaxWidth(), height = 42, size = 14, click = close)
                    } else {
                        controls()
                        Act("继续分析", Modifier.weight(1f), height = 42, size = 14, click = close)
                    }
                }
            }
        }) {
            Box(Modifier.gutter()) { Tag(selected.tool) }
            Label(selected.question, Modifier.gutter().padding(vertical = 10.dp), 17, bold = true)
            if (hint) Label(selected.hint, Modifier.gutter(), 15, Body)
            if (answer) Notice(selected.answer, Tone.GREEN, Glyph.CircleCheck)
        }
    }
}
