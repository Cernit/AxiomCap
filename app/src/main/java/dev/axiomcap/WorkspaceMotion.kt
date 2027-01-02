package dev.axiomcap

import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import io.github.suqi8.coui.kmp.anim.COUIEaseEasing
import io.github.suqi8.coui.kmp.anim.COUIMoveEaseEasing

// Outgoing content remains visible during a transition but must not handle another tap.
internal fun Modifier.retiring(outgoing: Boolean): Modifier {
    if (!outgoing) return this
    return clearAndSetSemantics {}.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }
}

@Composable
internal fun <T : Comparable<T>> WorkspaceTabs(
    target: T, modifier: Modifier = Modifier, content: @Composable (T) -> Unit,
) {
    AnimatedContent(
        targetState = target, modifier = modifier.clipToBounds(), label = "Workspace tabs",
        transitionSpec = {
            val sign = if (targetState > initialState) 1 else -1
            val enter = slideInHorizontally(tween(240, easing = COUIMoveEaseEasing)) { sign * it / 8 } +
                fadeIn(tween(185, easing = COUIEaseEasing))
            val exit = slideOutHorizontally(tween(200, easing = COUIMoveEaseEasing)) { -sign * it / 10 } +
                fadeOut(tween(125))
            (enter togetherWith exit).using(null)
        },
    ) { tab ->
        val active = tab == target && LocalPageActive.current
        Box(Modifier.retiring(!active)) {
            CompositionLocalProvider(LocalPageActive provides active) { content(tab) }
        }
    }
}

internal val LocalPageActive = compositionLocalOf { true }
internal val LocalStackTransition = compositionLocalOf { false }

@Composable
internal fun PageStack(stack: List<WorkspacePage>, covered: Boolean, content: @Composable (WorkspacePage) -> Unit) {
    val states = rememberSaveableStateHolder()
    var previous by remember { mutableStateOf(stack) }
    LaunchedEffect(stack) {
        for (size in previous.size downTo 1) {
            val route = previous.take(size)
            if (stack.take(size) == route) break
            states.removeState(route.joinToString("/") { it.name })
        }
        previous = stack
    }
    val transition = updateTransition(stack, label = "Workspace stack")
    // Keep the exposed strip from reopening a route while it is being popped.
    if (transition.currentState != transition.targetState || transition.isRunning) {
        Box(Modifier.fillMaxSize().retiring(true))
    }
    transition.AnimatedContent(
        modifier = Modifier.fillMaxSize().clipToBounds(),
        transitionSpec = {
            val pop = targetState.size < initialState.size
            val enter = slideInHorizontally(tween(310, easing = COUIMoveEaseEasing)) { if (pop) -it / 5 else it }
            val exit = slideOutHorizontally(tween(310, easing = COUIMoveEaseEasing)) { if (pop) it else -it / 5 }
            (enter togetherWith exit).apply { targetContentZIndex = targetState.size.toFloat() }.using(null)
        },
    ) { route ->
        val page = route.lastOrNull() ?: return@AnimatedContent
        val key = route.joinToString("/") { it.name }
        val active = !covered && route == stack && LocalPageActive.current
        Box(Modifier.fillMaxSize().retiring(!active)) {
            CompositionLocalProvider(LocalStackTransition provides true, LocalPageActive provides active) {
                states.SaveableStateProvider(key) { content(page) }
            }
        }
    }
}

@Composable
internal fun Modifier.behindPage(covered: Boolean): Modifier {
    val depth = animateFloatAsState(if (covered) 1f else 0f, tween(310, easing = COUIMoveEaseEasing), label = "Page depth")
    return graphicsLayer {
        translationX = -size.width * depth.value * 0.2f
        alpha = 1f - depth.value * 0.18f
    }
}

// Editors read live state: animate the current content without running two editors or effects.
@Composable
internal fun Modifier.pageEntrance(key: Any = Unit, distance: Float = 0.16f): Modifier {
    val progress = remember(key) { Animatable(0f) }
    LaunchedEffect(progress) { progress.animateTo(1f, tween(280, easing = COUIMoveEaseEasing)) }
    return graphicsLayer {
        translationX = size.width * distance * (1f - progress.value)
        alpha = progress.value
    }
}
