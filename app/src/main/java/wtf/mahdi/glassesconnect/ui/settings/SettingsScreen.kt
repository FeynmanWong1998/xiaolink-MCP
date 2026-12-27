package wtf.mahdi.glassesconnect.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import wtf.mahdi.glassesconnect.ui.components.LocalSnack
import wtf.mahdi.glassesconnect.ui.components.XIcon
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.StateFlow
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.protocol.GlassesSettings
import wtf.mahdi.glassesconnect.protocol.Proto
import wtf.mahdi.glassesconnect.ui.CollectMessages
import wtf.mahdi.glassesconnect.ui.ControllerViewModel
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.ChoiceSheet
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.ListGroup
import wtf.mahdi.glassesconnect.ui.components.ListRow
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.components.SwitchRow
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.components.XTextField
import wtf.mahdi.glassesconnect.ui.components.splitNote
import wtf.mahdi.glassesconnect.ui.theme.Xiao

data class SettingsUi(val setting: ByteArray?, val ready: Boolean, val address: String)

/** Glasses settings (System id 14 read / id 15 write). Each change is written at once; see [ControllerViewModel.writeSetting]. */
class SettingsViewModel(c: GlassesController) : ControllerViewModel(c) {
    val state: StateFlow<SettingsUi> = derive { SettingsUi(it.settings, it.ready, it.address) }
    fun read() { if (c.ui.value.ready) { c.readSettings(); message(R.string.set_msg_reading) } else message(R.string.common_msg_connect_first) }
    fun loadOnce() { if (c.ui.value.ready && c.ui.value.settings == null) c.readSettings() }
}

private sealed interface Edit {
    val group: GlassesSettings.Group; val item: GlassesSettings.Item
    data class Pick(override val group: GlassesSettings.Group, override val item: GlassesSettings.Item) : Edit
    data class Num(override val group: GlassesSettings.Group, override val item: GlassesSettings.Item) : Edit
}

/** Choice with exactly On/Off (1/2, 0 = unsupported) shows as a switch. */
private fun GlassesSettings.Kind.isOnOff() = this is GlassesSettings.Choice && options == mapOf(1L to R.string.gsd_opt_on, 2L to R.string.gsd_opt_off)

