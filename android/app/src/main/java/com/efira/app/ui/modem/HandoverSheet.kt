package com.efira.app.ui.modem

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.Handover
import com.efira.app.modem.Handovers
import com.efira.app.modem.log.ModemSession
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.Text
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** How soon after a handover one back to the cell it left makes them a ping-pong: to choose from, the second at first. */
private val BACK_WITHIN_MS = listOf(3_000L, 5_000L, 10_000L, 30_000L)

private enum class Shown { ALL, DONE, FAILED, BACK }

/**
 * Under the events page's heading: how many handovers [log] has for the SIM in [slot] and how they went, all of it
 * whatever moment is shown; a press opens the list. Nothing without any. [told]: how many events of theirs the page
 * has, which asks for them anew as they come.
 */
@Composable
internal fun HandoverLine(log: ModemSession, slot: Int, told: Int, onMoment: (Long) -> Unit) {
    val colors = appColors
    val worked by produceState<Handovers?>(null, log, slot, told) { value = withContext(Dispatchers.Default) { log.handovers(slot) } }
    var open by remember { mutableStateOf(false) }
    var backMs by remember { mutableLongStateOf(BACK_WITHIN_MS[1]) }
    val handovers = worked?.takeIf { it.all.isNotEmpty() } ?: return
    val back = remember(handovers, backMs) { handovers.returns(backMs) }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).pressable({ open = true }, shape = RoundedCornerShape(9.dp), pressedScale = 0.98f)
            .background(colors.foreground.copy(alpha = 0.05f), RoundedCornerShape(9.dp)).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("${stringResource(R.string.modem_handovers)} ${handovers.changes.size}", style = AppType.smMedium, color = ModemInk.value, maxLines = 1)
        handovers.success?.let { Text(percent(it), style = AppType.sm, color = if (it < 1) colors.destructive else colors.emerald, maxLines = 1) }
        Text(
            if (back.isEmpty()) "" else "${stringResource(R.string.modem_handovers_pingpong)} ${back.size}",
            style = AppType.sm, color = colors.amber, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 14.dp)
    }
    HandoverSheet(open, handovers, back, backMs, { backMs = it }, { open = false }, onMoment)
}

/** The handovers' figures, each of which shows only its own when pressed, and the list; a press goes to its command. */
@Composable
private fun HandoverSheet(
    visible: Boolean, handovers: Handovers, back: List<Handover>, backMs: Long, onBackMs: (Long) -> Unit, onDismiss: () -> Unit, onMoment: (Long) -> Unit,
) {
    val colors = appColors
    var shown by remember { mutableStateOf(Shown.ALL) }
    val rows = remember(handovers, back, shown) {
        when (shown) {
            Shown.ALL -> handovers.changes
            Shown.DONE -> handovers.changes.filter { it.end == Handover.End.DONE }
            Shown.FAILED -> handovers.changes.filter { it.end == Handover.End.FAILED }
            Shown.BACK -> back
        }
    }
    val backs = remember(back) { back.toSet() }
    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        Text(
            stringResource(R.string.modem_handovers), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp),
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val tile = Modifier.weight(1f)
            fun show(what: Shown): () -> Unit = { shown = if (shown == what) Shown.ALL else what }
            Figure(handovers.changes.size.toString(), stringResource(R.string.modem_handovers), colors.foreground, shown == Shown.ALL, tile) { shown = Shown.ALL }
            Figure(handovers.success?.let(::percent) ?: "–", stringResource(R.string.modem_handovers_ok), colors.emerald, shown == Shown.DONE, tile, show(Shown.DONE))
            Figure(handovers.count(Handover.End.FAILED).toString(), stringResource(R.string.modem_handovers_failed), colors.destructive, shown == Shown.FAILED, tile, show(Shown.FAILED))
            Figure(back.size.toString(), stringResource(R.string.modem_handovers_pingpong), colors.amber, shown == Shown.BACK, tile, show(Shown.BACK))
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(R.string.modem_handovers_within), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
            for (ms in BACK_WITHIN_MS) TimeChip(stringResource(R.string.modem_handovers_seconds, (ms / 1000).toInt()), ms == backMs) { onBackMs(ms) }
        }
        Notes(handovers)
        Hairline(colors.border)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(rows) { handover ->
                HandoverRow(handover, handover in backs) {
                    onDismiss()
                    onMoment(handover.at)
                }
            }
            if (rows.isEmpty()) item {
                Text(stringResource(R.string.modem_handovers_none), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp))
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

