package com.efira.app.ui

import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import kotlin.math.roundToInt

/**
 * A foldable's fold in the window (Material 3 Adaptive's window posture), in window px: the Compose root's coordinates,
 * since the app draws edge to edge. Null on a phone that doesn't fold, and on a foldable's cover screen.
 */
@Immutable
data class Fold(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    /** The fold runs top to bottom: an unfolded Fold upright. */
    val vertical: Boolean,
    /** Folded part way (Samsung's Flex mode). */
    val halfOpened: Boolean,
    /** The fold splits the window into two areas (half opened, or a hinge with a gap). */
    val separating: Boolean,
) {
    /** Book posture: a fold top to bottom, part way. Columns stand either side of it. */
    val book get() = vertical && separating

    /** Tabletop posture: a fold across the window, part way (a Flip standing on a table). Content stays above it. */
    val tabletop get() = !vertical && halfOpened
}

/** The window's fold, if any; provided by MainActivity. */
val LocalFold = compositionLocalOf<Fold?> { null }

/** The window's fold as it changes, from Material 3 Adaptive. */
@Composable
fun currentFold(): Fold? {
    val hinge = currentWindowAdaptiveInfo().windowPosture.hingeList.firstOrNull() ?: return null
    return remember(hinge.bounds, hinge.isVertical, hinge.isFlat, hinge.isSeparating) {
        Fold(
            hinge.bounds.left.roundToInt(), hinge.bounds.top.roundToInt(), hinge.bounds.right.roundToInt(), hinge.bounds.bottom.roundToInt(),
            vertical = hinge.isVertical,
            halfOpened = !hinge.isFlat,
            separating = hinge.isSeparating,
        )
    }
}
