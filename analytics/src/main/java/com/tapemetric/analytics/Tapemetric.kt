/*
 * Tapemetric.kt — public API for the Tapemetric Analytics SDK on Android.
 *
 * Maven: com.tapemetric:analytics:1.0.0
 * Docs:  https://tapemetric.com/docs/sdk/android
 */
package com.tapemetric.analytics

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

enum class PlanType(val value: String) {
    SVOD("svod"), AVOD("avod"), TVOD("tvod"), FREE("free");
}

data class TapemetricConfig(
    val apiKey: String,
    val apiUrl: String = "https://ingest.tapemetric.com",
    val flushIntervalMs: Long = 10_000,
    val maxBatchSize: Int = 50,
    val debug: Boolean = false,
)

data class TrackContent(
    val contentId: String,
    val contentType: String? = null,
    val contentTitle: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
)

data class PlaybackState(
    val positionSec: Double,
    val durationSec: Double? = null,
    val bitrateKbps: Int? = null,
)

/**
 * Mutable live-match context. While a match is active, every event the SDK
 * emits is auto-stamped with these fields so analytics queries can group
 * by phase and correlate viewer behavior with what was on screen.
 *
 * `getLatencyMs` is invoked per event so heartbeats reflect current
 * live-edge drift rather than a stale measurement.
 */
data class LiveMatchContext(
    val matchId: String,
    var phase: String? = null,
    var matchClockSec: Int? = null,
    var scoreA: Int? = null,
    var scoreB: Int? = null,
    val getLatencyMs: (() -> Int?)? = null,
)

object Tapemetric {

    private const val PREFS_NAME = "tapemetric_analytics"
    private const val KEY_AID = "anonymous_id"
    private const val KEY_SID = "session_id"
    private const val SESSION_TIMEOUT_MS = 30 * 60 * 1000L
    private const val TAG = "Tapemetric"

    private var config: TapemetricConfig? = null
    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null

    private lateinit var anonymousId: String
    private lateinit var sessionId: String
    @Volatile private var sessionTouchedAt: Long = 0L
    @Volatile private var userId: String? = null
    @Volatile private var userPlan: PlanType? = null
    @Volatile private var liveMatch: LiveMatchContext? = null
    @Volatile private var liveSegment: String? = null
    @Volatile private var liveSegmentIndex: Int? = null

    private val queue = CopyOnWriteArrayList<JSONObject>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var flushJob: Job? = null
    private var heartbeatJob: Job? = null
    @Volatile private var activeContent: TrackContent? = null
    @Volatile private var activePlayback: PlaybackState? = null

    /** Configure the SDK. Call once from Application.onCreate(). */
    @JvmStatic
    fun configure(context: Context, config: TapemetricConfig) {
        this.appContext = context.applicationContext
        this.config = config
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        anonymousId = prefs!!.getString(KEY_AID, null) ?: UUID.randomUUID().toString().also {
            prefs!!.edit().putString(KEY_AID, it).apply()
        }
        sessionId = prefs!!.getString(KEY_SID, null) ?: UUID.randomUUID().toString().also {
            prefs!!.edit().putString(KEY_SID, it).apply()
        }
        sessionTouchedAt = System.currentTimeMillis()

        startFlushLoop()
        registerLifecycleObserver()
    }

    /** Identify the current user. Call after login. */
    @JvmStatic
    fun identify(userId: String, plan: PlanType? = null, traits: Map<String, Any>? = null) {
        this.userId = userId
        if (plan != null) this.userPlan = plan
        val props = JSONObject()
        if (traits != null) props.put("traits", JSONObject(traits))
        enqueue("identify", properties = props)
    }

    /** Clear user state on logout. */
    @JvmStatic
    fun reset() {
        flush(useBeacon = true)
        userId = null
        userPlan = null
        sessionId = UUID.randomUUID().toString()
        prefs?.edit()?.putString(KEY_SID, sessionId)?.apply()
    }

    // ── Playback events ────────────────────────────────────────────────
    @JvmStatic
    fun trackPlayStart(content: TrackContent, playback: PlaybackState? = null) {
        activeContent = content
        activePlayback = playback ?: PlaybackState(positionSec = 0.0)
        startHeartbeat()
        enqueue("play_start", content = content, playback = activePlayback)
    }

    @JvmStatic
    fun trackPause(playback: PlaybackState) {
        activePlayback = playback
        enqueue("pause", content = activeContent, playback = playback)
    }

    @JvmStatic
    fun trackResume(playback: PlaybackState) {
        activePlayback = playback
        enqueue("resume", content = activeContent, playback = playback)
    }

