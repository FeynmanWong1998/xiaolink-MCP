package wtf.mahdi.glassesconnect.agentbridge

import android.content.ContentUris
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import io.agentbridge.mcp.Json
import io.agentbridge.mcp.McpServer
import io.agentbridge.mcp.Route
import io.agentbridge.mcp.RouteResponse
import io.agentbridge.mcp.Tool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import wtf.mahdi.glassesconnect.GallerySaver
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.MediaSync
import wtf.mahdi.glassesconnect.UiState
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import wtf.mahdi.glassesconnect.protocol.GlassesEvents
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale

/**
 * Hosts the local MCP server ([McpServer] from the :mcp module) inside the app process.
 *
 * [GlassesService.onCreate] calls [start]. It exposes ten `glasses_*` tools over `POST /mcp`
 * and `GET /files` (gallery bytes, with the server's HTTP Range support). Every request needs
 * `Authorization: Bearer <token>` (the BridgeSettings token).
 *
 * Tool handlers run on the server's HTTP worker threads, so they may block on Bluetooth,
 * MediaStore, Wi-Fi Direct or TextToSpeech. State is read from [GlassesController.ui]; commands
 * go through [GlassesController.send].
 */
object AgentBridge {
    private const val TAG = "AgentBridge"
    private const val DELETE_PORT = 8080
    private const val PULL_DEFAULT_BYTES = 8L * 1024 * 1024
    private const val P2P_JOIN_TIMEOUT_MS = 45_000L
    private const val TTS_INIT_TIMEOUT_MS = 10_000L
    private const val TTS_SYNTH_TIMEOUT_MS = 20_000L
    // AGENT-BRIDGE: glasses_logs + white-light defensive guards
    private const val LOGS_DEFAULT_LINES = 50L
    private const val LOGS_MAX_LINES = 300L
    private const val VOICE_STATUS_RETRY_MS = 100L
    private const val SPEECH_GUARD_EXTRA_MS = 10_000L
    /** 16 kHz mono s16le: 32 B per ms (used to estimate a WAV duration when MediaPlayer reports none). */
    private const val WAV_PCM_BYTES_PER_MS = 32L

    @Volatile private var server: McpServer? = null

    /** Application context kept from [start]; the voice turn (F6) and [wantsVoice] read it. */
    @Volatile private var appContext: Context? = null

    /** Why the last [start] failed; null after a successful start. Shown on the Agent Bridge screen. */
    @Volatile private var lastError: String? = null

    /** Single UI listener, notified whenever [start], [stop] or [restart] finish. */
    @Volatile private var stateListener: (() -> Unit)? = null

    /** Live snapshot of the bridge for the Agent Bridge settings screen. */
    data class BridgeState(
        val running: Boolean,
        val boundPort: Int,
        val enabled: Boolean,
        val port: Int,
        val token: String,
        val releaseEnabled: Boolean,
        val releaseMinAgeMinutes: Int,
        val error: String?,
    )

    /** True while the MCP server is listening (the live server, not the prefs flag). */
    @get:JvmStatic
    val running: Boolean get() = server != null

    /** Reads the live server state together with the current [BridgeSettings] snapshot. */
    @JvmStatic
    fun snapshot(context: Context): BridgeState {
        val settings = BridgeSettings(context.applicationContext)
        val live = server
        return BridgeState(
            running = live != null,
            boundPort = live?.boundPort ?: -1,
            enabled = settings.enabled,
            port = settings.port,
            token = settings.token,
            releaseEnabled = settings.releaseEnabled,
            releaseMinAgeMinutes = settings.releaseMinAgeMinutes,
            error = lastError,
        )
    }

    /** Applies changed settings (port, token) by stopping and starting the server again. */
    @JvmStatic
    fun restart(context: Context) {
        stop()
        start(context)
    }

    /** Site-local IPv4 addresses for the LAN endpoint list on the Agent Bridge settings screen. */
    @JvmStatic
    fun lanIpv4(): List<String> = localIpv4Addresses()

    /** Registers the UI listener; pass null when the screen leaves composition. */
    @JvmStatic
    fun setStateListener(listener: (() -> Unit)?) {
        stateListener = listener
    }

    private fun notifyState() {
        stateListener?.let { runCatching { it() } }
    }

    /** Completed by [onP2p] with the glasses' Wi-Fi Direct IP; awaited by glasses_release_files. */
    @Volatile private var p2pWaiter: CompletableDeferred<String>? = null

    private val speechLock = Any()
    private var speechPlayer: MediaPlayer? = null
    private var speechFile: File? = null

