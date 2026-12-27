package wtf.mahdi.glassesconnect.protocol

import androidx.annotation.StringRes
import wtf.mahdi.glassesconnect.R

/**
 * SystemProtos.SystemSetting: read with System id 14 (f34 Request {items bitmask}), reply and write (id 15) carry System f35.
 * Value meanings from the official settings UI (MiWearSettingFragment, GestureSettingFragment, *DialogKt).
 * Numbers without labels (gestures, wear, eye tracking, ...) are never set by the official app; meanings unknown.
 * Edits are applied to the raw bytes read from the glasses, so unknown fields survive a write.
 *
 * r10: labels, group titles and choice option labels are string resource ids (resolved by the UI layer);
 * the protocol values (field paths, numeric choices) are unchanged.
 */
object GlassesSettings {
    sealed interface Kind
    data object Bool : Kind
    data class Number(val min: Long = 0, val max: Long = 255) : Kind
    data class Choice(val options: Map<Long, Int>) : Kind

    /** [path] is relative to the group message; [signed] marks int32 fields; [readOnly] shows the item without editing. */
    data class Item(val path: List<Int>, @StringRes val label: Int, val kind: Kind, val signed: Boolean = false, val readOnly: Boolean = false)
    data class Group(val field: Int, val bit: Int, @StringRes val title: Int, val items: List<Item>)

    const val SYSTEM_FIELD = 35
    /** 0 = unsupported (official app hides the item), 1 = on, 2 = off. */
    private val onOff = Choice(mapOf(1L to R.string.gsd_opt_on, 2L to R.string.gsd_opt_off))

    val groups: List<Group> = listOf(
        Group(5, 16, R.string.gsd_group_indicator_light, listOf(
            Item(listOf(1), R.string.gsd_brightness, Choice(mapOf(4L to R.string.gsd_opt_lower, 1L to R.string.gsd_opt_low, 2L to R.string.gsd_opt_middle, 3L to R.string.gsd_opt_high))),
            Item(listOf(2), R.string.gsd_lower_level_supported, Number(), readOnly = true),
            Item(listOf(3), R.string.gsd_charging_light, onOff, signed = true),
        )),
        Group(6, 32, R.string.gsd_group_ai_assistant, listOf(
            Item(listOf(1), R.string.gsd_voice_wake, Bool),
            Item(listOf(2), R.string.gsd_camera_access, Bool),
            Item(listOf(3), R.string.gsd_collab_wake, Bool),
            Item(listOf(4), R.string.gsd_supported_tones, Number(), readOnly = true),
            Item(listOf(5), R.string.gsd_voice_tone, Choice(mapOf(1L to R.string.gsd_opt_suger, 2L to R.string.gsd_opt_pomelo))),
            Item(listOf(6), R.string.gsd_eye_tracking, Number(-1, 255), signed = true),
        )),
        Group(7, 64, R.string.gsd_group_media, listOf(
            Item(listOf(1), R.string.gsd_shooting_mode, Choice(mapOf(1L to R.string.gsd_opt_shoot_tap_photo, 2L to R.string.gsd_opt_shoot_tap_video))),
            Item(listOf(2), R.string.gsd_video_duration, Choice(mapOf(15L to R.string.gsd_opt_dur_15, 60L to R.string.gsd_opt_dur_60, 120L to R.string.gsd_opt_dur_120, 180L to R.string.gsd_opt_dur_180, 300L to R.string.gsd_opt_dur_300, 600L to R.string.gsd_opt_dur_600, 1200L to R.string.gsd_opt_dur_1200, 1800L to R.string.gsd_opt_dur_1800, 2400L to R.string.gsd_opt_dur_2400))),
            Item(listOf(3), R.string.gsd_auto_sync, Bool),
            Item(listOf(4), R.string.gsd_mic_pickup, Choice(mapOf(1L to R.string.gsd_opt_all_directions, 2L to R.string.gsd_opt_forward))),
            Item(listOf(5), R.string.gsd_overheat_protection, Choice(mapOf(1L to R.string.gsd_opt_on, 2L to R.string.gsd_opt_off_risky))),
            Item(listOf(6), R.string.gsd_shield_reminder, onOff),
            Item(listOf(7), R.string.gsd_hint_volume, Choice(mapOf(1L to R.string.gsd_opt_auto, 2L to R.string.gsd_opt_high, 3L to R.string.gsd_opt_middle, 4L to R.string.gsd_opt_low))),
            Item(listOf(8), R.string.gsd_record_gesture, Choice(mapOf(1L to R.string.gsd_opt_two_finger_tap, 2L to R.string.gsd_opt_two_finger_hold, 3L to R.string.gsd_opt_none))),
            Item(listOf(9), R.string.gsd_preview_on_watch, Number()),
            Item(listOf(10), R.string.gsd_live_photo, Number()),
            Item(listOf(11), R.string.gsd_ratio_quality, Number()),
            Item(listOf(12), R.string.gsd_slow_motion_duration, Number(0, 3600)),
            Item(listOf(13), R.string.gsd_exercise_delay_duration, Number(0, 3600)),
        )),
        Group(8, 128, R.string.gsd_group_headset, listOf(
            Item(listOf(1), R.string.gsd_wear_detection, Bool),
            Item(listOf(2), R.string.gsd_adaptive_volume, Bool),
            Item(listOf(3), R.string.gsd_prevent_sound_leak, Bool),
            Item(listOf(4), R.string.gsd_music_control, Choice(mapOf(1L to R.string.gsd_opt_single_tap, 2L to R.string.gsd_opt_double_tap))),
            Item(listOf(5), R.string.gsd_sound_effect, Number()),
        )),
        Group(9, 256, R.string.gsd_group_ota, listOf(
            Item(listOf(1), R.string.gsd_silent_update, Bool),
            Item(listOf(2, 1), R.string.gsd_auto_download, Bool),
            Item(listOf(2, 2), R.string.gsd_auto_upgrade, Bool),
        )),
        Group(10, 512, R.string.gsd_group_gestures, listOf(
            Item(listOf(1, 1), R.string.gsd_touch_tap, Number()),
            Item(listOf(1, 2), R.string.gsd_touch_double_tap, Number()),
            Item(listOf(1, 3), R.string.gsd_touch_triple_tap, Number()),
            Item(listOf(1, 4), R.string.gsd_touch_long_press, Number()),
            Item(listOf(1, 5), R.string.gsd_touch_swipe_back_front, Number()),
            Item(listOf(1, 6), R.string.gsd_touch_swipe_front_back, Number()),
            Item(listOf(1, 7), R.string.gsd_touch_two_finger_tap, Number()),
            Item(listOf(1, 8), R.string.gsd_touch_two_finger_long_press, Number()),
            Item(listOf(2, 1), R.string.gsd_button_short_press, Number()),
            Item(listOf(2, 2), R.string.gsd_button_long_press, Number()),
        )),
        Group(1, 1, R.string.gsd_group_notifications, listOf(
            Item(listOf(1), R.string.gsd_auto_screen, Number(-1, 255), signed = true),
            Item(listOf(2), R.string.gsd_only_lock_screen, Number(-1, 255), signed = true),
            Item(listOf(3), R.string.gsd_only_when_worn, Number(-1, 255), signed = true),
            Item(listOf(4), R.string.gsd_wrist_drop, Number(-1, 255), signed = true),
        )),
        Group(2, 2, R.string.gsd_group_dnd, listOf(Item(listOf(1), R.string.gsd_sync_with_phone, Bool))),
        Group(3, 4, R.string.gsd_group_wear, listOf(
            Item(listOf(1), R.string.gsd_wear_mode, Number(-1, 255), signed = true),
            Item(listOf(2, 1), R.string.gsd_power_mode, Number(-1, 255), signed = true),
        )),
        Group(4, 8, R.string.gsd_group_disconnect, listOf(Item(listOf(1), R.string.gsd_alert, Bool))),
    )

