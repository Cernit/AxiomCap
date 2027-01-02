package dev.axiomcap

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.anim.COUIMoveEaseEasing
import kotlinx.coroutines.CancellationException

internal enum class PracticeQuestion(
    private val toolRes: Int, private val questionRes: Int, private val hintRes: Int, private val answerRes: Int,
    val sample: SessionSample = SessionSample.SHOP,
) {
    ORDERS(R.string.endpoint_profile, R.string.how_many_orders_did_the_three,
        R.string.search_for_orders_in_endpoints_open,
        R.string.two_order_was_queried_twice_changing),
    ORDER_ID(R.string.field_tracing, R.string.where_else_does_order_appear,
        R.string.in_data_search_for_orderid_and,
        R.string.there_are_five_orderid_occurrences_across),
    LINES(R.string.field_index, R.string.how_many_products_are_in_the,
        R.string.open_lines_sku_in_data_and,
        R.string.two_p_is_white_peach_and),
    COUPON(R.string.trace_value, R.string.how_many_field_names_store_the,
        R.string.in_data_trace_value_open_save8,
        R.string.three_the_list_uses_offers_ref),
    APPLY(R.string.exchanges, R.string.both_returned_which_coupon_worked,
        R.string.in_compare_exchanges_select_the_two,
        R.string.save8_worked_the_subtotal_fell_short),
    SHIPPING(R.string.analysiscompare_actions, R.string.why_did_next_day_delivery_cost,
        R.string.in_compare_actions_select_standard_and,
        R.string.the_discount_stayed_at_shippingfee_rose),
    REFUND(R.string.action_order, R.string.which_reported_the_refund_first_push,
        R.string.in_actions_open_the_refund_progress,
        R.string.websocket_message_arrived_first_the_prior),
    SESSIONS(R.string.analysiscompare_sessions, R.string.which_endpoints_did_the_full_shopping,
        R.string.in_compare_sessions_select_inventory_and,
        R.string.endpoints_rose_from_to_the_additions),
    RETRY(R.string.endpoint_profile, R.string.which_product_query_failed_did_its,
        R.string.open_v2_items_and_compare_both,
        R.string.the_first_page_request_returned_after, SessionSample.STOCK),
    UPDATES(R.string.message_history, R.string.how_many_messages_did_the_inventory,
        R.string.filter_endpoints_by_websocket_and_open,
        R.string.two_the_client_sent_a_subscription, SessionSample.NETLAB);

    val tool get() = uiText(toolRes)
    val question get() = uiText(questionRes)
    val hint get() = uiText(hintRes)
    val answer get() = uiText(answerRes)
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
    Column(Modifier.fillMaxSize().background(CanvasColor)) {
        AppBar(uiText(R.string.analysis), nav::back)
        if (failed) Notice(uiText(R.string.cant_load_practice_records_tap_to), Tone.GOLD) { failed = false }
        else LoadingProgress()
    }
}

@Composable
internal fun QuestionLink(nav: WorkspaceNavigator, compact: Boolean = false) {
    if (nav.practicing) Link(uiText(R.string.questions), Active, if (compact) null else Glyph.BookOpen) {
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
        Sheet(uiText(R.string.practice_questions), close) {
            GroupCard {
                questions.forEachIndexed { index, item ->
                    if (index > 0) DividerLine()
                    HLine(Modifier.fillMaxWidth().clickable { visit.question = item }
                        .heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 12.dp), 8) {
                        Label((index + 1).toString(), size = 14, color = Active, mono = true, bold = true)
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
        Sheet(uiText(R.string.practice_questions), close, headerAction = {
            if (questions.size > 1) Link(uiText(R.string.all_questions), Active) { visit.question = null }
        }, footer = {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stack = maxWidth / LocalDensity.current.fontScale < 270.dp
                val controls: @Composable () -> Unit = {
                    Link(if (hint) uiText(R.string.hide_hint) else uiText(R.string.hint), Active) { hint = !hint }
                    Link(if (answer) uiText(R.string.hide_answer) else uiText(R.string.show_answer), Body) { answer = !answer }
                }
                FooterRow {
                    if (stack) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        HLine { controls() }
                        Act(uiText(R.string.continue_analysis), Modifier.fillMaxWidth(), height = 42, size = 14, click = close)
                    } else {
                        controls()
                        Act(uiText(R.string.continue_analysis), Modifier.weight(1f), height = 42, size = 14, click = close)
                    }
                }
            }
        }) {
            Box(Modifier.gutter().padding(top = 6.dp)) { Tag(selected.tool) }
            Label(selected.question, Modifier.gutter().padding(vertical = 12.dp), 17, bold = true)
            val reveal = expandVertically(tween(240, easing = COUIMoveEaseEasing), expandFrom = Alignment.Top) + fadeIn(tween(180))
            val hide = shrinkVertically(tween(200, easing = COUIMoveEaseEasing), shrinkTowards = Alignment.Top) + fadeOut(tween(150))
            AnimatedVisibility(visible = hint, enter = reveal, exit = hide) {
                Label(selected.hint, Modifier.gutter().padding(bottom = 12.dp), 15, Body)
            }
            AnimatedVisibility(visible = answer, enter = reveal, exit = hide) {
                Notice(selected.answer, Tone.GREEN, Glyph.CircleCheck)
            }
        }
    }
}
