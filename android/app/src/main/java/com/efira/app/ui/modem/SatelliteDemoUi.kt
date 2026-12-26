package com.efira.app.ui.modem

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.SatelliteDemo
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.Text
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay

/** What a satellite demo costs, before it starts. */
@Composable
internal fun SatelliteDemoDialog(onStart: () -> Unit, onDismiss: () -> Unit) {
    val colors = appColors
    SetDialog(
        stringResource(R.string.sat_demo_ask),
        description = stringResource(R.string.sat_demo_cost),
        onDismiss = onDismiss,
        footer = {
            SetButton(stringResource(R.string.sat_demo_start), onStart, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY)
            SetButton(stringResource(R.string.sat_demo_cancel), onDismiss, Modifier.fillMaxWidth())
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (line in listOf(
                stringResource(R.string.sat_demo_offline),
                stringResource(R.string.sat_demo_end, SatelliteDemo.SECONDS / 60),
                stringResource(R.string.sat_demo_silent),
                stringResource(R.string.sat_demo_outside),
            )) Text("• $line", style = AppType.sm, color = colors.foreground)
        }
    }
}

/** The running demo with the time left, or why it failed. */
@Composable
internal fun SatelliteDemoBar(demo: SatelliteDemo) {
    val state by demo.state.collectAsState()
    if (state == SatelliteDemo.State.Off) return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    val colors = appColors
    val current = state
    val text = when (current) {
        SatelliteDemo.State.Off -> ""
        SatelliteDemo.State.Starting -> stringResource(R.string.sat_demo_starting)
        is SatelliteDemo.State.On -> stringResource(R.string.sat_demo_on, ((current.end - now) / 1_000).coerceAtLeast(0))
        SatelliteDemo.State.Stopping -> stringResource(R.string.sat_demo_stopping)
        SatelliteDemo.State.Returning -> stringResource(R.string.sat_demo_returning)
        is SatelliteDemo.State.Failed -> stringResource(R.string.sat_demo_failed, current.text)
    }
    Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        Card {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text, style = AppType.sm, color = if (current is SatelliteDemo.State.Failed) colors.destructive else colors.foreground,
                    modifier = Modifier.weight(1f),
                )
                when (current) {
                    SatelliteDemo.State.Starting, is SatelliteDemo.State.On -> AppButton(stringResource(R.string.sat_demo_stop), { demo.stop() }, height = 36.dp)
                    is SatelliteDemo.State.Failed -> {
                        if (current.stillOn) AppButton(stringResource(R.string.sat_demo_off), { demo.switchOff() }, height = 36.dp)
                        AppButton(stringResource(R.string.sat_demo_dismiss), { demo.dismiss() }, kind = ButtonKind.OUTLINE, height = 36.dp)
                    }
                    else -> Unit
                }
            }
        }
    }
}
