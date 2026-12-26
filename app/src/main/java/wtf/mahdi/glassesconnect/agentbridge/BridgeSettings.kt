package wtf.mahdi.glassesconnect.agentbridge

import android.content.Context
import java.util.UUID

/**
 * Settings of the local MCP bridge, stored in SharedPreferences("agentbridge").
 *
 * Defaults: [enabled] true, a random bearer [token] generated on first launch, [port] 8787,
 * [releaseEnabled] false (deleting media from the glasses is opt-in) and the
 * [releaseMinAgeMinutes] guard (files younger than this are never released).
 */
class BridgeSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    init {
        if (!prefs.contains(KEY_TOKEN)) {
            prefs.edit().putString(KEY_TOKEN, UUID.randomUUID().toString()).apply()
        }
    }

    /** Whether the bridge should run at all; read once when [GlassesService] starts it. */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /** Bearer token required by every request; a random UUID until changed. */
    var token: String
        get() = prefs.getString(KEY_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TOKEN, value).apply()

    /** TCP port for `POST /mcp` and `GET /files`; 0 picks a free port. */
    var port: Int
        get() = prefs.getInt(KEY_PORT, 8787)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    /** Opt-in switch for glasses_release_files (deletes files from the glasses). False by default. */
    var releaseEnabled: Boolean
        get() = prefs.getBoolean(KEY_RELEASE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_RELEASE_ENABLED, value).apply()

    /**
     * glasses_release_files skips files whose DATE_TAKEN/DATE_ADDED is younger than this many minutes,
     * so a file that was just captured or synced is never deleted from the glasses.
     */
    var releaseMinAgeMinutes: Int
        get() = prefs.getInt(KEY_RELEASE_MIN_AGE_MINUTES, 30)
        set(value) = prefs.edit().putInt(KEY_RELEASE_MIN_AGE_MINUTES, value).apply()

    private companion object {
        const val NAME = "agentbridge"
        const val KEY_ENABLED = "enabled"
        const val KEY_TOKEN = "token"
        const val KEY_PORT = "port"
        const val KEY_RELEASE_ENABLED = "release_enabled"
        const val KEY_RELEASE_MIN_AGE_MINUTES = "release_min_age_minutes"
    }
}
