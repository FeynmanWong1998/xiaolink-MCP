package wtf.mahdi.glassesconnect.agentbridge

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import wtf.mahdi.glassesconnect.ai.MsbcDecoder
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.sqrt

/**
 * F6 voice turn, app side: glasses wake-up -> capture the AIVS voice channel -> silence stop ->
 * signed webhook POST. The answer is spoken by the existing `glasses_speak` MCP tool; this class
 * only listens and sends and never waits for a reply.
 *
 * Segmented capture (voice-v2): the glasses firmware closes its microphone window after ~5 s on
 * its own (STOP_CAPTURE instruction, "own timeout"). A turn is therefore built from capture
 * segments, each written to a temporary PCM file. When the glasses close a window while the
 * segment carried voiced audio and the turn is still below voiceMaxSeconds, the turn chains:
 * it sends `GlassesCommands.aivsWake()` to reopen the microphone and starts the next segment.
 * Silence (voiceSilenceMs of trailing silence) or the maximum length finalizes the turn: the
 * segments are stitched into one WAV cache file (a single 44-byte header written then) and POSTed.
 * With `voiceChain=false` the old single-window behaviour is kept (no continuation wake).
 *
 * Walkie-talkie stop: an AivsWakeUp while Listening (including during a chain) is the user's
 * second long-press = manual end of the turn: it finalizes and POSTs at once instead of
 * starting a new turn. A wake inside [CHAIN_WAKE_GUARD_MS] after our own continuation wake is
 * treated as the glasses' echo of that wake and ignored (it must not end the chained turn).
 *
 * States: Idle -> (wake while voiceAssistant=agent) Listening -> (silence > voiceSilenceMs or
 * total > voiceMaxSeconds) Thinking -> POST -> Idle. A STOP_CAPTURE while Listening does not
 * finish the turn by itself: it closes the current segment and either chains (new segment) or
 * finalizes. AivsWakeUp within 1 s after a finalize is ignored (glasses echo / leftover event).
 *
 * Listening drives AivsStatus Listening (voice 2, tts 0) and writes the decoded 16 kHz mono
 * s16le PCM to segment files; Thinking drives AivsStatus Thinking (voice 3 standby, tts 2
 * thinking), builds the JSON body and POSTs it with OkHttp (fire-and-forget, 10 s timeout, one
 * retry 5 s later, the outcome is only logged), then reports Idle (0/0).
 *
 * POST contract (frozen):
 *   URL    settings.webhookUrl
 *   header Content-Type: application/json
 *   header X-Webhook-Timestamp: <unix seconds>
 *   header X-Webhook-Signature-V2: hex(hmac_sha256(secret, "<timestamp>" + "." + body))
 *   body   {"type":"voice_turn","audio_b64":"<WAV base64>","duration_ms":N,"ts":N}
 *
 * The MCP server is untouched: commands reach the glasses only through [sendToGlasses]
 * (GlassesController.send), and the `glasses_speak` tool keeps its own playback path.
 */
