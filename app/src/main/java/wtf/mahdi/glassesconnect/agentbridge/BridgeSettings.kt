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
     * AGENT-BRIDGE (r8): auto-clean (official app behaviour) — when true, the sync loop deletes each
     * glasses original right after its download passed the MD5 check and was saved on the phone.
     * False by default (upstream behaviour: nothing is ever deleted from the glasses).
     */
    var autoRelease: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RELEASE, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RELEASE, value).apply()

    /**
     * glasses_release_files skips files whose DATE_TAKEN/DATE_ADDED is younger than this many minutes,
     * so a file that was just captured or synced is never deleted from the glasses.
     * AGENT-BRIDGE (r8): this guard belongs to the manual cleanup tool only; auto-clean
     * ([autoRelease]) deletes as soon as the synced copy is verified.
     */
    var releaseMinAgeMinutes: Int
        get() = prefs.getInt(KEY_RELEASE_MIN_AGE_MINUTES, 30)
        set(value) = prefs.edit().putInt(KEY_RELEASE_MIN_AGE_MINUTES, value).apply()

    /**
     * Who handles an AIVS wake-up: [VOICE_AGENT] = the Agent Bridge voice turn (capture + webhook POST),
     * [VOICE_GEMINI] = the built-in Gemini Live assistant. Default: Gemini (upstream behavior unchanged;
     * Agent is opt-in per device from the Agent Bridge screen).
     */
    var voiceAssistant: String
        get() = prefs.getString(KEY_VOICE_ASSISTANT, VOICE_GEMINI).orEmpty().ifBlank { VOICE_GEMINI }
        set(value) = prefs.edit().putString(KEY_VOICE_ASSISTANT, value).apply()

    /** Full webhook URL a voice turn is POSTed to (entered on the Agent Bridge screen); empty = no POST. */
    var webhookUrl: String
        get() = prefs.getString(KEY_WEBHOOK_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_WEBHOOK_URL, value).apply()

    /** HMAC-SHA256 secret for X-Webhook-Signature-V2: hex(hmac(secret, "<timestamp>." + body)). */
    var webhookSecret: String
        get() = prefs.getString(KEY_WEBHOOK_SECRET, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_WEBHOOK_SECRET, value).apply()

    /** Trailing silence (ms) that ends a voice turn. */
    var voiceSilenceMs: Int
        get() = prefs.getInt(KEY_VOICE_SILENCE_MS, 2500)
        set(value) = prefs.edit().putInt(KEY_VOICE_SILENCE_MS, value).apply()

    /** Hard upper bound (seconds) of one voice capture. */
    var voiceMaxSeconds: Int
        get() = prefs.getInt(KEY_VOICE_MAX_SECONDS, 120)
        set(value) = prefs.edit().putInt(KEY_VOICE_MAX_SECONDS, value).apply()

    /**
     * Chain capture windows: when the glasses close their ~5 s microphone window after voiced
     * audio, wake them again (aivsWake) and keep collecting; the segments become one WAV.
     * False restores the single-window behaviour.
     */
    var voiceChain: Boolean
        get() = prefs.getBoolean(KEY_VOICE_CHAIN, true)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_CHAIN, value).apply()

    // AGENT-BRIDGE: user-tunable VAD floor — PCM RMS at or above this counts as voiced audio in a
    // voice turn (VoiceTurn). Default 20.0, calibrated on the AIVS mic path: silence 1-10, speech 30-358.
    var voiceRmsThreshold: Double
        get() = prefs.getString(KEY_VOICE_RMS_THRESHOLD, null)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 20.0
        set(value) = prefs.edit().putString(KEY_VOICE_RMS_THRESHOLD, value.toString()).apply()

    companion object {
        /** voiceAssistant value: Agent Bridge voice turn (wake -> webhook). */
        const val VOICE_AGENT = "agent"
        /** voiceAssistant value: built-in Gemini Live assistant (upstream behaviour). */
        const val VOICE_GEMINI = "gemini"

        private const val NAME = "agentbridge"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TOKEN = "token"
        private const val KEY_PORT = "port"
        private const val KEY_RELEASE_ENABLED = "release_enabled"
        private const val KEY_RELEASE_MIN_AGE_MINUTES = "release_min_age_minutes"
        private const val KEY_VOICE_ASSISTANT = "voice_assistant"
        private const val KEY_WEBHOOK_URL = "webhook_url"
        private const val KEY_WEBHOOK_SECRET = "webhook_secret"
        private const val KEY_VOICE_SILENCE_MS = "voice_silence_ms"
        private const val KEY_VOICE_MAX_SECONDS = "voice_max_seconds"
        private const val KEY_VOICE_CHAIN = "voice_chain"
        private const val KEY_VOICE_RMS_THRESHOLD = "voice_rms_threshold" // AGENT-BRIDGE: VAD threshold
        private const val KEY_AUTO_RELEASE = "auto_release" // AGENT-BRIDGE (r8): auto-clean switch
    }
}