    val allBits = groups.sumOf { it.bit }

    fun request(bits: Int = allBits): ByteArray = GlassesCommands.system(14, Proto.encode { message(34) { uint(1, bits) } })

    /** Write sends one group only, like the official SetMediaSetting (only mediaSetting is set). */
    fun write(group: Group, setting: ByteArray): ByteArray {
        val sub = Proto.bytes(Proto.decode(setting), group.field) ?: byteArrayOf()
        return GlassesCommands.system(15, Proto.encode { message(SYSTEM_FIELD) { bytes(group.field, sub) } })
    }

    /** SystemSetting bytes from a type 2 / id 14 reply, else null. */
    fun parse(packet: ByteArray): ByteArray? = runCatching {
        val envelope = Proto.decode(packet)
        if (Proto.scalar(envelope, 1) != 2L || Proto.scalar(envelope, 2) != 14L) return null
        Proto.bytes(Proto.decode(Proto.bytes(envelope, 4) ?: return null), SYSTEM_FIELD)
    }.getOrNull()

    fun get(setting: ByteArray, group: Group, item: Item): Long? {
        var fields = Proto.decode(setting)
        val path = listOf(group.field) + item.path
        for (n in path.dropLast(1)) fields = Proto.decode(Proto.bytes(fields, n) ?: return null)
        val raw = Proto.scalar(fields, path.last()) ?: return null
        return if (item.signed) raw.toInt().toLong() else raw
    }

    fun set(setting: ByteArray, group: Group, item: Item, value: Long): ByteArray =
        setPath(setting, listOf(group.field) + item.path, value)

    private fun setPath(message: ByteArray, path: List<Int>, value: Long): ByteArray {
        val fields = Proto.decode(message)
        val n = path.first()
        val replacement = if (path.size == 1) Proto.Field(n, 0, value)
            else Proto.Field(n, 2, data = setPath(Proto.bytes(fields, n) ?: byteArrayOf(), path.drop(1), value))
        val index = fields.indexOfLast { it.number == n }
        val updated = if (index < 0) fields + replacement
            else fields.filterIndexed { i, f -> f.number != n || i == index }.map { if (it.number == n) replacement else it }
        return Proto.encode { updated.forEach { field(it) } }
    }
}