class VoiceTurn(
    /** Read at the start and at the end of each turn, so changed settings apply immediately. */
    private val config: () -> Config,
    private val sendToGlasses: (ByteArray) -> Unit,
    /** Fresh destination for the next WAV (cacheDir), called once per turn at finalize. */
    private val wavFile: () -> File,
    /** Fresh temporary PCM file for capture segment [index] (1-based, cacheDir). */
    private val segmentFile: (Int) -> File,
    private val log: (String) -> Unit,
) {
    /** Settings snapshot of one turn (BridgeSettings: webhookUrl, webhookSecret, voiceSilenceMs, voiceMaxSeconds, voiceChain). */
    data class Config(
        val webhookUrl: String = "",
        val webhookSecret: String = "",
        val voiceSilenceMs: Int = 2500,
        val voiceMaxSeconds: Int = 120,
        val voiceChain: Boolean = true,
        /** AGENT-BRIDGE: voiced-packet RMS floor (BridgeSettings.voiceRmsThreshold); [VOICE_RMS] is the default. */
        val voiceRmsThreshold: Double = VOICE_RMS,
    )

    private enum class Phase { Idle, Listening, Thinking }

    /** Outcome of one POST attempt: OK (2xx), FAILED (network / non-2xx, worth a retry), SKIPPED (nothing to send). */
    private enum class PostResult { OK, FAILED, SKIPPED }

    /** Single worker for state changes, segment writes and the POST (packets can queue behind it). */
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "agentbridge-voice").apply { isDaemon = true }
    }

    /** One decoder per stream: its synthesis filter keeps state across mSBC frames. */
    private val decoder = MsbcDecoder()

    private val client = OkHttpClient.Builder()
        .connectTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .writeTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .callTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    private var phase = Phase.Idle
    /** Completed capture segments of the current turn, in order (temporary PCM files). */
    private val segments = mutableListOf<File>()
    private var segOut: FileOutputStream? = null
    private var segFile: File? = null
    private var segIndex = 0
    /** Bytes written to the current segment. */
    private var segBytes = 0L
    /** True once a packet above [VOICE_RMS] was heard in the current segment. */
    private var segVoiced = false
    /** Highest packet RMS seen in the current segment (calibration evidence for the close log). */
    private var segMaxRms = 0.0
    /** AGENT-BRIDGE: voiced-packet RMS floor of the current turn (config() snapshot taken in [startTurn]). */
    private var rmsThreshold = VOICE_RMS
    /** Bytes across all segments of the turn so far. */
    private var totalBytes = 0L
    private var startedAt = 0L
    /** Start of the trailing silence: the wake time, then the time of the last voiced packet. */
    private var lastVoiceAt = 0L
    /** True once a packet above [VOICE_RMS] was heard in this turn. */
    private var heard = false
    /** Wall clock of the last finalize; wake-ups inside [FINALIZE_DEBOUNCE_MS] are ignored. */
    private var lastFinalizeAt = 0L
    /** Wall clock of our last continuation wake; a wake inside [CHAIN_WAKE_GUARD_MS] is its echo. */
    private var lastChainWakeAt = 0L
    private var watchdog: ScheduledFuture<*>? = null

    /** Glasses reported an AIVS wake-up: they are already streaming the microphone. */
    fun onWake() = worker.execute {
        if (phase == Phase.Thinking) {
            log("Voice: wake ignored (thinking)")
            return@execute
        }
        if (System.currentTimeMillis() - lastFinalizeAt < FINALIZE_DEBOUNCE_MS) {
            log("Voice: wake ignored (debounce after finalize)")
            return@execute
        }
        if (phase == Phase.Listening) {
            // Walkie-talkie: a second long-press during capture ends the turn instead of starting one.
            if (System.currentTimeMillis() - lastChainWakeAt < CHAIN_WAKE_GUARD_MS) {
                log("Voice: wake ignored (echo of the continuation wake)")
                return@execute
            }
            log("Voice: wake while listening (second long-press) -> finalize now")
            collectSegment("manual stop (wake during capture)", allowChain = false)
            return@execute
        }
        startTurn()
    }

    /**
     * Voice channel packet (VoiceMassData). Only cmd 2 (DATA) with massType 1 (FIRST_VOICE) or
     * 2 (FOLLOW_VOICE) carries the question; the payload after the 12-byte header is mSBC.
     */
    fun onVoice(data: ByteArray) {
        if (data.size <= VOICE_HEADER || data[1].toInt() != 2) return
        val type = ((data[4].toInt() and 255) shl 8) or (data[5].toInt() and 255)
        if (type != 1 && type != 2) return
        worker.execute {
            if (phase != Phase.Listening) return@execute
            val pcm = decoder.decode(data.copyOfRange(VOICE_HEADER, data.size))
            if (pcm.isNotEmpty()) appendPcm(pcm)
        }
    }

    /**
     * Glasses closed the microphone window (STOP_CAPTURE instruction, e.g. their ~5 s own timeout).
     * Closes the current segment and either chains a new one (voiced segment, under the limit,
     * voiceChain on) or finalizes the turn.
     */
    fun onGlassesStopCapture() = worker.execute {
        if (phase != Phase.Listening) return@execute
        collectSegment("glasses closed the capture window", allowChain = true)
    }

    /** Stops the worker and drops an in-flight capture (agent bridge stopped). */
    fun stop() {
        runCatching {
            worker.execute {
                watchdog?.cancel(false)
                watchdog = null
                discardSegments()
                phase = Phase.Idle
            }
        }
        worker.shutdown()
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }

    // --------------------------------------------------------------- listening

    private fun startTurn() {
        watchdog?.cancel(false)
        watchdog = null
        discardSegments()
        decoder.reset()
        val now = System.currentTimeMillis()
        startedAt = now
        lastVoiceAt = now
        heard = false
        totalBytes = 0
        segIndex = 0
        // AGENT-BRIDGE: snapshot the user's VAD threshold for this turn (BridgeSettings.voiceRmsThreshold).
        rmsThreshold = config().voiceRmsThreshold.let { if (it.isFinite() && it > 0.0) it else VOICE_RMS }
        phase = Phase.Listening
        if (!openSegment()) {
            returnToIdle()
            return
        }
        sendToGlasses(GlassesCommands.aivsStatus(2, 0))
        watchdog = worker.scheduleWithFixedDelay(Runnable { checkTimeout() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        log("Voice: listening")
    }

    /** Opens the next segment file; a fresh temporary PCM file per capture window. */
    private fun openSegment(): Boolean {
        segIndex += 1
        val next = runCatching { segmentFile(segIndex) }.getOrElse {
            log("Voice: cannot allocate segment $segIndex: ${it.message}")
            return false
        }
        val stream = runCatching { FileOutputStream(next) }.getOrElse {
            log("Voice: cannot create ${next.name}: ${it.message}")
            return false
        }
        segFile = next
        segOut = stream
        segBytes = 0
        segVoiced = false
        segMaxRms = 0.0
        return true
    }

    private fun closeSegment() {
        val stream = segOut
        segOut = null
        if (stream != null) runCatching { stream.close() }.onFailure { log("Voice: segment close failed: ${it.message}") }
        val target = segFile
        segFile = null
        if (target != null) segments += target
    }

    /** Closes the current segment and deletes every segment file of the turn. */
    private fun discardSegments() {
        closeSegment()
        segments.forEach { runCatching { it.delete() } }
        segments.clear()
        segBytes = 0
        segVoiced = false
    }

    private fun appendPcm(pcm: ByteArray) {
        val stream = segOut ?: return
        val wrote = runCatching { stream.write(pcm) }.isSuccess
        if (!wrote) {
            log("Voice: segment write failed")
            return
        }
        segBytes += pcm.size
        totalBytes += pcm.size
        val level = rms(pcm)
        if (level > segMaxRms) segMaxRms = level
        // AGENT-BRIDGE: voiced check against the threshold snapshot (default VOICE_RMS).
        if (level >= rmsThreshold) {
            segVoiced = true
            heard = true
            lastVoiceAt = System.currentTimeMillis()
        }
        if (totalBytes == pcm.size.toLong()) log("Voice: first PCM ${pcm.size} B, rms=${level.toInt()}")
    }

    private fun checkTimeout() {
        if (phase != Phase.Listening) return
        val cfg = config()
        val now = System.currentTimeMillis()
        val silenceMs = cfg.voiceSilenceMs.coerceAtLeast(0).toLong()
        val maxMs = cfg.voiceMaxSeconds.coerceAtLeast(1) * 1000L
        // Before the first voiced frame give the user a little longer than the trailing silence.
        val quietLimit = if (heard) silenceMs else maxOf(silenceMs, WAKE_GRACE_MS)
        when {
            now - startedAt >= maxMs -> collectSegment("max length $maxMs ms", allowChain = false)
            now - lastVoiceAt >= quietLimit ->
                collectSegment(if (heard) "silence $quietLimit ms" else "no speech in $quietLimit ms", allowChain = false)
        }
    }

    /**
     * Closes the current segment and decides what happens next: a voiced segment below the
     * maximum length chains another capture window (aivsWake) when [allowChain] and voiceChain
     * are on; otherwise (silent segment = the user finished, limit reached, chaining disabled)
     * the turn is finalized. Silence-driven segment ends never chain: trailing silence is the
     * "user finished" signal, so chaining there would only add idle time.
     */
    private fun collectSegment(reason: String, allowChain: Boolean) {
        if (phase != Phase.Listening) return
        closeSegment()
        val cfg = config()
        val maxMs = cfg.voiceMaxSeconds.coerceAtLeast(1) * 1000L
        val elapsedMs = totalBytes / PCM_BYTES_PER_MS
        val voiced = segVoiced
        val atLimit = elapsedMs >= maxMs
        val chain = allowChain && cfg.voiceChain && voiced && !atLimit
        log("Voice: segment $segIndex closed ($reason): ${segBytes / PCM_BYTES_PER_MS} ms, voiced=$voiced, rmsMax=${segMaxRms.toInt()}, total $elapsedMs/${maxMs} ms")
        if (chain) {
            sendToGlasses(GlassesCommands.aivsWake())
            lastChainWakeAt = System.currentTimeMillis()
            if (!openSegment()) {
                finishTurn("cannot open the next capture segment")
                return
            }
            sendToGlasses(GlassesCommands.aivsStatus(2, 0))
            log("Voice: chaining capture window ${segIndex} (aivsWake)")
            return
        }
        finishTurn(
            when {
                atLimit -> "max length $maxMs ms"
                voiced && !cfg.voiceChain -> "$reason, chain disabled"
                voiced && !allowChain -> "$reason, user finished"
                else -> "$reason, segment silent"
            },
        )
    }

    private fun finishTurn(reason: String) {
        if (phase != Phase.Listening) return
        watchdog?.cancel(false)
        watchdog = null
        closeSegment()
        sendToGlasses(GlassesCommands.aivsStopCapture())
        if (!heard) {
            // True silence (mic woke but nobody spoke): drop the turn instead of POSTing noise.
            log("Voice: silent turn (no speech) — dropped")
            segments.forEach { runCatching { it.delete() } }
            segments.clear()
            totalBytes = 0
            segBytes = 0
            lastFinalizeAt = System.currentTimeMillis()
            returnToIdle()
            return
        }
        val parts = segments.toList()
        segments.clear()
        val dataBytes = totalBytes
        totalBytes = 0
        segBytes = 0
        val durationMs = dataBytes / PCM_BYTES_PER_MS
        log("Voice: turn ended ($reason): $durationMs ms, $dataBytes B PCM in ${parts.size} segment(s)")
        val wav = stitchWav(parts, dataBytes)
        if (wav == null || !wav.exists() || wav.length() <= WAV_HEADER) {
            wav?.delete()
            log("Voice: nothing heard; nothing to send")
            lastFinalizeAt = System.currentTimeMillis()
            returnToIdle()
            return
        }
        phase = Phase.Thinking
        sendToGlasses(GlassesCommands.aivsStatus(3, 2))
        val cfg = config()
        val first = postTurn(cfg, wav, durationMs)
        if (first == PostResult.FAILED) {
            log("Voice: POST failed; retrying once in ${RETRY_DELAY_MS / 1000} s")
            runCatching { Thread.sleep(RETRY_DELAY_MS) }
            when (postTurn(cfg, wav, durationMs)) {
                PostResult.OK -> log("Voice: retry succeeded")
                PostResult.FAILED -> log("Voice: retry failed; giving up on this turn")
                PostResult.SKIPPED -> Unit
            }
        }
        wav.delete()
        lastFinalizeAt = System.currentTimeMillis()
        returnToIdle()
    }

    private fun returnToIdle() {
        phase = Phase.Idle
        sendToGlasses(GlassesCommands.aivsStatus(0, 0))
    }

    // ------------------------------------------------------------------- WAV

    /**
     * Stitches the segment PCM files into one WAV: the 44-byte header is written once with the
     * final data size, then every segment's bytes are copied in order. Segment files are deleted.
     */
    private fun stitchWav(parts: List<File>, dataBytes: Long): File? {
        val target = runCatching { wavFile() }.getOrElse {
            log("Voice: cannot allocate WAV file: ${it.message}")
            parts.forEach { runCatching { it.delete() } }
            return null
        }
        val size = dataBytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val result = runCatching {
            FileOutputStream(target).use { stream ->
                stream.write(wavHeader(size))
                val buffer = ByteArray(64 * 1024)
                for (part in parts) {
                    part.inputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            stream.write(buffer, 0, read)
                        }
                    }
                }
            }
        }
        result.onFailure { log("Voice: WAV stitch failed: ${it.message}") }
        parts.forEach { runCatching { it.delete() } }
        if (result.isFailure) {
            runCatching { target.delete() }
            return null
        }
        return target
    }

    /** Standard 44-byte RIFF/WAVE header: PCM, mono, 16 kHz, 16-bit little endian. */
    private fun wavHeader(dataSize: Int): ByteArray {
        val header = ByteArray(WAV_HEADER)
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII))
        b.putInt(36 + dataSize)
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII))
        b.putInt(16) // fmt chunk size
        b.putShort(1.toShort()) // PCM
        b.putShort(1.toShort()) // mono
        b.putInt(SAMPLE_RATE)
        b.putInt(SAMPLE_RATE * 2) // byte rate: 16 kHz * 2 B
        b.putShort(2.toShort()) // block align
        b.putShort(16.toShort()) // bits per sample
        b.put("data".toByteArray(Charsets.US_ASCII))
        b.putInt(dataSize)
        return header
    }

    /** RMS of 16-bit little-endian mono samples; speech is well above [VOICE_RMS], silence near 0. */
    private fun rms(pcm: ByteArray): Double {
        val samples = pcm.size / 2
        if (samples == 0) return 0.0
        var sum = 0.0
        for (i in 0 until samples) {
            val lo = pcm[i * 2].toInt() and 255
            val hi = pcm[i * 2 + 1].toInt()
            val s = (lo or (hi shl 8)).toShort().toInt()
            sum += s.toDouble() * s
        }
        return sqrt(sum / samples)
    }

    // ------------------------------------------------------------------ POST

    private fun postTurn(cfg: Config, wav: File, durationMs: Long): PostResult {
        val url = cfg.webhookUrl.trim()
        if (url.isEmpty()) {
            log("Voice: webhookUrl is not set; turn dropped")
            return PostResult.SKIPPED
        }
        val wavBytes = runCatching { wav.readBytes() }.getOrElse {
            log("Voice: cannot read ${wav.name}: ${it.message}")
            return PostResult.SKIPPED
        }
        val ts = System.currentTimeMillis() / 1000L
        val body = buildString {
            append("{\"type\":\"voice_turn\",\"audio_b64\":\"")
            append(Base64.encodeToString(wavBytes, Base64.NO_WRAP))
            append("\",\"duration_ms\":")
            append(durationMs)
            append(",\"ts\":")
            append(ts)
            append('}')
        }
        val secret = cfg.webhookSecret
        val signature = if (secret.isEmpty()) {
            log("Voice: webhookSecret is empty; the signature header will not verify")
            ""
        } else {
            hmacSha256Hex(secret, "$ts.$body")
        }
        val request = try {
            Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("X-Webhook-Timestamp", ts.toString())
                .header("X-Webhook-Signature-V2", signature)
                .post(body.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: Exception) {
            log("Voice: invalid webhookUrl '$url': ${e.message}")
            return PostResult.SKIPPED
        }
        val started = System.currentTimeMillis()
        return try {
            client.newCall(request).execute().use { response ->
                val text = runCatching { response.body?.string() }.getOrNull().orEmpty().trim()
                log(
                    "Voice: POST ${request.url} -> HTTP ${response.code} in ${System.currentTimeMillis() - started} ms" +
                        if (text.isEmpty()) "" else ": ${text.take(200)}",
                )
                if (response.code in 200..299) PostResult.OK else PostResult.FAILED
            }
        } catch (e: Exception) {
            log(
                "Voice: POST ${request.url} failed after ${System.currentTimeMillis() - started} ms: " +
                    (e.message ?: e.javaClass.simpleName),
            )
            PostResult.FAILED
        }
    }

    private fun hmacSha256Hex(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** VoiceMassData header: b0 cmd, b1 cmd=2 DATA, b2..b3, b4..b5 massType, b6..b9, b10..b11; payload after. */
        const val VOICE_HEADER = 12
        const val SAMPLE_RATE = 16000
        const val WAV_HEADER = 44
        /** 16 kHz mono s16le = 32000 B/s = 32 B per ms. */
        const val PCM_BYTES_PER_MS = 32L
        /**
         * PCM RMS above this counts as voiced audio. Calibrated against the real AIVS mic path
         * (2026-12-27, decoded 16 kHz mono): silence floor 1-10, speech 30-358 (bulk 50-200);
         * 20 keeps roughly 3x margin on both sides.
         */
        const val VOICE_RMS = 20.0
        /** Grace before the first voiced frame, so a slow start does not end the turn. */
        const val WAKE_GRACE_MS = 5_000L
        const val TICK_MS = 100L
        const val POST_TIMEOUT_S = 10L
        /** AivsWakeUp inside this window after a finalize is an echo / leftover and is ignored. */
        const val FINALIZE_DEBOUNCE_MS = 1_000L
        /** AivsWakeUp inside this window after our continuation wake is its echo, not a second press. */
        const val CHAIN_WAKE_GUARD_MS = 1_500L
        /** Delay before the single POST retry. */
        const val RETRY_DELAY_MS = 5_000L
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
