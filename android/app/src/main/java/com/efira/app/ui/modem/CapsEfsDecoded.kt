package com.efira.app.ui.modem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.qc.EfsMisc
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * The modem's capability settings files (feature lists, FGIs, level and power overrides, connection control, NR
 * capability switches, IMS and MCFG selection), decoded by EfsMisc, only those present. [onOpen] opens a file in the
 * file browser. Read on open and on request; read-only.
 */
@Composable
internal fun ColumnScope.EfsDecoded(modem: ModemMonitor, visible: Boolean, onOpen: (String) -> Unit) {
    val colors = appColors
    var items by remember { mutableStateOf<List<EfsMisc.Item>?>(null) }
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var turn by remember { mutableStateOf(0) }
    LaunchedEffect(visible, turn) {
        if (!visible) return@LaunchedEffect
        reading = true
        error = null
        try {
            items = modem.efsDecoded()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: failure.javaClass.simpleName
        }
        reading = false
    }
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        item(key = "head") {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.efs_decoded_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
                AppButton(stringResource(R.string.efs_decoded_again), { turn++ }, kind = ButtonKind.GHOST, height = 28.dp, enabled = !reading, loading = reading)
            }
        }
        error?.let { item(key = "error") { Problem(it) } }
        val shown = items
        when {
            shown == null -> if (error == null) item(key = "reading") { EfsNote(stringResource(R.string.modem_caps_reading), Modifier.animateItem()) }
            shown.isEmpty() -> item(key = "none") { EfsNote(stringResource(R.string.efs_decoded_none), Modifier.animateItem()) }
            else -> items(shown, key = { it.title + "|" + it.path + "|" + it.sim2 }) { item -> DecodedItem(item, onOpen, Modifier.animateItem()) }
        }
    }
}

@Composable
private fun DecodedItem(item: EfsMisc.Item, onOpen: (String) -> Unit, modifier: Modifier) {
    val colors = appColors
    val path = item.path
    val (name, under) = when {
        path == null -> item.title.substringAfter(" · ") to item.title.substringBefore(" · ")
        item.title.startsWith("/") -> item.title.substringAfterLast('/') to item.title.substringBeforeLast('/') + "/"
        else -> item.title to path.substringBeforeLast('/') + "/"
    }
    Column(modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp)
                .then(if (path != null) Modifier.pressable({ onOpen(path) }, shape = RoundedCornerShape(10.dp), pressedScale = 0.98f) else Modifier)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(name, style = AppType.smMedium, color = colors.foreground)
                // A folder in path form; for the modem's built-in lists, a description.
                Text(under, style = if (path != null) AppType.monoXs else AppType.xs, color = colors.mutedForeground)
            }
            if (item.sim2) Text("SIM 2", style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp))
            if (path != null) AppIcon(R.drawable.ic_file, tint = colors.mutedForeground, size = 16.dp, modifier = Modifier.padding(start = 10.dp))
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for (line in item.lines) DecodedLine(line)
        }
    }
}

@Composable
private fun DecodedLine(line: EfsMisc.Line) {
    val colors = appColors
    val value = line.value
    when {
        line.mark != null -> Row(verticalAlignment = Alignment.CenterVertically) {
            val (icon, ink, words) = when (line.mark) {
                EfsMisc.Mark.ON -> Triple(R.drawable.ic_check, colors.primary, colors.foreground)
                EfsMisc.Mark.OFF -> Triple(R.drawable.ic_close, colors.mutedForeground, colors.mutedForeground)
                EfsMisc.Mark.ODD -> Triple(R.drawable.ic_alert_circle, colors.amber, colors.foreground)
                EfsMisc.Mark.UNSET -> Triple(R.drawable.ic_minus, colors.mutedForeground, colors.mutedForeground)
            }
            AppIcon(icon, tint = ink, size = 14.dp)
            Spacer(Modifier.width(10.dp))
            Text(line.text, style = AppType.sm, color = words, modifier = Modifier.weight(1f).padding(vertical = 2.dp))
        }
        value != null -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(line.text, style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f).padding(vertical = 2.dp))
            Spacer(Modifier.width(12.dp))
            Text(value, style = AppType.sm, color = colors.foreground, textAlign = TextAlign.End)
        }
        else -> Text(line.text, style = AppType.monoXs, color = colors.foreground)
    }
}
