package wtf.mahdi.glassesconnect.ui.more

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.StateFlow
import wtf.mahdi.glassesconnect.BuildConfig
import wtf.mahdi.glassesconnect.CropSpec
import wtf.mahdi.glassesconnect.ui.gallery.CropSheet
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.connectionStateText
import wtf.mahdi.glassesconnect.ui.ControllerViewModel
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.Route
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.ListRow
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.theme.Xiao

data class MoreState(val ready: Boolean, val connecting: Boolean, val state: String, val signedIn: Boolean, val user: String,
                     val hasKey: Boolean, val logLines: Int, val hasToken: Boolean, val cropOnSync: CropSpec?)

class MoreViewModel(c: GlassesController) : ControllerViewModel(c) {
    val state: StateFlow<MoreState> = derive {
        MoreState(it.ready, it.connecting, it.state, it.cloud.signedIn, it.cloud.user, it.aiSettings.key.isNotBlank(), it.log.size, it.token.isNotBlank(), it.cropOnSync)
    }
    fun setCropOnSync(spec: CropSpec?) {
        c.setCropOnSync(spec)
        if (spec == null) message(R.string.more_msg_crop_off) else message(R.string.more_msg_crop_copy, spec.label)
    }
    fun toggleConnection() = if (state.value.ready || state.value.connecting) { c.disconnect(); message(R.string.more_msg_disconnected) } else c.connect()
}

@Composable
fun MoreScreen() {
    val controller = LocalController.current
    val vm = viewModel { MoreViewModel(controller) }
    CollectMessages(vm)
    val st by vm.state.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    var cropSheet by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current

    Column(Modifier.fillMaxSize()) {
        AppBar(stringResource(R.string.more_title))
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel(stringResource(R.string.more_section_glasses))
            ListGroup {
                row { ListRow(stringResource(R.string.more_glasses_settings), stringResource(R.string.more_glasses_settings_sub), R.drawable.ic_tune, onClick = { nav.go(Route.Settings) }) }
                row { ListRow(stringResource(R.string.more_live_stream), stringResource(R.string.more_live_stream_sub), R.drawable.ic_sensors, onClick = { nav.go(Route.Stream) }) }
            }
            SectionLabel(stringResource(R.string.more_section_app))
            ListGroup {
                row {
                    ListRow(stringResource(R.string.more_connection), if (st.signedIn) stringResource(R.string.more_xiaomi_account, st.user) else if (st.hasToken) stringResource(R.string.more_key_saved) else stringResource(R.string.more_not_set_up),
                        R.drawable.ic_link, onClick = { nav.go(Route.Onboarding()) })
                }
                row {
                    ListRow(if (st.ready || st.connecting) stringResource(R.string.more_disconnect) else stringResource(R.string.more_connect), connectionStateText(context, st.state), R.drawable.ic_bluetooth,
                        enabled = st.hasToken, onClick = vm::toggleConnection, trailing = {})
                }
                row {
                    ListRow(stringResource(R.string.more_crop_on_sync), stringResource(R.string.more_crop_on_sync_sub), R.drawable.ic_crop,
                        value = st.cropOnSync?.label ?: stringResource(R.string.more_off), onClick = { cropSheet = true })
                }
                row { ListRow("Gemini", if (st.hasKey) stringResource(R.string.more_gemini_sub) else stringResource(R.string.more_gemini_no_key), R.drawable.ic_auto_awesome, onClick = { nav.go(Route.AiSettings) }) }
                row { ListRow(stringResource(R.string.bridge_name), stringResource(R.string.more_agent_bridge_sub), R.drawable.ic_data_object, onClick = { nav.go(Route.Bridge) }) } // AGENT-BRIDGE: Agent Bridge (MCP) settings
            }
            SectionLabel(stringResource(R.string.more_section_developer))
            ListGroup {
                row { ListRow(stringResource(R.string.more_log), stringResource(R.string.more_log_sub, st.logLines), R.drawable.ic_receipt_long, onClick = { nav.go(Route.Developer(0)) }) }
                row { ListRow(stringResource(R.string.more_commands), stringResource(R.string.more_commands_sub), R.drawable.ic_terminal, onClick = { nav.go(Route.Developer(1)) }) }
                row { ListRow(stringResource(R.string.more_roadmap), stringResource(R.string.more_roadmap_sub), R.drawable.ic_checklist, onClick = { nav.go(Route.Developer(2)) }) }
            }
            Text(stringResource(R.string.more_version, BuildConfig.VERSION_NAME), Modifier.fillMaxWidth().padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = Xiao.colors.muted, textAlign = TextAlign.Center)
        }
    }
    if (cropSheet) CropSheet(
        stringResource(R.string.more_crop_on_sync), initial = st.cropOnSync, action = stringResource(R.string.more_save),
        onApply = { vm.setCropOnSync(it); cropSheet = false }, onDismiss = { cropSheet = false },
        note = stringResource(R.string.more_crop_on_sync_note),
        toggle = stringResource(R.string.more_crop_toggle),
    )
}