    /** Starts the MCP server on [BridgeSettings.port] unless disabled or already running. */
    @JvmStatic
    fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        val settings = BridgeSettings(app)
        if (!settings.enabled) {
            Log.i(TAG, "Agent bridge disabled (agentbridge enabled=false)")
            return
        }
        synchronized(this) {
            if (server != null) return
            val tools = tools(app, settings)
            val routes = listOf(filesRoute(app))
            val instance = McpServer(
                port = settings.port.coerceIn(0, 65535),
                token = { settings.token },
                tools = tools,
                routes = routes,
                serverName = "glasses-bridge",
                serverVersion = "0.1.0",
                log = { line -> Log.i(TAG, line) },
            )
            runCatching { instance.start() }
                .onSuccess {
                    server = instance
                    lastError = null
                    Log.i(TAG, "MCP bridge listening on port ${instance.boundPort} (${tools.size} tools)")
                    GlassesController.get(app)
                        .log("AgentBridge: MCP listening on port ${instance.boundPort}, token ${settings.token}")
                    val lanIps = localIpv4Addresses()
                    if (lanIps.isEmpty()) {
                        GlassesController.get(app)
                            .log("AgentBridge: LAN endpoint unavailable (no site-local IPv4 address)")
                    } else {
                        for (ip in lanIps) {
                            GlassesController.get(app)
                                .log("AgentBridge: LAN endpoint http://$ip:${instance.boundPort}/mcp")
                        }
                    }
                }
                .onFailure {
                    Log.e(TAG, "Cannot start MCP bridge on port ${settings.port}: ${it.message}")
                    lastError = it.message ?: it.javaClass.simpleName
                    runCatching { instance.stop() }
                }
        }
        notifyState()
    }

    /** Stops the server and releases the speech player; called from GlassesService.onDestroy. */
    @JvmStatic
    fun stop() {
        synchronized(this) {
            runCatching { server?.stop() }
            server = null
        }
        runCatching { voiceTurnInstance?.stop() }
        voiceTurnInstance = null
        p2pWaiter?.completeExceptionally(IllegalStateException("agent bridge stopped"))
        p2pWaiter = null
        synchronized(speechLock) {
            runCatching { speechPlayer?.release() }
            speechPlayer = null
            speechFile?.delete()
            speechFile = null
        }
        notifyState()
    }

    /**
     * Remembers the glasses' Wi-Fi Direct IP from a P2pResult event. Called from
     * GlassesController (the single AGENT-BRIDGE hook beside `p2pResult?.complete(event)`),
     * because p2pResult is private and only non-null while syncGallery runs.
     */
    @JvmStatic
    fun onP2p(ip: String) {
        if (ip.isBlank()) return
        p2pWaiter?.complete(ip)
    }

    // ------------------------------------------------------------- voice (F6)

    /** Voice turn hosted while `voiceAssistant=agent`; null until the first wake-up. */
    @Volatile private var voiceTurnInstance: VoiceTurn? = null
    private val voiceLock = Any()

    /**
     * True when the bridge is enabled and the Bridge screen's Voice assistant is set to Agent.
     * GlassesController asks this before dispatching an AIVS wake-up or a voice DATA packet:
     * true routes them here (VoiceTurn), false keeps the upstream AiAssistant path.
     */
    @JvmStatic
    fun wantsVoice(): Boolean {
        val ctx = appContext ?: return false
        val settings = BridgeSettings(ctx)
        return settings.enabled && settings.voiceAssistant == BridgeSettings.VOICE_AGENT
    }

    /** Glasses reported an AIVS wake-up (glasses -> AgentBridge hook beside `ai.onWake`). */
    @JvmStatic
    fun onWakeUp() {
        val ctx = appContext ?: return
        voiceTurn(ctx).onWake()
    }

    /** Voice channel packet (VoiceMassData, glasses -> AgentBridge hook beside `ai.onVoice`). */
    @JvmStatic
    fun onVoiceAudio(data: ByteArray) {
        val ctx = appContext ?: return
        voiceTurn(ctx).onVoice(data)
    }

    /** Glasses closed the AIVS microphone window (STOP_CAPTURE -> AgentBridge hook beside `ai.onStopCapture`). */
    @JvmStatic
    fun onGlassesStopCapture() {
        val ctx = appContext ?: return
        voiceTurn(ctx).onGlassesStopCapture()
    }

    /**
     * AGENT-BRIDGE: the glasses (re)connected (WearSession.State.Ready) -> write AivsStatus Idle (0/0)
     * once, so a status left over from a dropped link (Speaking/Thinking) cannot stick and light the
     * white LED. Only when this bridge owns the voice assistant; Gemini keeps its own status flow.
     */
    @JvmStatic
    fun onGlassesReady() {
        val ctx = appContext ?: return
        if (!wantsVoice()) return
        sendVoiceStatusRetry(ctx, 0, 0)
    }

    // ------------------------------------------------------- auto-release (r8)

    /**
     * AGENT-BRIDGE (r8): true when auto-clean is on (BridgeSettings.autoRelease, default false =
     * upstream behaviour). The sync loop then deletes each glasses original right after its
     * MD5-verified copy has been saved on the phone.
     */
    @JvmStatic
    fun wantsAutoRelease(): Boolean {
        val ctx = appContext ?: return false
        return BridgeSettings(ctx).autoRelease
    }

    /**
     * AGENT-BRIDGE (r8): deletes one already-verified file from the glasses ([deleteOnGlasses]) and
     * logs "Released <name> from glasses". Never throws; returns true when the glasses answered 2xx,
     * false otherwise (a failed delete must not abort the sync).
     */
    @JvmStatic
    fun releaseNow(baseUrl: String, id: String, name: String): Boolean {
        if (id.isBlank()) return false
        val ok = deleteOnGlasses(baseUrl, id)
        val ctx = appContext
        if (ok) {
            ctx?.let { runCatching { GlassesController.get(it).log("Released $name from glasses") } }
            return true
        }
        Log.w(TAG, "Auto-release failed for $name ($id) at $baseUrl")
        ctx?.let { runCatching { GlassesController.get(it).log("Auto-release failed for $name ($id)") } }
        return false
    }

    private fun voiceTurn(ctx: Context): VoiceTurn = voiceTurnInstance ?: synchronized(voiceLock) {
        voiceTurnInstance ?: VoiceTurn(
            config = {
                val s = BridgeSettings(ctx)
                VoiceTurn.Config(
                    webhookUrl = s.webhookUrl,
                    webhookSecret = s.webhookSecret,
                    voiceSilenceMs = s.voiceSilenceMs,
                    voiceMaxSeconds = s.voiceMaxSeconds,
                    voiceChain = s.voiceChain,
                    voiceRmsThreshold = s.voiceRmsThreshold, // AGENT-BRIDGE: user-tunable VAD threshold
                )
            },
            sendToGlasses = { packet -> sendVoicePacket(ctx, packet) },
            wavFile = { File(ctx.cacheDir, "agentbridge-voice-${System.currentTimeMillis()}.wav") },
            segmentFile = { index ->
                File(ctx.cacheDir, "agentbridge-voice-seg-${System.currentTimeMillis()}-$index.pcm")
            },
            log = { line -> runCatching { GlassesController.get(ctx).log(line) } },
        ).also { voiceTurnInstance = it }
    }

    /** Sends one AIVS packet through GlassesController.send (same path as the other bridge tools). */
    private fun sendVoicePacket(ctx: Context, packet: ByteArray) {
        GlassesController.get(ctx).send(
            GlassesCommands.Command(
                key = "agentbridge_voice_turn",
                title = "Voice turn (AIVS)",
                type = 14,
                id = 5,
                explanation = "Glasses MCP bridge: AIVS voice turn (status / stop capture)",
                changesDevice = true,
            ) { packet },
        )
    }

    /** AivsStatus for the glasses: voice 0 idle/2 recording/3 standby, tts 0 idle/1 playing/2 thinking. */
    private fun sendVoiceStatus(ctx: Context, voice: Int, tts: Int) {
        GlassesController.get(ctx).send(
            GlassesCommands.Command(
                key = "agentbridge_voice_status",
                title = "Voice assistant state",
                type = 14,
                id = 5,
                explanation = "Glasses MCP bridge: AivsStatus voice=$voice tts=$tts",
                changesDevice = true,
            ) { GlassesCommands.aivsStatus(voice, tts) },
        )
    }

    /**
     * AGENT-BRIDGE: AivsStatus write with the defensive retry — when the glasses have no ready session
     * (or the write throws) the same packet is sent once more [VOICE_STATUS_RETRY_MS] later, so an
     * Idle (0/0) that raced a reconnect cannot be lost. Returns nothing; failures are only logged.
     */
    private fun sendVoiceStatusRetry(ctx: Context, voice: Int, tts: Int) {
        if (sendVoiceStatusOnce(ctx, voice, tts)) return
        Handler(Looper.getMainLooper()).postDelayed(
            { sendVoiceStatusOnce(ctx, voice, tts) },
            VOICE_STATUS_RETRY_MS,
        )
    }

    /** One AivsStatus attempt; false when there is no ready session or the send throws. */
    private fun sendVoiceStatusOnce(ctx: Context, voice: Int, tts: Int): Boolean {
        val controller = GlassesController.get(ctx)
        if (!controller.ui.value.ready) return false
        return runCatching { sendVoiceStatus(ctx, voice, tts) }
            .onFailure { Log.w(TAG, "AivsStatus($voice,$tts) write failed: ${it.message}") }
            .isSuccess
    }

    /**
     * Site-local IPv4 addresses of the device's interfaces (Wi-Fi station, hotspot, P2P), used
     * only for the LAN endpoint log line. Empty while the device has no LAN IPv4 address.
     */
    private fun localIpv4Addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { iface -> iface.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress || isTailnetAddress(it.hostAddress.orEmpty()) }
            .map { it.hostAddress.orEmpty() }
            .filter { it.isNotBlank() }
            .distinct()
            .sortedBy { endpointRank(it) }
    }.getOrDefault(emptyList())

    /**
     * Preferred order of LAN endpoints for the agent: home Wi-Fi (192.168/16) first, then the
     * tailnet (100.64/10) and other private ranges, and 10/8 last because carrier CGNAT and some
     * VPNs hand out 10.x addresses that the agent cannot reach. No address is dropped.
     */
    private fun endpointRank(ip: String): Int {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return 2
        val a = parts[0]
        val b = parts[1]
        return when {
            a == 192 && b == 168 -> 0
            a == 100 && b in 64..127 -> 1
            a == 10 -> 3
            else -> 2
        }
    }

    /** 100.64.0.0/10: carrier-grade NAT space, used by Tailscale and other tailnets. */
    private fun isTailnetAddress(ip: String): Boolean {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        return parts.size == 4 && parts[0] == 100 && parts[1] in 64..127
    }

    // ------------------------------------------------------------------ tools

    private fun tools(ctx: Context, settings: BridgeSettings): List<Tool> = listOf(
        Tool(
            "glasses_status",
            "Snapshot: connection (state, ready), battery, charging (BatteryManager), recording " +
                "(recordingSince/audioSince non-null), wifi (active network not metered) and today's " +
                "MediaStore counts for the GlassesConnect folder (images/videos/audio).",
            schema(),
        ) { status(ctx) },
        Tool(
            "glasses_list_files",
            "Lists GlassesConnect media from MediaStore (Images/Video/Audio): _ID, DISPLAY_NAME, SIZE, " +
                "DATE_ADDED, collection, mime. date_from/date_to are epoch seconds; date_from defaults to " +
                "today 00:00 local time. Returns an object with a 'files' array (strict MCP clients " +
                "require structuredContent to be an object).",
            schema(
                "date_from" to intProp("Epoch seconds, inclusive. Default: today 00:00 local time."),
                "date_to" to intProp("Epoch seconds, inclusive. Default: no upper bound."),
            ),
        ) { args -> listFiles(ctx, args) },
        Tool(
            "glasses_pull_file",
            "Reads a synced gallery file by MediaStore _ID and returns it inline as base64 with md5/mime/size. " +
                "Files above max_bytes are refused: use GET /files?id=<id> (HTTP Range) instead.",
            schema(
                "id" to intProp("MediaStore _ID (from glasses_list_files)."),
                "max_bytes" to intProp("Inline size limit in bytes. Default: 8388608."),
                required = listOf("id"),
            ),
        ) { args -> pullFile(ctx, args) },
        Tool(
            "glasses_speak",
            "Synthesizes text with TextToSpeech into a cache WAV and plays it on the media audio stream " +
                "(USAGE_MEDIA + CONTENT_TYPE_SPEECH, so A2DP routes it to the glasses speaker). Returns once queued.",
            schema("text" to strProp("Text to speak."), required = listOf("text")),
        ) { args -> speak(ctx, args) },
        Tool(
            "glasses_capture_photo",
            "Asks the glasses to take a photo (MIoT action 2.3 via MIS). Needs a connected session.",
            schema(),
        ) { capturePhoto(ctx) },
        Tool(
            "glasses_record_start",
            "Starts normal audio recording on the glasses (RequestRecord start). Returns the UI snapshot.",
            schema(),
        ) { record(ctx, true) },
        Tool(
            "glasses_record_stop",
            "Stops normal audio recording on the glasses (RequestRecord stop). Returns the UI snapshot.",
            schema(),
        ) { record(ctx, false) },
        Tool(
            "glasses_sync",
            "Starts the full-size gallery sync (Wi-Fi Direct to the glasses). Poll glasses_status for " +
                "syncing/syncStatus; files land in MediaStore as they arrive.",
            schema(),
        ) { sync(ctx) },
        Tool(
            "glasses_release_files",
            "Deletes already-synced files from the glasses to free space. Disabled unless releaseEnabled=true. " +
                "Guards per MediaStore _ID: phone gallery copy exists with the same size, DATE_TAKEN/DATE_ADDED " +
                "is at least releaseMinAgeMinutes old, and the glasses identifier is resolved by DISPLAY_NAME. " +
                "Unsafe or unknown entries are skipped and reported. Returns {released, skipped}.",
            schema(
                "ids" to intArrayProp("MediaStore _IDs (from glasses_list_files) to release from the glasses."),
                required = listOf("ids"),
            ),
        ) { args -> releaseFiles(ctx, settings, args) },
        // AGENT-BRIDGE: tenth tool — read-only snapshot of the in-app log buffer (same lines as Developer -> Log).
        Tool(
            "glasses_logs",
            "Returns the most recent app log lines, each prefixed with a HH:mm:ss timestamp and ordered oldest to " +
                "newest (same buffer as Developer -> Log, capped at ${LOGS_MAX_LINES.toInt()} lines). Read-only: nothing " +
                "is cleared. Optional 'filter' keeps only lines containing that substring (case-insensitive); " +
                "'lines' picks how many of the newest matching lines come back (default ${LOGS_DEFAULT_LINES.toInt()}).",
            schema(
                "lines" to intProp("How many of the newest lines to return (1-${LOGS_MAX_LINES.toInt()}). Default: ${LOGS_DEFAULT_LINES.toInt()}."),
                "filter" to strProp("Optional case-insensitive substring; only lines containing it are returned."),
            ),
        ) { args -> logs(ctx, args) },
    )

    // ------------------------------------------------------------ glasses_logs

    /**
     * Read-only view of GlassesController's log buffer ([UiState.log], last 300 lines, each
     * "HH:mm:ss text"). [lines] caps the newest lines returned; [filter] is an optional
     * case-insensitive substring applied first. Nothing is cleared or modified.
     */
    private fun logs(ctx: Context, args: Json.Obj): Json.Obj {
        val want = (args.optionalLong("lines") ?: LOGS_DEFAULT_LINES).coerceIn(1L, LOGS_MAX_LINES).toInt()
        val filter = (args.entries["filter"] as? Json.Str)?.value?.trim().orEmpty()
        val all = GlassesController.get(ctx).ui.value.log
        val matched = if (filter.isEmpty()) all else all.filter { it.contains(filter, ignoreCase = true) }
        val picked = matched.takeLast(want)
        val out = Json.Arr()
        for (line in picked) out.items.add(Json.Str(line))
        return obj(
            "lines" to out,
            "count" to num(picked.size.toLong()),
            "matched" to num(matched.size.toLong()),
            "total" to num(all.size.toLong()),
            "filter" to (if (filter.isEmpty()) Json.Null else Json.Str(filter)),
        )
    }

    // ----------------------------------------------------------- glasses_status

    private fun status(ctx: Context): Json.Obj {
        val ui = GlassesController.get(ctx).ui.value
        val charging = runCatching { ctx.getSystemService(BatteryManager::class.java)?.isCharging == true }
            .getOrDefault(false)
        // ConnectivityManager needs ACCESS_NETWORK_STATE (not in the app manifest): null = unknown.
        val wifi: Boolean? = runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            cm?.let { it.getNetworkCapabilities(it.activeNetwork) }
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrNull()
        val counts = todayCounts(ctx, startOfTodaySeconds())
        return obj(
            "connection" to obj("state" to Json.Str(ui.state), "ready" to Json.Bool(ui.ready)),
            "battery" to (ui.battery?.let { num(it.toLong()) } ?: Json.Null),
            "charging" to Json.Bool(charging),
            "recording" to Json.Bool(ui.recordingSince != null || ui.audioSince != null),
            "recordingSince" to (ui.recordingSince?.let { num(it) } ?: Json.Null),
            "audioSince" to (ui.audioSince?.let { num(it) } ?: Json.Null),
            "wifi" to (wifi?.let { Json.Bool(it) } ?: Json.Null),
            "today_counts" to obj(
                "images" to num(counts[0]),
                "videos" to num(counts[1]),
                "audio" to num(counts[2]),
            ),
        )
    }

    // ------------------------------------------------------- glasses_list_files

    private fun listFiles(ctx: Context, args: Json.Obj): Json.Obj {
        val from = args.optionalLong("date_from") ?: startOfTodaySeconds()
        val to = args.optionalLong("date_to")
        if (to != null && to < from) throw IllegalArgumentException("date_to ($to) is before date_from ($from)")

        val dateAdded = MediaStore.MediaColumns.DATE_ADDED
        val selection = buildString {
            append(pathColumn()).append(" LIKE ?")
            append(" AND ").append(dateAdded).append(" >= ?")
            if (to != null) append(" AND ").append(dateAdded).append(" <= ?")
        }
        val selectionArgs = mutableListOf(pathLike(), from.toString())
        if (to != null) selectionArgs += to.toString()

        val columns = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            dateAdded,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        val rows = mutableListOf<ListedRow>()
        for ((label, collection) in collections()) {
            ctx.contentResolver.query(collection, columns, selection, selectionArgs.toTypedArray(), null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    rows += ListedRow(
                        id = cursor.getLong(0),
                        name = cursor.getString(1).orEmpty(),
                        size = cursor.getLong(2),
                        dateAdded = cursor.getLong(3),
                        collection = label,
                        mime = cursor.getString(4).orEmpty(),
                    )
                }
            }
        }
        val out = Json.Arr()
        rows.sortedByDescending { it.dateAdded }.forEach { row ->
            out.items.add(
                obj(
                    "id" to num(row.id),
                    "name" to Json.Str(row.name),
                    "size" to num(row.size),
                    "date_added" to num(row.dateAdded),
                    "collection" to Json.Str(row.collection),
                    "mime" to Json.Str(row.mime.ifBlank { mimeFromName(row.name) }),
                ),
            )
        }
        return obj("files" to out)
    }

    // -------------------------------------------------------- glasses_pull_file

    private fun pullFile(ctx: Context, args: Json.Obj): Json.Obj {
        val id = args.requiredLong("id")
        val maxBytes = args.optionalLong("max_bytes") ?: PULL_DEFAULT_BYTES
        if (maxBytes <= 0) throw IllegalArgumentException("max_bytes must be positive")
        val row = findRow(ctx, id) ?: throw IllegalArgumentException("No media with _ID $id in the GlassesConnect folder")
        if (row.size > maxBytes) {
            throw IllegalStateException(
                "File ${row.name} is ${row.size} B, above max_bytes=$maxBytes. " +
                    "Use GET /files?id=$id instead (supports Range); max_bytes is only for inline base64.",
            )
        }
        val bytes = ctx.contentResolver.openInputStream(row.uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalStateException(
                        "File ${row.name} is larger than max_bytes=$maxBytes while reading. Use GET /files?id=$id instead.",
                    )
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        } ?: throw IllegalStateException("Cannot open media _ID $id")
        return obj(
            "base64" to Json.Str(Base64.encodeToString(bytes, Base64.NO_WRAP)),
            "md5" to Json.Str(md5Hex(bytes)),
            "mime" to Json.Str(row.mime.ifBlank { mimeFromName(row.name) }),
            "size" to num(bytes.size.toLong()),
        )
    }

    // ------------------------------------------------------------ glasses_speak

    private fun speak(ctx: Context, args: Json.Obj): Json.Obj {
        val text = args.requiredString("text")
        val wav = File(ctx.cacheDir, "agentbridge-speak-${System.currentTimeMillis()}.wav")
        val tts = createTextToSpeech(ctx)
        val utteranceId = "agentbridge-${System.nanoTime()}"
        val done = CompletableDeferred<Boolean>()
        Handler(Looper.getMainLooper()).post {
            try {
                // AGENT-BRIDGE: default to Mandarin; the Meizu engine picked Cantonese when no language was set.
                var chosen = Locale.SIMPLIFIED_CHINESE
                var language = tts.setLanguage(chosen)
                if (language < TextToSpeech.LANG_AVAILABLE) {
                    chosen = Locale.CHINA
                    language = tts.setLanguage(chosen)
                }
                if (language < TextToSpeech.LANG_AVAILABLE) {
                    chosen = Locale.getDefault()
                    language = tts.setLanguage(chosen)
                }
                GlassesController.get(ctx).log("AgentBridge: TTS language $chosen (setLanguage=$language)")
                if (language < TextToSpeech.LANG_AVAILABLE) {
                    done.completeExceptionally(IllegalStateException(
                        "TextToSpeech has no voice for zh-CN, zh or ${Locale.getDefault()}",
                    ))
                    return@post
                }
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { done.complete(true) }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { done.complete(false) }
                    override fun onError(utteranceId: String?, errorCode: Int) { done.complete(false) }
                })
                val result = tts.synthesizeToFile(text, Bundle(), wav, utteranceId)
                if (result != TextToSpeech.SUCCESS) {
                    done.completeExceptionally(IllegalStateException("synthesizeToFile failed (code $result)"))
                }
            } catch (e: Throwable) {
                done.completeExceptionally(e)
            }
        }
        val spoken = try {
            runBlocking { withTimeoutOrNull(TTS_SYNTH_TIMEOUT_MS) { done.await() } }
        } catch (e: Exception) {
            throw IllegalStateException("TextToSpeech synthesis failed: ${e.message}", e)
        } finally {
            runCatching { tts.shutdown() }
        }
        if (spoken != true) {
            wav.delete()
            throw IllegalStateException(
                if (spoken == false) "TextToSpeech synthesis failed"
                else "TextToSpeech synthesis timed out after ${TTS_SYNTH_TIMEOUT_MS / 1000}s",
            )
        }
        // AGENT-BRIDGE: AivsStatus Speaking (voice=3, tts=1) before playback, Idle (0/0) when it ends.
        if (wantsVoice()) sendVoiceStatus(ctx, 3, 1)
        // AGENT-BRIDGE: the Idle write is retried once (100 ms) if the session is briefly not ready.
        playWav(wav) { if (wantsVoice()) sendVoiceStatusRetry(ctx, 0, 0) }
        return obj("queued" to Json.Bool(true))
    }

    private fun createTextToSpeech(ctx: Context): TextToSpeech {
        val ready = CompletableDeferred<TextToSpeech>()
        val holder = arrayOfNulls<TextToSpeech>(1)
        Handler(Looper.getMainLooper()).post {
            try {
                val engine = TextToSpeech(ctx) { status ->
                    val created = holder[0]
                    if (status == TextToSpeech.SUCCESS && created != null) {
                        ready.complete(created)
                    } else {
                        runCatching { created?.shutdown() }
                        ready.completeExceptionally(IllegalStateException("TextToSpeech init failed (status=$status)"))
                    }
                }
                holder[0] = engine
            } catch (e: Throwable) {
                ready.completeExceptionally(e)
            }
        }
        return runBlocking { withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) { ready.await() } }
            ?: throw IllegalStateException("TextToSpeech did not initialize within ${TTS_INIT_TIMEOUT_MS / 1000}s")
    }

    /** Starts [file] asynchronously on the media audio stream (A2DP -> glasses speaker). */
    private fun playWav(file: File, onDone: () -> Unit = {}) {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            player.setDataSource(file.absolutePath)
        } catch (e: Exception) {
            runCatching { player.release() }
            file.delete()
            throw IllegalStateException("Cannot prepare speech playback: ${e.message}", e)
        }
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        // AGENT-BRIDGE: white-light guard — playback that never reports onCompletion is still ended.
        val guardHandler = Handler(Looper.getMainLooper())
        val cleanup: () -> Unit = {
            if (finished.compareAndSet(false, true)) {
                guardHandler.removeCallbacksAndMessages(null) // AGENT-BRIDGE: drop the pending playback guard
                runCatching { player.release() }
                file.delete()
                synchronized(speechLock) {
                    if (speechPlayer === player) {
                        speechPlayer = null
                        speechFile = null
                    }
                }
                runCatching { onDone() }
            }
        }
        // AGENT-BRIDGE: fires at duration + 10 s; cleanup() runs onDone(), which writes AivsStatus Idle (0/0).
        val guard = Runnable {
            if (!finished.get()) {
                Log.w(TAG, "Speech playback guard: no onCompletion after duration + ${SPEECH_GUARD_EXTRA_MS / 1000}s; forcing Idle")
                cleanup()
            }
        }
        player.setOnPreparedListener { mp ->
            runCatching { mp.start() }.onFailure { cleanup() }
            // AGENT-BRIDGE: armed when playback starts; the duration comes from MediaPlayer (or the WAV size).
            if (!finished.get()) {
                val durationMs = mp.duration.takeIf { it > 0 }?.toLong()
                    ?: (file.length().coerceAtLeast(0L) / WAV_PCM_BYTES_PER_MS)
                guardHandler.postDelayed(guard, durationMs + SPEECH_GUARD_EXTRA_MS)
            }
        }
        player.setOnCompletionListener { cleanup() }
        player.setOnErrorListener { _, _, _ ->
            cleanup()
            true
        }
        synchronized(speechLock) {
            runCatching { speechPlayer?.release() }
            speechFile?.delete()
            speechPlayer = player
            speechFile = file
        }
        player.prepareAsync()
    }

    // ---------------------------------------------------- capture / record / sync

    private fun capturePhoto(ctx: Context): Json.Obj {
        val controller = GlassesController.get(ctx)
        val ui = controller.ui.value
        if (!ui.ready) {
            return obj(
                "sent" to Json.Bool(false),
                "reason" to Json.Str("glasses not connected (${ui.state})"),
            )
        }
        controller.send(takePhotoCommand())
        return obj("sent" to Json.Bool(true))
    }

    private fun record(ctx: Context, start: Boolean): Json.Obj {
        val controller = GlassesController.get(ctx)
        controller.send(recordCommand(start))
        return uiSnapshot(controller)
    }

    private fun sync(ctx: Context): Json.Obj {
        val controller = GlassesController.get(ctx)
        val ui = controller.ui.value
        if (ui.syncing) return obj("started" to Json.Bool(false), "reason" to Json.Str("sync is already running"))
        if (!ui.ready) {
            return obj("started" to Json.Bool(false), "reason" to Json.Str("glasses not connected (${ui.state})"))
        }
        controller.syncGallery()
        return obj("started" to Json.Bool(true))
    }

    private fun uiSnapshot(controller: GlassesController): Json.Obj {
        val ui = controller.ui.value
        return obj(
            "state" to Json.Str(ui.state),
            "ready" to Json.Bool(ui.ready),
            "connecting" to Json.Bool(ui.connecting),
            "battery" to (ui.battery?.let { num(it.toLong()) } ?: Json.Null),
            "cameraStatus" to (ui.cameraStatus?.let { num(it) } ?: Json.Null),
            "recordingSince" to (ui.recordingSince?.let { num(it) } ?: Json.Null),
            "audioSince" to (ui.audioSince?.let { num(it) } ?: Json.Null),
            "syncing" to Json.Bool(ui.syncing),
            "syncStatus" to Json.Str(ui.syncStatus),
        )
    }

    private fun takePhotoCommand() = GlassesCommands.Command(
        key = "agentbridge_take_photo",
        title = "Take photo",
        type = 23,
        id = 33,
        explanation = "Glasses MCP bridge: MIoT action 2.3",
        changesDevice = true,
    ) { GlassesCommands.misAction(2, 3) }

    private fun recordCommand(start: Boolean) = GlassesCommands.Command(
        key = if (start) "agentbridge_record_start" else "agentbridge_record_stop",
        title = if (start) "Start audio recording" else "Stop audio recording",
        type = 18,
        id = 20,
        explanation = "Glasses MCP bridge: RequestRecord ${if (start) "start" else "stop"}",
        changesDevice = true,
    ) { GlassesCommands.record(start) }

    // ---------------------------------------------------- glasses_release_files

    private data class ReleaseCandidate(val id: Long, val name: String, val identifier: String)

    private fun releaseFiles(ctx: Context, settings: BridgeSettings, args: Json.Obj): Json.Obj {
        if (!settings.releaseEnabled) {
            throw IllegalStateException(
                "release-files is disabled (agentbridge releaseEnabled=false). Enable it and set " +
                    "releaseMinAgeMinutes before deleting files from the glasses; the delete cannot be undone.",
            )
        }
        val ids = args.requiredIdArray("ids")
        val controller = GlassesController.get(ctx)
        val ui = controller.ui.value
        if (!ui.ready) throw IllegalStateException("glasses not connected (${ui.state})")
        if (ui.syncing) throw IllegalStateException("gallery sync is running; wait for it to finish before releasing files")

        val now = System.currentTimeMillis()
        val minAgeMinutes = settings.releaseMinAgeMinutes.coerceAtLeast(0)
        val minAgeMs = minAgeMinutes * 60_000L
        val gallery = GallerySaver(ctx)
        val released = Json.Arr()
        val skipped = Json.Arr()
        val candidates = mutableListOf<ReleaseCandidate>()

        for (id in ids) {
            val row = findRow(ctx, id)
            if (row == null) {
                skipped.items.add(skip(id, "#$id", "no MediaStore item with this _ID in the GlassesConnect folder"))
                continue
            }
            // MediaStore _ID is not the glasses identifier: map DISPLAY_NAME back to a reported MediaFile.
            val glassesFile = glassesMediaFor(ui, row.name)
            if (glassesFile == null) {
                skipped.items.add(skip(id, row.name, "no matching glasses media entry (cannot resolve the glasses identifier)"))
                continue
            }
            if (!gallery.exists(GallerySaver.fileName(row.name))) {
                skipped.items.add(skip(id, row.name, "phone gallery copy not found (refusing to delete an unsynced file)"))
                continue
            }
            if (row.size != glassesFile.size) {
                skipped.items.add(skip(id, row.name, "size mismatch (phone ${row.size} B, glasses ${glassesFile.size} B)"))
                continue
            }
            val stamp = newestMillis(row.dateTaken, row.dateAdded)
            if (stamp <= 0) {
                skipped.items.add(skip(id, row.name, "no DATE_TAKEN/DATE_ADDED timestamp"))
                continue
            }
            val ageMs = now - stamp
            if (ageMs < minAgeMs) {
                skipped.items.add(skip(id, row.name, "younger than releaseMinAgeMinutes=$minAgeMinutes (age ${ageMs / 1000}s)"))
                continue
            }
            candidates += ReleaseCandidate(id, row.name, glassesFile.id)
        }
        if (candidates.isEmpty()) return obj("released" to released, "skipped" to skipped)
        if (Build.VERSION.SDK_INT >= 29) {
            return runBlocking { releaseOverP2p(ctx, controller, candidates, released, skipped) }
        }
        throw IllegalStateException("release-files needs Android 10+ (Wi-Fi Direct media sync)")
    }

    /**
     * Opens its own Wi-Fi Direct group (like syncGallery), waits for the glasses' P2pResult
     * (delivered through [onP2p]), DELETEs each verified identifier and removes the group again.
     */
    @RequiresApi(29)
    private suspend fun releaseOverP2p(
        ctx: Context,
        controller: GlassesController,
        candidates: List<ReleaseCandidate>,
        released: Json.Arr,
        skipped: Json.Arr,
    ): Json.Obj {
        val sync = runCatching { MediaSync(ctx) }
            .getOrElse { throw IllegalStateException("Wi-Fi Direct unavailable: ${it.message}", it) }
        val waiter = CompletableDeferred<String>()
        try {
            val group = sync.createGroup()
            p2pWaiter = waiter
            controller.send(
                GlassesCommands.Command(
                    key = "agentbridge_p2p",
                    title = "Enable Wi-Fi Direct P2P",
                    type = 2,
                    id = 99,
                    explanation = "Glasses MCP bridge: EnableWiFiP2PGC",
                    changesDevice = true,
                ) { GlassesCommands.enableP2p(group.ssid, group.password, group.frequency) },
            )
            val ip = withTimeoutOrNull(P2P_JOIN_TIMEOUT_MS) { waiter.await() }
                ?: throw IllegalStateException(
                    "glasses did not join the Wi-Fi Direct group within ${P2P_JOIN_TIMEOUT_MS / 1000}s",
                )
            for (candidate in candidates) {
                val (ok, detail) = deleteRemote(ip, candidate.identifier)
                if (ok) {
                    released.items.add(
                        obj(
                            "id" to num(candidate.id),
                            "name" to Json.Str(candidate.name),
                            "identifier" to Json.Str(candidate.identifier),
                        ),
                    )
                } else {
                    skipped.items.add(skip(candidate.id, candidate.name, "DELETE failed: $detail"))
                }
            }
        } finally {
            if (p2pWaiter === waiter) p2pWaiter = null
            waiter.completeExceptionally(IllegalStateException("release finished"))
            runCatching { sync.removeGroup() }
            runCatching { sync.close() }
        }
        return obj("released" to released, "skipped" to skipped)
    }

    private fun deleteRemote(ip: String, identifier: String): Pair<Boolean, String> {
        val url = "http://$ip:$DELETE_PORT/v1/files/?id=" + URLEncoder.encode(identifier, "UTF-8")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "DELETE"
            connectTimeout = 5_000
            readTimeout = 15_000
            useCaches = false
        }
        return try {
            val code = connection.responseCode
            val body = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty().trim()
            if (code in 200..299) true to "HTTP $code"
            else false to ("HTTP $code" + if (body.isEmpty()) "" else ": ${body.take(200)}")
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        } finally {
            connection.disconnect()
        }
    }

    /** Maps a MediaStore DISPLAY_NAME back to the glasses MediaFile (its [GlassesEvents.MediaFile.id] is the identifier). */
    private fun glassesMediaFor(ui: UiState, displayName: String): GlassesEvents.MediaFile? {
        fun matches(file: GlassesEvents.MediaFile): Boolean {
            if (file.id == displayName) return true
            if (GallerySaver.fileName(file.id) == displayName) return true
            val base = file.id.substringAfterLast('/')
            return base != file.id && GallerySaver.fileName(base) == displayName
        }
        return ui.media.firstOrNull(::matches) ?: ui.pending.firstOrNull(::matches)
    }

    /**
     * Age of a gallery item, using the newest of DATE_TAKEN and DATE_ADDED so the
     * releaseMinAgeMinutes guard must pass on both clocks.
     */
    private fun newestMillis(dateTaken: Long, dateAddedSeconds: Long): Long {
        val added = if (dateAddedSeconds > 0) dateAddedSeconds * 1000L else 0L
        val taken = when {
            dateTaken <= 0 -> 0L
            dateTaken > 100_000_000_000L -> dateTaken
            else -> dateTaken * 1000L
        }
        return maxOf(added, taken)
    }

    private fun skip(id: Long, name: String, reason: String): Json.Obj = obj(
        "id" to num(id),
        "name" to Json.Str(name),
        "reason" to Json.Str(reason),
    )

    // ------------------------------------------------------------- MediaStore

    private data class MediaRow(
        val id: Long,
        val name: String,
        val size: Long,
        val dateAdded: Long,
        val dateTaken: Long,
        val mime: String,
        val uri: Uri,
        val collection: String,
    )

    private data class ListedRow(
        val id: Long,
        val name: String,
        val size: Long,
        val dateAdded: Long,
        val collection: String,
        val mime: String,
    )

    /** Images / Video / Audio collections under VOLUME_EXTERNAL_PRIMARY (external before API 29). */
    private fun collections(): List<Pair<String, Uri>> {
        val volume = if (Build.VERSION.SDK_INT >= 29) MediaStore.VOLUME_EXTERNAL_PRIMARY else "external"
        return listOf(
            "images" to MediaStore.Images.Media.getContentUri(volume),
            "videos" to MediaStore.Video.Media.getContentUri(volume),
            "audio" to MediaStore.Audio.Media.getContentUri(volume),
        )
    }

    @Suppress("DEPRECATION")
    private fun pathColumn(): String =
        if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA

    private fun pathLike(): String = "%GlassesConnect%"

    /** Finds one GlassesConnect media row by MediaStore _ID across the three collections. */
    private fun findRow(ctx: Context, id: Long): MediaRow? {
        val selection = "${MediaStore.MediaColumns._ID}=? AND ${pathColumn()} LIKE ?"
        val selectionArgs = arrayOf(id.toString(), pathLike())
        for ((label, collection) in collections()) {
            val columns = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.MIME_TYPE,
                if (label == "audio") MediaStore.MediaColumns.DATE_ADDED else MediaStore.MediaColumns.DATE_TAKEN,
            )
            ctx.contentResolver.query(collection, columns, selection, selectionArgs, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    return MediaRow(
                        id = cursor.getLong(0),
                        name = cursor.getString(1).orEmpty(),
                        size = cursor.getLong(2),
                        dateAdded = cursor.getLong(3),
                        mime = cursor.getString(4).orEmpty(),
                        // Audio has no DATE_TAKEN; index 5 repeats DATE_ADDED there and is ignored.
                        dateTaken = if (label == "audio") 0L else cursor.getLong(5),
                        uri = ContentUris.withAppendedId(collection, cursor.getLong(0)),
                        collection = label,
                    )
                }
            }
        }
        return null
    }

    private fun todayCounts(ctx: Context, startSeconds: Long): LongArray {
        val out = LongArray(3)
        collections().forEachIndexed { index, (_, collection) ->
            out[index] = runCatching {
                ctx.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${pathColumn()} LIKE ? AND ${MediaStore.MediaColumns.DATE_ADDED} >= ?",
                    arrayOf(pathLike(), startSeconds.toString()),
                    null,
                )?.use { it.count.toLong() } ?: 0L
            }.getOrDefault(0L)
        }
        return out
    }

    private fun startOfTodaySeconds(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis / 1000L

    private fun mimeFromName(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "png" -> "image/png"
        "heic" -> "image/heic"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "ogg", "opus" -> "audio/ogg"
        "wav" -> "audio/wav"
        else -> "application/octet-stream"
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------- GET /files

    private fun filesRoute(ctx: Context): Route = Route("/files") { query -> filesResponse(ctx, query) }

    private fun filesResponse(ctx: Context, query: Map<String, String>): RouteResponse {
        val id = query["id"]?.trim()?.toLongOrNull()
            ?: return RouteResponse(400, "application/json", jsonError("missing or invalid 'id' (MediaStore _ID)"))
        val row = findRow(ctx, id)
            ?: return RouteResponse(404, "application/json", jsonError("no media with _ID $id in the GlassesConnect folder"))
        val stream = try {
            ctx.contentResolver.openInputStream(row.uri)
        } catch (e: Exception) {
            return RouteResponse(500, "application/json", jsonError("cannot open media _ID $id: ${e.message}"))
        }
        val bytes = try {
            stream?.use { it.readBytes() }
        } catch (e: Exception) {
            return RouteResponse(500, "application/json", jsonError("cannot read media _ID $id: ${e.message}"))
        } ?: return RouteResponse(404, "application/json", jsonError("no readable stream for media _ID $id"))
        return RouteResponse(200, row.mime.ifBlank { mimeFromName(row.name) }, bytes)
    }

    private fun jsonError(message: String): ByteArray =
        Json.write(obj("error" to Json.Str(message))).toByteArray(Charsets.UTF_8)

    // ------------------------------------------------------ JSON arguments / schema

    private fun obj(vararg pairs: Pair<String, Json>): Json.Obj {
        val map = LinkedHashMap<String, Json>()
        for ((key, value) in pairs) map[key] = value
        return Json.Obj(map)
    }

    private fun num(value: Long): Json.Num = Json.Num(value.toString())

    private fun Json.Obj.requiredLong(key: String): Long =
        optionalLong(key) ?: throw IllegalArgumentException("Missing required integer argument '$key'")

    private fun Json.Obj.optionalLong(key: String): Long? {
        val value = entries[key] ?: return null
        return when (value) {
            is Json.Num -> {
                if (!value.isIntegral) throw IllegalArgumentException("Argument '$key' must be an integer")
                value.toLong()
            }
            is Json.Str -> value.value.trim().toLongOrNull()
                ?: throw IllegalArgumentException("Argument '$key' must be an integer")
            is Json.Null -> null
            else -> throw IllegalArgumentException("Argument '$key' must be an integer")
        }
    }

    private fun Json.Obj.requiredString(key: String): String {
        val value = entries[key] as? Json.Str
            ?: throw IllegalArgumentException("Missing required string argument '$key'")
        if (value.value.isBlank()) throw IllegalArgumentException("Argument '$key' must not be blank")
        return value.value
    }

    private fun Json.Obj.requiredIdArray(key: String): List<Long> {
        val array = entries[key] as? Json.Arr
            ?: throw IllegalArgumentException("Argument '$key' must be an array of MediaStore _ID integers")
        if (array.items.isEmpty()) throw IllegalArgumentException("Argument '$key' must not be empty")
        return array.items.map { item ->
            when (item) {
                is Json.Num -> {
                    if (!item.isIntegral) throw IllegalArgumentException("'$key' must contain only integers")
                    item.toLong()
                }
                is Json.Str -> item.value.trim().toLongOrNull()
                    ?: throw IllegalArgumentException("'$key' must contain only integers, got '${item.value}'")
                else -> throw IllegalArgumentException("'$key' must contain only integers")
            }
        }.distinct()
    }

    private fun schema(vararg properties: Pair<String, Json.Obj>, required: List<String> = emptyList()): Json.Obj {
        val props = LinkedHashMap<String, Json>()
        for ((name, value) in properties) props[name] = value
        return obj(
            "type" to Json.Str("object"),
            "properties" to Json.Obj(props),
            "required" to Json.Arr(required.mapTo(mutableListOf<Json>()) { Json.Str(it) }),
            "additionalProperties" to Json.Bool(false),
        )
    }

    private fun intProp(description: String): Json.Obj =
        obj("type" to Json.Str("integer"), "description" to Json.Str(description))

    private fun strProp(description: String): Json.Obj =
        obj("type" to Json.Str("string"), "description" to Json.Str(description))

    private fun intArrayProp(description: String): Json.Obj = obj(
        "type" to Json.Str("array"),
        "items" to obj("type" to Json.Str("integer")),
        "description" to Json.Str(description),
    )
}
