package wtf.mahdi.glassesconnect.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.UiState
import wtf.mahdi.glassesconnect.protocol.GlassesSettings
import wtf.mahdi.glassesconnect.protocol.SyncState
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.splitNote

val LocalController = staticCompositionLocalOf<GlassesController> { error("No GlassesController") }

/** One snackbar message from a ViewModel: string resource + args (resolved in the Composable), or text the controller already localized. */
sealed interface UiMessage {
    data class Res(@StringRes val res: Int, val args: List<Any> = emptyList()) : UiMessage
    data class Text(val text: String) : UiMessage
}

/** Screen ViewModel over the process-wide [GlassesController]. [messages] go to the app snackbar. */
abstract class ControllerViewModel(protected val c: GlassesController) : ViewModel() {
    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages: Flow<UiMessage> = _messages.receiveAsFlow()
    protected fun message(@StringRes res: Int, vararg args: Any) { _messages.trySend(UiMessage.Res(res, args.toList())) }
    /** Shows text the controller already localized (e.g. a crop status stored in UiState). */
    protected fun messageText(text: String) { _messages.trySend(UiMessage.Text(text)) }
    /** Snack for a structured sync state (Done / Failed); Idle and Working are not snack-worthy. */
    protected fun message(state: SyncState) = when (state) {
        SyncState.Idle, is SyncState.Working -> Unit
        is SyncState.Done -> message(state.res, *state.args.toTypedArray())
        is SyncState.Failed -> message(R.string.sync_failed, state.detail)
    }

    protected fun <T> derive(f: (UiState) -> T): StateFlow<T> =
        c.ui.map(f).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), f(c.ui.value))

    /**
     * Writes one setting at once (no Apply step): edit, send the group, wait for the re-read (the controller
     * reads all settings ~0.8 s after a write) and report whether the glasses kept the new value.
     */
    fun writeSetting(group: GlassesSettings.Group, item: GlassesSettings.Item, value: Long) {
        if (!c.ui.value.ready) return message(R.string.common_msg_connect_first)
        c.editSetting(group, item, value)
        c.applySettings(group)
        val name = splitNote(c.appContext.getString(item.label)).first
        viewModelScope.launch {
            val reread = withTimeoutOrNull(5_000) { c.ui.first { it.settingsDirty.isEmpty() && it.settings != null } }
            when {
                reread == null -> message(R.string.common_msg_no_reply)
                GlassesSettings.get(reread.settings!!, group, item) == value -> message(R.string.common_msg_saved_name, name)
                else -> message(R.string.common_msg_kept_old, name)
            }
        }
    }
}

/** Shows a ViewModel's [ControllerViewModel.messages] in the snackbar. */
@Composable
fun CollectMessages(vm: ControllerViewModel) {
    val snack = LocalSnack.current
    val context = LocalContext.current
    LaunchedEffect(vm) { vm.messages.collect { m -> snack(when (m) {
        is UiMessage.Res -> context.getString(m.res, *m.args.toTypedArray())
        is UiMessage.Text -> m.text
    }) } }
}