    @JvmStatic
    fun trackBuffer(durationMs: Int, playback: PlaybackState) {
        enqueue("buffer", content = activeContent, playback = playback,
            extras = mapOf("buffer_duration_ms" to durationMs))
    }

    @JvmStatic
    fun trackSeek(fromSec: Double, toSec: Double, playback: PlaybackState) {
        val props = JSONObject().put("from_sec", fromSec).put("to_sec", toSec)
        enqueue("seek", content = activeContent, playback = playback, properties = props)
    }

    @JvmStatic
    fun trackBitrateChange(bitrateKbps: Int, playback: PlaybackState) {
        enqueue("bitrate_change", content = activeContent, playback = playback,
            extras = mapOf("bitrate_kbps" to bitrateKbps))
    }

    @JvmStatic
    fun trackComplete(playback: PlaybackState) {
        stopHeartbeat()
        enqueue("complete", content = activeContent, playback = playback)
        activeContent = null
        activePlayback = null
    }

    @JvmStatic
    fun trackError(code: String, message: String, fatal: Boolean = false) {
        val props = JSONObject().put("code", code).put("message", message).put("fatal", fatal)
        enqueue("error", content = activeContent, properties = props)
        if (fatal) stopHeartbeat()
    }

    @JvmStatic
    fun trackPurchase(
        amountInr: Double,
        plan: PlanType? = null,
        currency: String = "INR",
        orderId: String? = null,
        contentId: String? = null,
    ) {
        val props = JSONObject().put("currency", currency)
        plan?.let { props.put("plan", it.value) }
        orderId?.let { props.put("orderId", it) }
        val extras = mapOf("revenue_inr" to amountInr)
        if (contentId != null) {
            enqueue("purchase", content = TrackContent(contentId = contentId),
                properties = props, extras = extras)
        } else {
            enqueue("purchase", properties = props, extras = extras)
        }
        plan?.let { userPlan = it }
    }

    @JvmStatic
    fun trackPageView(properties: Map<String, Any>? = null) {
        enqueue("page_view", properties = properties?.let { JSONObject(it) })
    }

    // ── Live sports ─────────────────────────────────────────────────────

    /** Begin tracking a live match. Subsequent events are stamped with this context. */
    @JvmStatic
    fun startLiveMatch(ctx: LiveMatchContext) {
        liveMatch = ctx
        enqueue(
            "live_join",
            content = TrackContent(contentId = ctx.matchId, contentType = "live"),
        )
    }

    /** Update the active match — score, phase, or match clock. No event is fired. */
    @JvmStatic
    fun updateLiveMatch(
        phase: String? = null,
        matchClockSec: Int? = null,
        scoreA: Int? = null,
        scoreB: Int? = null,
    ) {
        val current = liveMatch ?: return
        if (phase != null) current.phase = phase
        if (matchClockSec != null) current.matchClockSec = matchClockSec
        if (scoreA != null) current.scoreA = scoreA
        if (scoreB != null) current.scoreB = scoreB
    }

