package com.LiquidVivo.ui.screen.apphook

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.IntSize

/** Keeps the card header in place while the body reveals or folds back into it. */
@Composable
internal fun ExpandableSettingsContent(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(
            expandFrom = Alignment.Top,
            animationSpec = spring(dampingRatio = 1f, stiffness = 420f, visibilityThreshold = IntSize(1, 1)),
        ) + fadeIn(tween(180, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))),
        exit = shrinkVertically(
            shrinkTowards = Alignment.Top,
            animationSpec = spring(dampingRatio = 1f, stiffness = 540f, visibilityThreshold = IntSize(1, 1)),
        ) + fadeOut(tween(110)),
        label = "settings-card-expansion",
    ) { content() }
}
