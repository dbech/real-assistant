package dev.realassistant.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowMetricsCalculator
import kotlinx.coroutines.flow.catch

enum class Posture { ONE_PANE, TWO_PANE, TABLETOP }

@Immutable
data class FoldableState(
    val posture: Posture,
    val foldBoundsPx: Rect?,
    val foldOrientation: FoldingFeature.Orientation?,
    val windowWidthDp: Dp,
    val windowHeightDp: Dp,
) {
    /**
     * Left pane fraction in TWO_PANE mode, centered on the physical hinge (or 0.5 when flat/tablet),
     * subtracting the container's window-coordinate X offset so uneven safeDrawing insets stay aligned.
     */
    fun horizontalSplitFraction(containerLeftPx: Float, containerWidthPx: Float): Float {
        if (containerWidthPx <= 0f) return 0.5f
        val bounds = foldBoundsPx
        if (bounds == null || foldOrientation != FoldingFeature.Orientation.VERTICAL) return 0.5f
        val localCenter = bounds.exactCenterX() - containerLeftPx
        return (localCenter / containerWidthPx).coerceIn(0.32f, 0.68f)
    }

    /**
     * Top pane fraction in TABLETOP mode, centered on the horizontal hinge subtracting top offset.
     */
    fun verticalSplitFraction(containerTopPx: Float, containerHeightPx: Float): Float {
        if (containerHeightPx <= 0f) return 0.5f
        val bounds = foldBoundsPx
        if (bounds == null || foldOrientation != FoldingFeature.Orientation.HORIZONTAL) return 0.5f
        val localCenter = bounds.exactCenterY() - containerTopPx
        return (localCenter / containerHeightPx).coerceIn(0.32f, 0.68f)
    }
}

internal val HINGE_HALF_CLEARANCE_DP = 12.dp
internal val HINGE_TOTAL_GUTTER_DP = 24.dp

@Composable
internal fun rememberFoldableState(): FoldableState {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val density = LocalDensity.current
    val config = LocalConfiguration.current

    var foldingFeature by remember { mutableStateOf<FoldingFeature?>(null) }

    LaunchedEffect(activity) {
        if (activity == null) return@LaunchedEffect
        WindowInfoTracker.getOrCreate(activity)
            .windowLayoutInfo(activity)
            .catch { /* keep default flat posture */ }
            .collect { info ->
                foldingFeature = info.displayFeatures
                    .filterIsInstance<FoldingFeature>()
                    .firstOrNull()
            }
    }

    // Window bounds before insets (Pixel 10 Pro Fold inner display is ~852x883 dp).
    val (winW, winH) = remember(activity, config, density) {
        if (activity != null) {
            val bounds = WindowMetricsCalculator.getOrCreate().computeCurrentWindowMetrics(activity).bounds
            with(density) { bounds.width().toDp() to bounds.height().toDp() }
        } else {
            config.screenWidthDp.dp to config.screenHeightDp.dp
        }
    }

    val fold = foldingFeature
    val posture = when {
        fold?.state == FoldingFeature.State.HALF_OPENED &&
            fold.orientation == FoldingFeature.Orientation.HORIZONTAL -> Posture.TABLETOP
        winW >= 600.dp && winH >= 480.dp -> Posture.TWO_PANE
        else -> Posture.ONE_PANE
    }

    return FoldableState(
        posture = posture,
        foldBoundsPx = fold?.bounds,
        foldOrientation = fold?.orientation,
        windowWidthDp = winW,
        windowHeightDp = winH,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