    /** Emit a marker event — goal, wicket, half-time, ad-break, manual. */
    @JvmStatic
    @JvmOverloads
    fun trackLiveMarker(kind: String, label: String, properties: Map<String, Any>? = null) {
        val props = JSONObject().put("kind", kind).put("label", label)
        properties?.forEach { (k, v) -> props.put(k, v) }
        enqueue(
            "live_marker",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** Cricket marker: wicket | boundary | six | innings_break | over_complete | milestone. */
    @JvmStatic
    @JvmOverloads
    fun trackCricketEvent(
        kind: String,
        label: String,
        runs: Int? = null,
        wickets: Int? = null,
        overs: Double? = null,
    ) {
        if (runs != null) liveMatch?.scoreA = runs
        val props = JSONObject().put("kind", kind).put("label", label)
        runs?.let { props.put("runs", it) }
        wickets?.let { props.put("wickets", it) }
        overs?.let { props.put("overs", it) }
        enqueue(
            "live_marker",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** Football marker: goal | yellow_card | red_card | penalty | half_time | full_time | substitution. */
    @JvmStatic
    @JvmOverloads
    fun trackFootballEvent(
        kind: String,
        label: String,
        minute: Int? = null,
        homeScore: Int? = null,
        awayScore: Int? = null,
    ) {
        liveMatch?.let { m ->
            if (homeScore != null) m.scoreA = homeScore
            if (awayScore != null) m.scoreB = awayScore
            if (minute != null) m.matchClockSec = minute * 60
        }
        val props = JSONObject().put("kind", kind).put("label", label)
        minute?.let { props.put("minute", it) }
        homeScore?.let { props.put("home_score", it) }
        awayScore?.let { props.put("away_score", it) }
        enqueue(
            "live_marker",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** End the active live match. Call when the viewer leaves the stream. */
    @JvmStatic
    fun stopLiveMatch() {
        val m = liveMatch ?: return
        enqueue(
            "live_leave",
            content = TrackContent(contentId = m.matchId, contentType = "live"),
        )
        liveMatch = null
    }

    // ── Live shows / events ─────────────────────────────────────────────

    /** Begin tracking a live show (concert, awards, talk show, election, watch party). */
    @JvmStatic
    @JvmOverloads
    fun startLiveShow(
        eventId: String,
        segment: String? = null,
        segmentIndex: Int? = null,
        getLatencyMs: (() -> Int?)? = null,
    ) {
        liveMatch = LiveMatchContext(
            matchId = eventId,
            phase = segment,
            getLatencyMs = getLatencyMs,
        )
        liveSegment = segment
        liveSegmentIndex = segmentIndex
        enqueue(
            "live_join",
            content = TrackContent(contentId = eventId, contentType = "live"),
        )
    }

    /** Switch to a new segment. Fires a segment_start marker. */
    @JvmStatic
    @JvmOverloads
    fun setSegment(segment: String, index: Int? = null) {
        if (liveMatch == null) return
        liveSegment = segment
        liveSegmentIndex = index ?: ((liveSegmentIndex ?: -1) + 1)
        liveMatch?.phase = segment
        val props = JSONObject()
            .put("kind", "segment_start")
            .put("label", segment)
        liveSegmentIndex?.let { props.put("segment_index", it) }
        enqueue(
            "live_marker",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** Audience vote. */
    @JvmStatic
    @JvmOverloads
    fun trackVote(option: String, properties: Map<String, Any>? = null) {
        val props = JSONObject().put("option", option)
        properties?.forEach { (k, v) -> props.put(k, v) }
        enqueue(
            "vote",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** Poll response (multi-choice with poll id for grouping). */
    @JvmStatic
    @JvmOverloads
    fun trackPoll(pollId: String, choice: String, properties: Map<String, Any>? = null) {
        val props = JSONObject().put("poll_id", pollId).put("choice", choice)
        properties?.forEach { (k, v) -> props.put(k, v) }
        enqueue(
            "poll_response",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** Lightweight reaction (heart, fire, clap). */
    @JvmStatic
    @JvmOverloads
    fun trackReaction(kind: String, properties: Map<String, Any>? = null) {
        val props = JSONObject().put("kind", kind)
        properties?.forEach { (k, v) -> props.put(k, v) }
        enqueue(
            "reaction",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** Chat message — metadata only, never the body. */
    @JvmStatic
    @JvmOverloads
    fun trackChatMessage(properties: Map<String, Any>? = null) {
        enqueue(
            "chat_message",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = properties?.let { JSONObject(it) },
        )
    }

    /** Tip / donation / super-chat with INR amount. */
    @JvmStatic
    @JvmOverloads
    fun trackDonation(amountInr: Double, properties: Map<String, Any>? = null) {
        enqueue(
            "donation",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = properties?.let { JSONObject(it) },
            extras = mapOf("revenue_inr" to amountInr),
        )
    }

    /** Generic show marker — winner announced, encore, host change. */
    @JvmStatic
    @JvmOverloads
    fun trackShowMarker(kind: String, label: String, properties: Map<String, Any>? = null) {
        val props = JSONObject().put("kind", kind).put("label", label)
        properties?.forEach { (k, v) -> props.put(k, v) }
        enqueue(
            "live_marker",
            content = liveMatch?.let { TrackContent(contentId = it.matchId, contentType = "live") },
            properties = props,
        )
    }

    /** End the live show context. */
    @JvmStatic
    fun stopLiveShow() {
        val m = liveMatch ?: return
        enqueue(
            "live_leave",
            content = TrackContent(contentId = m.matchId, contentType = "live"),
        )
        liveMatch = null
        liveSegment = null
        liveSegmentIndex = null
    }

    /** Force a flush. Call when going to background if you've disabled auto-flush. */
    @JvmStatic
    fun flush(useBeacon: Boolean = false) {
        val cfg = config ?: return
        if (queue.isEmpty()) return
        val batch = queue.toList()
        queue.clear()
        scope.launch { performFlush(cfg, batch, useBeacon) }
    }

    // ── Internals ───────────────────────────────────────────────────────

    private fun startFlushLoop() {
        flushJob?.cancel()
        val cfg = config ?: return
        flushJob = scope.launch {
            while (isActive) {
                delay(cfg.flushIntervalMs)
                flush()
            }
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(30_000)
                val c = activeContent ?: continue
                val p = activePlayback ?: continue
                enqueue("heartbeat", content = c, playback = p)
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun registerLifecycleObserver() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                flush(useBeacon = true)
            }
        })
    }

    private fun enqueue(
        eventType: String,
        content: TrackContent? = null,
        playback: PlaybackState? = null,
        properties: JSONObject? = null,
        extras: Map<String, Any>? = null,
    ) {
        val now = System.currentTimeMillis()
        if (now - sessionTouchedAt > SESSION_TIMEOUT_MS) {
            sessionId = UUID.randomUUID().toString()
            prefs?.edit()?.putString(KEY_SID, sessionId)?.apply()
        }
        sessionTouchedAt = now

        val event = JSONObject().apply {
            put("event_type", eventType)
            put("ts", iso8601(now))
            put("anonymous_id", anonymousId)
            put("session_id", sessionId)
            userId?.let { put("user_id", it) }
            userPlan?.let { put("plan", it.value) }
            content?.let {
                put("content_id", it.contentId)
                it.contentType?.let { v -> put("content_type", v) }
                it.contentTitle?.let { v -> put("content_title", v) }
                it.season?.let { v -> put("season", v) }
                it.episode?.let { v -> put("episode", v) }
            }
            playback?.let {
                put("position_sec", it.positionSec)
                it.durationSec?.let { v -> put("duration_sec", v) }
                it.bitrateKbps?.let { v -> put("bitrate_kbps", v) }
            }
            properties?.let { put("properties", it) }
            extras?.forEach { (k, v) -> put(k, v) }
            put("context", JSONObject().put("device_type", deviceType()))

            // Auto-stamp live match context onto every event while a match is active.
            liveMatch?.let { m ->
                put("live_event_id", m.matchId)
                m.phase?.let { put("live_phase", it) }
                m.matchClockSec?.let { put("live_match_clock_sec", it) }
                m.scoreA?.let { put("live_score_a", it) }
                m.scoreB?.let { put("live_score_b", it) }
                try {
                    m.getLatencyMs?.invoke()?.let { lat ->
                        if (lat >= 0) put("live_latency_ms", lat)
                    }
                } catch (e: Exception) {
                    // don't break event capture
                }
            }
            // Live show segment auto-stamp
            liveSegment?.let { put("live_segment", it) }
            liveSegmentIndex?.let { put("live_segment_index", it) }
        }

        queue.add(event)
        if (config?.debug == true) {
            android.util.Log.d(TAG, "$eventType $event")
        }
        if (queue.size >= (config?.maxBatchSize ?: 50)) flush()
    }

    private suspend fun performFlush(cfg: TapemetricConfig, batch: List<JSONObject>, useBeacon: Boolean) {
        val payload = JSONObject().apply {
            put("events", JSONArray(batch))
        }
        val body = payload.toString().toByteArray(Charsets.UTF_8)

        try {
            withContext(Dispatchers.IO) {
                val url = URL(cfg.apiUrl + "/v1/ingest/events")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("X-API-Key", cfg.apiKey)
                conn.setRequestProperty("User-Agent", "TapemetricAnalytics-Android/1.0.0")
                conn.connectTimeout = if (useBeacon) 3000 else 10000
                conn.readTimeout = if (useBeacon) 3000 else 10000
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                conn.disconnect()
                if (code !in 200..299) {
                    if (cfg.debug) android.util.Log.w(TAG, "ingest returned $code")
                    if (queue.size < 1000) queue.addAll(0, batch)
                }
            }
        } catch (e: Exception) {
            if (cfg.debug) android.util.Log.w(TAG, "flush failed: ${e.message}")
            if (queue.size < 1000) queue.addAll(0, batch)
        }
    }

    private fun iso8601(millis: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(millis))
    }

    private fun deviceType(): String {
        val ctx = appContext ?: return "mobile"
        val isTV = ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
                Configuration.UI_MODE_TYPE_TELEVISION
        if (isTV) return "tv"
        val isTablet = (ctx.resources.configuration.screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK) >=
                Configuration.SCREENLAYOUT_SIZE_LARGE
        return if (isTablet) "tablet" else "mobile"
    }
}