@Composable
fun SettingsScreen() {
    val controller = LocalController.current
    val vm = viewModel { SettingsViewModel(controller) }
    CollectMessages(vm)
    val ui by vm.state.collectAsStateWithLifecycle()
    val nav = LocalNav.current
    val c = Xiao.colors
    val clipboard = LocalClipboardManager.current
    val snack = LocalSnack.current
    val context = LocalContext.current
    val languageRequires13 = stringResource(R.string.set_language_requires_android13)
    var languageOpen by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<Edit?>(null) }
    LaunchedEffect(ui.ready) { vm.loadOnce() }
    val languageChoice = runCatching {
        val tags = if (Build.VERSION.SDK_INT >= 33) context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.toLanguageTags().orEmpty() else ""
        when {
            tags.startsWith("zh") -> 2
            tags.startsWith("en") -> 1
            else -> 0
        }
    }.getOrDefault(0)
    val setting = ui.setting

    Column(Modifier.fillMaxSize()) {
        AppBar(stringResource(R.string.set_title), onBack = nav::back) { IconBtn(R.drawable.ic_refresh, stringResource(R.string.set_read_from_glasses), vm::read, enabled = ui.ready) }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel(stringResource(R.string.set_section_device))
            ListGroup {
                row {
                    // Bluetooth MAC of the paired glasses (also the bind "mac"/"randomMac"); tap to copy for reuse.
                    ListRow(stringResource(R.string.set_bluetooth_mac), ui.address.ifEmpty { stringResource(R.string.set_no_glasses_selected) }, R.drawable.ic_bluetooth, monoSubtitle = true,
                        enabled = ui.address.isNotEmpty(), onClick = {
                            clipboard.setText(AnnotatedString(ui.address)); snack(context.getString(R.string.set_msg_mac_copied))
                        }, trailing = { if (ui.address.isNotEmpty()) XIcon(R.drawable.ic_content_copy, tint = c.muted, size = 20.dp) })
                }
            }
            ListGroup {
                row {
                    ListRow(stringResource(R.string.set_language), value = when (languageChoice) {
                        1 -> stringResource(R.string.set_language_english)
                        2 -> stringResource(R.string.set_language_chinese)
                        else -> stringResource(R.string.set_language_system)
                    }, onClick = { languageOpen = true })
                }
            }
            if (!ui.ready) XCard(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.set_connect_to_change), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = c.muted)
            }
            if (setting == null) {
                if (ui.ready) Text(stringResource(R.string.set_reading_settings), Modifier.padding(8.dp), color = c.muted)
                return@Column
            }
            val decoded = remember(setting) { runCatching { Proto.decode(setting) }.getOrNull() }
            val (reported, missing) = SettingsFormat.ordered.partition { g -> decoded?.let { Proto.bytes(it, g.field) != null } == true }
            reported.forEach { g ->
                SectionLabel(SettingsFormat.title(g))
                ListGroup {
                    g.items.forEach { item ->
                        val v = GlassesSettings.get(setting, g, item)
                        row {
                            val (title, note) = splitNote(stringResource(item.label))
                            when {
                                SettingsFormat.readOnly(item) -> ListRow(title, note, value = SettingsFormat.value(item, v), trailing = {})
                                item.kind == GlassesSettings.Bool -> SwitchRow(title, note, v == 1L, enabled = ui.ready) { vm.writeSetting(g, item, if (it) 1 else 0) }
                                item.kind.isOnOff() && v != 0L -> SwitchRow(title, note, v == 1L, enabled = ui.ready) { vm.writeSetting(g, item, if (it) 1 else 2) }
                                item.kind is GlassesSettings.Choice -> ListRow(title, SettingsFormat.value(item, v), enabled = ui.ready, onClick = { edit = Edit.Pick(g, item) })
                                else -> ListRow(title, note ?: stringResource(R.string.set_raw_value), value = v?.toString() ?: stringResource(R.string.set_not_set), enabled = ui.ready, onClick = { edit = Edit.Num(g, item) })
                            }
                        }
                    }
                }
            }
            if (missing.isNotEmpty()) {
                val missingTitles = missing.map { SettingsFormat.title(it) }
                Text(stringResource(R.string.set_not_reported, missingTitles.joinToString()),
                    Modifier.padding(horizontal = 6.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = c.muted)
            }
        }
    }

    if (languageOpen) LanguageSheet(languageChoice, onPick = { picked ->
        languageOpen = false
        val choice = picked.toInt()
        if (Build.VERSION.SDK_INT < 33) {
            if (choice != 0) snack(languageRequires13)
        } else {
            runCatching {
                val lm = context.getSystemService(android.app.LocaleManager::class.java) ?: return@runCatching
                lm.applicationLocales = when (choice) {
                    1 -> android.os.LocaleList.forLanguageTags("en")
                    2 -> android.os.LocaleList.forLanguageTags("zh-CN")
                    else -> android.os.LocaleList.getEmptyLocaleList()
                }
            }
        }
    }, onDismiss = { languageOpen = false })

    val s = setting ?: return
    when (val e = edit) {
        is Edit.Pick -> {
            val current = GlassesSettings.get(s, e.group, e.item)
            ChoiceSheet(splitNote(stringResource(e.item.label)).first, SettingsFormat.options(e.item.kind as GlassesSettings.Choice, current), current,
                onPick = { vm.writeSetting(e.group, e.item, it); edit = null }, onDismiss = { edit = null })
        }
        is Edit.Num -> NumberSheet(e, GlassesSettings.get(s, e.group, e.item), onSave = { vm.writeSetting(e.group, e.item, it); edit = null }) { edit = null }
        null -> Unit
    }
}

@Composable
private fun NumberSheet(e: Edit, current: Long?, onSave: (Long) -> Unit, onDismiss: () -> Unit) {
    val kind = e.item.kind as GlassesSettings.Number
    var text by remember { mutableStateOf(current?.toString().orEmpty()) }
    val value = text.toLongOrNull()?.takeIf { it in kind.min..kind.max }
    XSheet(onDismiss, splitNote(stringResource(e.item.label)).first) {
        Text(stringResource(R.string.set_raw_value_hint, kind.min, kind.max),
            style = MaterialTheme.typography.bodySmall, color = Xiao.colors.warn)
        XTextField(text, { text = it }, stringResource(R.string.set_value), mono = true, keyboardType = KeyboardType.Number)
        XButton(stringResource(R.string.set_write_to_glasses), { value?.let(onSave) }, Modifier.fillMaxWidth(), enabled = value != null && value != current, big = true)
    }
}

@Composable
private fun LanguageSheet(selected: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) = ChoiceSheet(
    stringResource(R.string.set_language),
    listOf(
        0L to stringResource(R.string.set_language_system),
        1L to stringResource(R.string.set_language_english),
        2L to stringResource(R.string.set_language_chinese),
    ),
    selected.toLong(),
    onPick = { onPick(it.toInt()) },
    onDismiss = onDismiss,
)
