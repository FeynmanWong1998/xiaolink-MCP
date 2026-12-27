package wtf.mahdi.glassesconnect.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.protocol.GlassesSettings

/** Display helpers over [GlassesSettings]: resolve the resource ids into localized text. */
object SettingsFormat {
    fun group(field: Int) = GlassesSettings.groups.first { it.field == field }
    fun item(field: Int, vararg path: Int) = group(field).let { g -> g to g.items.first { it.path == path.toList() } }

    /** Glasses settings used on the Device tab. Fields/paths from GlassesSettings.groups. */
    val shootingMode get() = item(7, 1)
    val videoDuration get() = item(7, 2)
    val voiceWake get() = item(6, 1)

    /** Screen order and friendlier titles; unknown groups follow in protocol order. */
    private val order = listOf(7, 6, 8, 5, 9, 10, 1, 2, 3, 4)
    private val titles = mapOf(7 to R.string.gsd_title_camera, 8 to R.string.gsd_title_audio)
    val ordered get() = GlassesSettings.groups.sortedBy { order.indexOf(it.field).let { i -> if (i < 0) 99 else i } }

    @Composable
    fun title(g: GlassesSettings.Group) = stringResource(titles[g.field] ?: g.title)

    @Composable
    fun options(kind: GlassesSettings.Choice, current: Long?): List<Pair<Long, String>> =
        (kind.options.keys + listOfNotNull(current)).distinct().map { it to (kind.options[it]?.let { res -> stringResource(res) } ?: stringResource(R.string.gsd_raw, it)) }

    @Composable
    fun value(item: GlassesSettings.Item, v: Long?): String = when {
        v == null -> stringResource(R.string.gsd_not_set)
        item.kind is GlassesSettings.Choice -> (item.kind as GlassesSettings.Choice).options[v]?.let { stringResource(it) } ?: stringResource(R.string.gsd_raw, v)
        item.kind == GlassesSettings.Bool -> if (v == 1L) stringResource(R.string.gsd_opt_on) else stringResource(R.string.gsd_opt_off)
        else -> v.toString()
    }

    /** Items the official app shows but never writes (voice-tone count, brightness support). */
    fun readOnly(item: GlassesSettings.Item) = item.readOnly
}