/** What the figures leave out, where there is any. */
@Composable
private fun Notes(handovers: Handovers) {
    val unknown = handovers.count(Handover.End.UNKNOWN)
    val same = handovers.all.size - handovers.changes.size
    val lines = listOfNotNull(
        if (unknown > 0) stringResource(R.string.modem_handovers_open, unknown) else null,
        if (same > 0) stringResource(R.string.modem_handovers_same, same) else null,
        if (handovers.untoldDone + handovers.untoldFailed > 0) stringResource(R.string.modem_handovers_untold, handovers.untoldDone, handovers.untoldFailed) else null,
    )
    if (lines.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        for (line in lines) Text(line, style = AppType.xs, color = appColors.mutedForeground)
    }
}

@Composable
private fun Figure(value: String, label: String, ink: Color, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(10.dp)
    val fill by animateColorAsState(colors.foreground.copy(alpha = if (on) 0.12f else 0.05f), tween(TURN_MS), label = "handover-figure")
    Column(
        modifier.pressable(onClick, shape = shape).background(fill, shape).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, style = AppType.xl, color = ink, maxLines = 1)
        Text(label, style = AppType.px11, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TimeChip(label: String, on: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(9.dp)
    val fill by animateColorAsState(colors.primary.copy(alpha = if (on) 0.12f else 0f), tween(TURN_MS), label = "handover-time-fill")
    val frame by animateColorAsState(if (on) colors.primary.copy(alpha = 0.45f) else colors.input, tween(TURN_MS), label = "handover-time-frame")
    Box(
        Modifier.pressable(onClick, shape = shape, role = Role.RadioButton).background(fill, shape).border(1.dp, frame, shape).padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = AppType.xsMedium, color = if (on) colors.primary else colors.mutedForeground, maxLines = 1)
    }
}

/** "16:54:37  n28 → n28", under it the PCIs, the event reported before it and both cells' level; at the end what became of it. */
@Composable
private fun HandoverRow(handover: Handover, back: Boolean, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(replayClock(handover.at), style = AppType.monoXs, color = colors.mutedForeground, maxLines = 1)
        Column(Modifier.weight(1f)) {
            Text("${band(handover.from?.band, handover.kind.from.name)} → ${band(handover.to?.band, handover.kind.to.name)}", style = AppType.smMedium, color = ModemInk.value, maxLines = 1)
            Text(
                listOfNotNull("PCI ${hideId(handover.from?.pci) ?: "?"} → ${hideId(handover.to?.pci) ?: "?"}", handover.report?.event, levels(handover)).joinToString(" · "),
                style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        when {
            handover.end == Handover.End.FAILED -> Text(stringResource(R.string.modem_handovers_failed), style = AppType.xsMedium, color = colors.destructive)
            handover.end == Handover.End.UNKNOWN -> Text(stringResource(R.string.modem_handovers_unknown), style = AppType.xsMedium, color = colors.mutedForeground)
            back -> Text(String.format(Locale.US, "↩ %.1f s", (handover.awayMs ?: 0L) / 1000.0), style = AppType.xsMedium, color = colors.amber)
            else -> AppIcon(R.drawable.ic_check, tint = colors.emerald, size = 14.dp)
        }
    }
}

private fun band(band: String?, technology: String) = band ?: technology

/** "−105 → −98 dBm": the levels the phone reported last before the command. */
private fun levels(handover: Handover): String? {
    val report = handover.report ?: return null
    val from = report.sourceDbm ?: return null
    val to = report.targetDbm
    return (if (to == null) "$from dBm" else "$from → $to dBm").replace('-', '−')
}

/** "100 %", "90.9 %". */
private fun percent(share: Double): String = String.format(Locale.US, if (share == 1.0 || share == 0.0) "%.0f %%" else "%.1f %%", share * 100)

private const val TURN_MS = 180
