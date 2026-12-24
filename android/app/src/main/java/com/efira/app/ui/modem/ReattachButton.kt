package com.efira.app.ui.modem

import android.annotation.SuppressLint
import android.content.Context
import android.telecom.TelecomManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.Reattach
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.Text
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The title bar's reattach button; [running]: a reattach is under way, and the button waits for it. */
internal class ReattachAction(val running: Boolean, val onClick: () -> Unit)

/**
 * An arrow round three signal bars. While [running] the bars are down and the arrow turns; it comes to rest where it
 * started, and the bars grow back.
 */
@Composable
internal fun ReattachButton(running: Boolean, onClick: () -> Unit) {
    val ink = appColors.foreground
    val motion = remember { ReattachMotion() }
    LaunchedEffect(running) { if (running) motion.turn() else motion.rest() }
    Box(Modifier.size(40.dp).pressable(onClick, enabled = !running, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        val glyph = remember { ReattachGlyph() }
        Canvas(Modifier.size(20.dp), stringResource(if (running) R.string.modem_reattaching else R.string.modem_reattach)) {
            glyph.draw(this, motion.angle.value, motion.bars.map { it.value }, ink)
        }
    }
}

/** Whether the title bar has room for the button: not beside the SIM switch on a phone held upright. */
@Composable
internal fun reattachInBar(read: List<Int>): Boolean = !simSwitchShown(read) || LocalConfiguration.current.screenWidthDp >= WIDE_BAR_DP

private const val WIDE_BAR_DP = 480

/** Whether a call is up, one over the internet included: a reattach would end it. */
@SuppressLint("MissingPermission") // asked for with the phone state; without it: no
internal fun inCall(context: Context): Boolean = runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall == true }.getOrDefault(false)

/** What the button asks before anything happens: how to reattach, or not to. */
@Composable
internal fun ReattachMenu(ways: List<Reattach>, onPick: (Reattach) -> Unit, onCancel: () -> Unit) {
    val colors = appColors
    Column(Modifier.widthIn(max = 280.dp)) {
        Text(stringResource(R.string.modem_reattach_ask), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp))
        Text(stringResource(R.string.modem_reattach_ask_hint), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 2.dp, bottom = 6.dp))
        MenuLine()
        for (way in ways) Column(Modifier.fillMaxWidth().pressable({ onPick(way) }, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp, vertical = 8.dp)) {
            Text(stringResource(if (way == Reattach.RADIO) R.string.modem_radio_cycle else R.string.modem_reattach_data), style = AppType.sm, color = colors.foreground)
            Text(
                stringResource(if (way == Reattach.RADIO) R.string.modem_reattach_radio_hint else R.string.modem_reattach_data_hint),
                style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp),
            )
        }
        MenuLine()
        Box(Modifier.fillMaxWidth().pressable(onCancel, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp, vertical = 10.dp)) {
            Text(stringResource(R.string.modem_reattach_cancel), style = AppType.sm, color = colors.mutedForeground)
        }
    }
}

@Stable
private class ReattachMotion {
    /** Degrees clockwise, the way the arrow points. */
    val angle = Animatable(0f)

    /** Each bar's height, 0 to 1, the shortest first. */
    val bars = List(3) { Animatable(1f) }

    suspend fun turn() = coroutineScope {
        // The signal goes from the top, as a phone's bars do.
        bars.asReversed().forEachIndexed { index, bar -> launch { delay(index * STEP_MS); bar.animateTo(0f, tween(FALL_MS, easing = FastOutSlowInEasing)) } }
        launch {
            while (isActive) {
                angle.animateTo(FULL, tween(((FULL - angle.value) / FULL * TURN_MS).toInt().coerceAtLeast(1), easing = LinearEasing))
                angle.snapTo(0f)
            }
        }
    }

    suspend fun rest() = coroutineScope {
        if (angle.value != 0f) launch {
            angle.animateTo(FULL, tween(((FULL - angle.value) / FULL * TURN_MS).toInt().coerceAtLeast(1), easing = LinearEasing))
            angle.snapTo(0f)
        }
        bars.forEachIndexed { index, bar -> if (bar.value != 1f) launch { delay(index * RISE_STEP_MS); bar.animateTo(1f, spring(RISE_DAMPING, RISE_STIFFNESS)) } }
    }

    private companion object {
        const val FULL = 360f
        const val TURN_MS = 1_100
        const val FALL_MS = 160
        const val STEP_MS = 70L
        const val RISE_STEP_MS = 110L
        const val RISE_DAMPING = 0.55f
        const val RISE_STIFFNESS = 380f
    }
}

/** The glyph in the icons' 24 units: `ic_refresh`'s arrow (Hugeicons RefreshIcon, MIT) with the bars inside. */
private class ReattachGlyph {
    private val arrow = PathParser().parsePathString(ARROW).toPath()
    private val round = Stroke(1.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)

    fun draw(scope: DrawScope, angle: Float, bars: List<Float>, color: Color) = with(scope) {
        withTransform({ scale(size.width / 24f, size.height / 24f, Offset.Zero) }) {
            withTransform({ rotate(angle, Offset(12f, 12f)) }) { drawPath(arrow, color, style = round) }
            // At zero a bar is a dot: the round cap alone.
            for ((index, level) in bars.withIndex()) {
                val x = 8.5f + index * 3.5f
                drawLine(color, Offset(x, BAR_FOOT), Offset(x, BAR_FOOT - BAR_HEIGHTS[index] * level.coerceAtLeast(0.01f)), 1.75f, StrokeCap.Round)
            }
        }
    }

    private companion object {
        const val BAR_FOOT = 15.25f
        val BAR_HEIGHTS = floatArrayOf(2.2f, 4.4f, 6.6f)
        const val ARROW =
            "M20.0092 2V5.13219C20.0092 5.42605 19.6418 5.55908 19.4537 5.33333C17.6226 3.2875 14.9617 2 12 2C6.47715 2 2 6.47715 2 12C2 " +
                "17.5228 6.47715 22 12 22C17.5228 22 22 17.5228 22 12"
    }
}
