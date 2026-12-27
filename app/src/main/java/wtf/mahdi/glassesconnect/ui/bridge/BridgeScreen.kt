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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.agentbridge.AgentBridge
import wtf.mahdi.glassesconnect.agentbridge.BridgeSettings
import wtf.mahdi.glassesconnect.protocol.SyncState
import wtf.mahdi.glassesconnect.protocol.formatSyncState
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.components.Segmented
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
 * token and the glasses storage option. Reads the live server from [AgentBridge.snapshot] and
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
    // AGENT-BRIDGE (r9): live glasses state — enables "Clean up now" and shows the shared syncStatus.
    val controller = remember { GlassesController.get(context.applicationContext) }
    val glasses by controller.ui.collectAsStateWithLifecycle()
    var cleanRequested by rememberSaveable { mutableStateOf(false) } // AGENT-BRIDGE (r9): show progress after the button

    var tick by remember { mutableIntStateOf(0) }
    val refresh: () -> Unit = { tick++ }
    val state = remember(tick) { AgentBridge.snapshot(context) }
    val lanIps = remember(tick) { AgentBridge.lanIpv4() }
    val activePort = if (state.running) state.boundPort else state.port
    val tokenCopyLabel = stringResource(R.string.bridge_msg_token_label)

    var portText by rememberSaveable(state.port) { mutableStateOf(state.port.toString()) }
    var reveal by rememberSaveable { mutableStateOf(false) }
    var confirmRegen by rememberSaveable { mutableStateOf(false) }
    // Voice section: written to BridgeSettings as they change; read by AgentBridge.wantsVoice / VoiceTurn.
    var voiceAssistant by rememberSaveable { mutableStateOf(settings.voiceAssistant) }
    var webhookUrlText by rememberSaveable { mutableStateOf(settings.webhookUrl) }
    var webhookSecretText by rememberSaveable { mutableStateOf(settings.webhookSecret) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var silenceText by rememberSaveable { mutableStateOf(settings.voiceSilenceMs.toString()) }
    var maxSecondsText by rememberSaveable { mutableStateOf(settings.voiceMaxSeconds.toString()) }
    var thresholdText by rememberSaveable { mutableStateOf(settings.voiceRmsThreshold.toString()) } // AGENT-BRIDGE: VAD threshold
    var voiceChain by rememberSaveable { mutableStateOf(settings.voiceChain) }
    var autoClean by rememberSaveable { mutableStateOf(settings.autoRelease) } // AGENT-BRIDGE (r8): Auto-clean switch

    DisposableEffect(Unit) {
        AgentBridge.setStateListener { tick++ }
        onDispose { AgentBridge.setStateListener(null) }
    }
    // Read the live server state and LAN addresses when the screen opens.
    LaunchedEffect(Unit) { refresh() }

    val copy: (String, String) -> Unit = { label, value ->
        clipboard.setText(AnnotatedString(value))
        snack(context.getString(R.string.bridge_msg_copied, label))
    }

    Column(Modifier.fillMaxSize()) {
        AppBar(stringResource(R.string.bridge_title), onBack = nav::back) {
            IconBtn(R.drawable.ic_refresh, stringResource(R.string.bridge_refresh), refresh)
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionLabel(stringResource(R.string.bridge_section_server))
            ListGroup {
                row {
                    SwitchRow(
                        stringResource(R.string.bridge_name),
                        if (state.enabled) stringResource(R.string.bridge_server_on) else stringResource(R.string.bridge_off),
                        checked = state.enabled,
                        onChange = { on ->
                            settings.enabled = on
                            if (on) AgentBridge.start(context) else AgentBridge.stop()
                            refresh()
                            snack(context.getString(if (on) R.string.bridge_msg_enabled else R.string.bridge_msg_disabled))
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
                            if (state.running) stringResource(R.string.bridge_running_on_port, state.boundPort) else stringResource(R.string.bridge_stopped),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            when {
                                state.running -> stringResource(R.string.bridge_token_required)
                                !state.enabled -> stringResource(R.string.bridge_switch_on)
                                state.error != null -> stringResource(R.string.bridge_not_listening, state.error)
                                else -> stringResource(R.string.bridge_enabled_not_listening)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!state.running && state.error != null && state.enabled) c.warn else c.muted,
                        )
                    }
                }
            }

            SectionLabel(stringResource(R.string.bridge_section_lan))
            if (lanIps.isEmpty()) {
                Text(
                    stringResource(R.string.bridge_no_lan_ip),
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
                            IconBtn(R.drawable.ic_content_copy, stringResource(R.string.bridge_copy_url, url), { copy(url, url) })
                        }
                    }
                }
            }

            SectionLabel(stringResource(R.string.bridge_port))
            XTextField(portText, { value -> portText = value.filter { it.isDigit() } }, stringResource(R.string.bridge_port), mono = true, keyboardType = KeyboardType.Number)
            Text(
                stringResource(R.string.bridge_port_hint),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            XButton(stringResource(R.string.bridge_apply_port), {
                val port = portText.trim().toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    snack(context.getString(R.string.bridge_msg_port_range))
                } else {
                    settings.port = port
                    val wasRunning = AgentBridge.running
                    AgentBridge.restart(context)
                    val after = AgentBridge.snapshot(context)
                    refresh()
                    snack(
                        when {
                            after.running -> context.getString(R.string.bridge_msg_restarted, after.boundPort)
                            wasRunning -> context.getString(R.string.bridge_msg_restart_failed, after.error ?: context.getString(R.string.bridge_msg_unknown_error))
                            else -> context.getString(R.string.bridge_msg_port_saved, port)
                        },
                    )
                }
            }, Modifier.fillMaxWidth(), tone = Tone.Ghost)

            SectionLabel(stringResource(R.string.bridge_section_token))
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (reveal) state.token else maskToken(state.token, stringResource(R.string.bridge_msg_no_token)),
                            Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace, color = c.text,
                        )
                        IconBtn(R.drawable.ic_content_copy, stringResource(R.string.bridge_copy_token), { copy(tokenCopyLabel, state.token) })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        XLink(if (reveal) stringResource(R.string.bridge_hide) else stringResource(R.string.bridge_reveal), { reveal = !reveal })
                        XLink(stringResource(R.string.bridge_regenerate), { confirmRegen = true })
                    }
                }
            }

            HorizontalDivider(Modifier.padding(top = 10.dp), color = c.line, thickness = 1.dp)
            SectionLabel(stringResource(R.string.bridge_section_release))
            // AGENT-BRIDGE (r8/r9): storage note — originals are kept by default; only auto-clean and "Clean up now" delete verified copies.
            Text(
                stringResource(R.string.bridge_release_note),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            ListGroup {
                // AGENT-BRIDGE (r8): auto-clean — official app behaviour: delete the glasses original after a verified sync.
                row {
                    SwitchRow(
                        stringResource(R.string.bridge_auto_clean_title),
                        stringResource(R.string.bridge_auto_clean_sub),
                        checked = autoClean,
                        onChange = { on ->
                            autoClean = on
                            settings.autoRelease = on
                            refresh()
                            snack(context.getString(if (on) R.string.bridge_msg_auto_clean_on else R.string.bridge_msg_auto_clean_off))
                        },
                    )
                }
            }
            // AGENT-BRIDGE (r9): "Clean up now" — one sync that also deletes originals already verified on the phone.
            XButton(
                stringResource(R.string.bridge_clean_now),
                {
                    cleanRequested = true
                    controller.syncGallery(cleanVerified = true)
                },
                Modifier.fillMaxWidth(),
                enabled = glasses.ready && !glasses.syncing,
                tone = Tone.Ghost,
            )
            Text(
                stringResource(R.string.bridge_clean_now_sub),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            // AGENT-BRIDGE (r9): progress is the shared syncStatus; the last line ends with "released N".
            if ((glasses.syncing || cleanRequested) && glasses.syncStatus != SyncState.Idle) {
                val syncText = formatSyncState(context, glasses.syncStatus)
                if (syncText != null) Text(
                    syncText,
                    Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall,
                    color = if (glasses.syncStatus is SyncState.Failed) c.rec else c.muted,
                )
            }

            HorizontalDivider(Modifier.padding(top = 10.dp), color = c.line, thickness = 1.dp)
            SectionLabel(stringResource(R.string.bridge_section_voice))
            Text(
                stringResource(R.string.bridge_voice_assistant),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.labelLarge, color = c.text,
            )
            Segmented(
                listOf(stringResource(R.string.bridge_voice_agent), stringResource(R.string.bridge_voice_gemini)),
                selected = if (voiceAssistant == BridgeSettings.VOICE_GEMINI) 1 else 0,
                onSelect = { index ->
                    voiceAssistant = if (index == 0) BridgeSettings.VOICE_AGENT else BridgeSettings.VOICE_GEMINI
                    settings.voiceAssistant = voiceAssistant
                    refresh()
                    snack(context.getString(if (index == 0) R.string.bridge_msg_voice_agent else R.string.bridge_msg_voice_gemini))
                },
            )
            Text(
                stringResource(R.string.bridge_voice_hint),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            XTextField(
                webhookUrlText,
                { value -> webhookUrlText = value.trim(); settings.webhookUrl = webhookUrlText },
                stringResource(R.string.bridge_voice_webhook_url),
                mono = true, placeholder = "https://…",
            )
            Text(
                stringResource(R.string.bridge_voice_webhook_url_hint),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            XTextField(
                webhookSecretText,
                { value -> webhookSecretText = value; settings.webhookSecret = value },
                stringResource(R.string.bridge_voice_webhook_secret),
                password = true,
            )
            Text(
                stringResource(R.string.bridge_voice_webhook_secret_hint),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
            XLink(
                if (advanced) stringResource(R.string.bridge_voice_advanced_hide) else stringResource(R.string.bridge_voice_advanced),
                { advanced = !advanced },
            )
            if (advanced) {
                ListGroup {
                    row {
                        SwitchRow(
                            stringResource(R.string.bridge_voice_chain_title),
                            stringResource(R.string.bridge_voice_chain_sub),
                            checked = voiceChain,
                            onChange = { on ->
                                voiceChain = on
                                settings.voiceChain = on
                                refresh()
                                snack(context.getString(if (on) R.string.bridge_msg_chain_on else R.string.bridge_msg_chain_off))
                            },
                        )
                    }
                }
                XTextField(
                    silenceText, { value -> silenceText = value.filter { it.isDigit() } },
                    stringResource(R.string.bridge_voice_silence_ms), mono = true, keyboardType = KeyboardType.Number,
                )
                XTextField(
                    maxSecondsText, { value -> maxSecondsText = value.filter { it.isDigit() } },
                    stringResource(R.string.bridge_voice_max_seconds), mono = true, keyboardType = KeyboardType.Number,
                )
                // AGENT-BRIDGE: user-tunable VAD threshold (BridgeSettings.voiceRmsThreshold, default 20.0).
                XTextField(
                    thresholdText, { value -> thresholdText = value.filter { it.isDigit() || it == '.' } },
                    stringResource(R.string.bridge_voice_rms_threshold), mono = true, keyboardType = KeyboardType.Decimal,
                )
                Text(
                    stringResource(R.string.bridge_voice_rms_threshold_hint),
                    Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
                )
                XButton(stringResource(R.string.bridge_voice_save_advanced), {
                    val ms = silenceText.trim().toIntOrNull()
                    val seconds = maxSecondsText.trim().toIntOrNull()
                    val threshold = thresholdText.trim().toDoubleOrNull()
                    if (ms == null || ms < 200) {
                        snack(context.getString(R.string.bridge_msg_silence_min))
                    } else if (seconds == null || seconds !in 1..600) {
                        snack(context.getString(R.string.bridge_msg_max_length))
                    } else if (threshold == null || !threshold.isFinite() || threshold <= 0.0) {
                        snack(context.getString(R.string.bridge_msg_threshold))
                    } else {
                        settings.voiceSilenceMs = ms
                        settings.voiceMaxSeconds = seconds
                        settings.voiceRmsThreshold = threshold
                        refresh()
                        snack(context.getString(R.string.bridge_msg_timing_saved))
                    }
                }, Modifier.fillMaxWidth(), tone = Tone.Ghost)
            }

            SectionLabel(stringResource(R.string.bridge_section_connect))
            Text(
                stringResource(R.string.bridge_connect_hint, activePort),
                Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
        }
    }

    if (confirmRegen) XSheet({ confirmRegen = false }, stringResource(R.string.bridge_regen_title)) {
        Text(
            stringResource(R.string.bridge_regen_body),
            style = MaterialTheme.typography.bodyMedium, color = Xiao.colors.muted,
        )
        XButton(stringResource(R.string.bridge_regen_confirm), {
            settings.token = UUID.randomUUID().toString()
            val wasRunning = AgentBridge.running
            if (wasRunning) AgentBridge.restart(context)
            confirmRegen = false
            reveal = false
            refresh()
            snack(context.getString(if (wasRunning) R.string.bridge_msg_token_generated_restarted else R.string.bridge_msg_token_generated))
        }, Modifier.fillMaxWidth(), tone = Tone.Stop, big = true)
        XLink(stringResource(R.string.bridge_cancel), { confirmRegen = false })
    }
}

/** First 4 + last 4 characters, the middle masked. */
private fun maskToken(token: String, empty: String): String = when {
    token.isEmpty() -> empty
    token.length <= 8 -> "•".repeat(token.length)
    else -> token.take(4) + "•".repeat(8) + token.takeLast(4)
}
