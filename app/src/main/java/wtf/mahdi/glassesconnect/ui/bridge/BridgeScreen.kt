package wtf.mahdi.glassesconnect.ui.bridge

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.agentbridge.AgentBridge
import wtf.mahdi.glassesconnect.agentbridge.BridgeSettings
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.components.SwitchRow
import wtf.mahdi.glassesconnect.ui.components.Tone
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XLink
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.components.XTextField
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.util.UUID

/**
 * Agent Bridge (MCP) management screen: on/off switch, live server status, LAN endpoints, port,
 * token and the glasses-release guards. Reads the live server from [AgentBridge.snapshot] and
 * writes [BridgeSettings]; port/token changes restart the server through [AgentBridge.restart].
 */
@Composable
fun BridgeScreen() {
    val context = LocalContext.current
    val nav = LocalNav.current
    val snack = LocalSnack.current
    val clipboard = LocalClipboardManager.current
    val c = Xiao.colors
    val settings = remember { BridgeSettings(context.applicationContext) }

    var tick by remember { mutableIntStateOf(0) }
    val refresh: () -> Unit = { tick++ }
    val state = remember(tick) { AgentBridge.snapshot(context) }
    val lanIps = remember(tick) { AgentBridge.lanIpv4() }
    val activePort = if (state.running) state.boundPort else state.port

    var portText by rememberSaveable(state.port) { mutableStateOf(state.port.toString()) }
    var minAgeText by rememberSaveable(state.releaseMinAgeMinutes) { mutableStateOf(state.releaseMinAgeMinutes.toString()) }
    var reveal by rememberSaveable { mutableStateOf(false) }
    var confirmRegen by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(Unit) {
        AgentBridge.setStateListener { tick++ }
        onDispose { AgentBridge.setStateListener(null) }
    }
    // Read the live server state and LAN addresses when the screen opens.
    LaunchedEffect(Unit) { refresh() }

    val copy: (String, String) -> Unit = { label, value ->
        clipboard.setText(AnnotatedString(value))
        snack("Copied $label")
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("Agent Bridge (MCP)", onBack = nav::back) {
            IconBtn(R.drawable.ic_refresh, "Refresh", refresh)
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionLabel("Server")
            ListGroup {
                row {
                    SwitchRow(
                        "Agent Bridge",
                        if (state.enabled) "MCP server on this phone" else "Off",
                        checked = state.enabled,
                        onChange = { on ->
                            settings.enabled = on
                            if (on) AgentBridge.start(context) else AgentBridge.stop()
                            refresh()
                            snack(if (on) "Agent Bridge enabled" else "Agent Bridge disabled")
                        },
                    )
                }
            }

            XCard(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(if (state.running) c.ok else c.muted))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (state.running) "Running on port ${state.boundPort}" else "Stopped",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            when {
                                state.running -> "Bearer token required on POST /mcp"
                                !state.enabled -> "Switch on to start the server"
                                state.error != null -> "Not listening: ${state.error}"
                                else -> "Enabled but not listening"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!state.running && state.error != null && state.enabled) c.warn else c.muted,
                        )
                    }
                }
            }

            SectionLabel("LAN endpoints")
            if (lanIps.isEmpty()) {
                Text(
                    "No site-local IPv4 address. Join Wi-Fi, then refresh.",
                    Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
                )
            } else {
                XCard(Modifier.fillMaxWidth()) {
                    lanIps.forEachIndexed { index, ip ->
                        if (index > 0) HorizontalDivider(color = c.line, thickness = 1.dp)
                        val url = "http://$ip:$activePort/mcp"
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                url, Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, color = c.text,
                            )
                            IconBtn(R.drawable.ic_content_copy, "Copy $url", { copy(url, url) })
                        }
                    }
                }
            }

            SectionLabel("Port")
            XTextField(portText, { value -> portText = value.filter { it.isDigit() } }, "Port", mono = true, keyboardType = KeyboardType.Number)
            Text(
                "1024-65535. Applying restarts the server when it is running.",
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            XButton("Apply port", {
                val port = portText.trim().toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    snack("Port must be 1024-65535")
                } else {
                    settings.port = port
                    val wasRunning = AgentBridge.running
                    AgentBridge.restart(context)
                    val after = AgentBridge.snapshot(context)
                    refresh()
                    snack(
                        when {
                            after.running -> "Restarted on port ${after.boundPort}"
                            wasRunning -> "Restart failed: ${after.error ?: "unknown error"}"
                            else -> "Port saved ($port)"
                        },
                    )
                }
            }, Modifier.fillMaxWidth(), tone = Tone.Ghost)

            SectionLabel("Token")
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (reveal) state.token else maskToken(state.token),
                            Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace, color = c.text,
                        )
                        IconBtn(R.drawable.ic_content_copy, "Copy token", { copy("token", state.token) })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        XLink(if (reveal) "Hide" else "Reveal", { reveal = !reveal })
                        XLink("Regenerate", { confirmRegen = true })
                    }
                }
            }

            HorizontalDivider(Modifier.padding(top = 10.dp), color = c.line, thickness = 1.dp)
            SectionLabel("Release")
            ListGroup {
                row {
                    SwitchRow(
                        "Delete verified copies from the glasses after backup",
                        "Only files already on this phone; skips files younger than the minimum age",
                        checked = state.releaseEnabled,
                        onChange = { on ->
                            settings.releaseEnabled = on
                            refresh()
                            snack(if (on) "Release enabled" else "Release disabled")
                        },
                    )
                }
            }
            XTextField(minAgeText, { value -> minAgeText = value.filter { it.isDigit() } }, "Minimum age (minutes)", mono = true, keyboardType = KeyboardType.Number)
            Text(
                "Skip files newer than this",
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            XButton("Save minimum age", {
                val minutes = minAgeText.trim().toIntOrNull()
                if (minutes == null || minutes < 0) {
                    snack("Minimum age must be 0 or more")
                } else {
                    settings.releaseMinAgeMinutes = minutes
                    refresh()
                    snack("Minimum age saved ($minutes minutes)")
                }
            }, Modifier.fillMaxWidth(), tone = Tone.Ghost)

            SectionLabel("Connect")
            Text(
                "Connect from your agent: hermes mcp add glasses --url http://<phone-ip>:$activePort/mcp",
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
        }
    }

    if (confirmRegen) XSheet({ confirmRegen = false }, "Regenerate token?") {
        Text(
            "The old token stops working immediately. Agents already set up with it must be updated.",
            style = MaterialTheme.typography.bodyMedium, color = Xiao.colors.muted,
        )
        XButton("Regenerate token", {
            settings.token = UUID.randomUUID().toString()
            val wasRunning = AgentBridge.running
            if (wasRunning) AgentBridge.restart(context)
            confirmRegen = false
            reveal = false
            refresh()
            snack(if (wasRunning) "New token generated; server restarted" else "New token generated")
        }, Modifier.fillMaxWidth(), tone = Tone.Stop, big = true)
        XLink("Cancel", { confirmRegen = false })
    }
}

/** First 4 + last 4 characters, the middle masked. */
private fun maskToken(token: String): String = when {
    token.isEmpty() -> "(no token)"
    token.length <= 8 -> "•".repeat(token.length)
    else -> token.take(4) + "•".repeat(8) + token.takeLast(4)
}
