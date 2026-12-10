package com.klein.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Base64
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

private const val AUTO = -1

// Default playlist used the first time the app is opened.
private const val DEFAULT_M3U_URL =
    "https://raw.githubusercontent.com/elemsaputan-cpu/KleinTV-Channel/refs/heads/main/KleinTV.m3u"

private data class Attempt(val type: Int, val ua: String, val id: Int)

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var attemptPrefs: SharedPreferences
    private lateinit var playerView: PlayerView
    private lateinit var overlayTop: View
    private lateinit var overlayBottom: View
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var gestures: GestureDetector

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var player: ExoPlayer? = null

    private var channels: List<Channel> = emptyList()
    private var index = 0

    // Playback / retry state
    private var token = 0
    private var attempts: List<Attempt> = emptyList()
    private var attempt = 0
    private var workingAttempt = -1
    private var sameRetries = 0
    private var cycles = 0
    private var lastKeyTime = 0L

    private val hideOverlay = Runnable {
        overlayTop.visibility = View.GONE
        overlayBottom.visibility = View.GONE
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("kleintv", Context.MODE_PRIVATE)
        attemptPrefs = getSharedPreferences("kleintv_attempts", Context.MODE_PRIVATE)

        playerView = findViewById(R.id.player)
        overlayTop = findViewById(R.id.overlayTop)
        overlayBottom = findViewById(R.id.overlayBottom)
        titleView = findViewById(R.id.title)
        statusView = findViewById(R.id.status)
        spinner = findViewById(R.id.spinner)

        findViewById<View>(R.id.btnPrev).setOnClickListener { prev() }
        findViewById<View>(R.id.btnNext).setOnClickListener { next() }
        findViewById<View>(R.id.btnList).setOnClickListener { showChannelList() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showMenu() }

        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                toggleOverlay(); return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dy = e2.y - e1.y
                val dx = e2.x - e1.x
                if (Math.abs(dy) > Math.abs(dx) && Math.abs(dy) > 120) {
                    if (dy < 0) next() else prev()
                    return true
                }
                return false
            }
        })
        playerView.setOnTouchListener { _, ev -> gestures.onTouchEvent(ev); true }

        loadSaved()
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
        if (channels.isNotEmpty()) play(index)
    }

    override fun onStop() {
        super.onStop()
        token++
        ui.removeCallbacksAndMessages(null)
        releasePlayer()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    // ---------------------------------------------------------------- remote / keys

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (throttle()) next(); return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (throttle()) prev(); return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (e.repeatCount == 0) showChannelList(); return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (e.repeatCount == 0) showMenu(); return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    showOverlay(); return true
                }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun throttle(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastKeyTime < 250) return false
        lastKeyTime = now
        return true
    }

    private fun next() = play(index + 1)
    private fun prev() = play(index - 1)

    // ---------------------------------------------------------------- overlay / status

    private fun showOverlay() {
        overlayTop.visibility = View.VISIBLE
        overlayBottom.visibility = View.VISIBLE
        ui.removeCallbacks(hideOverlay)
        ui.postDelayed(hideOverlay, 4000)
    }

    private fun toggleOverlay() {
        if (overlayTop.visibility == View.VISIBLE) {
            ui.removeCallbacks(hideOverlay); hideOverlay.run()
        } else showOverlay()
    }

    private fun showStatus(msg: String, spinning: Boolean) {
        statusView.text = msg
        statusView.visibility = View.VISIBLE
        spinner.visibility = if (spinning) View.VISIBLE else View.GONE
    }

    private fun hideStatus() {
        statusView.visibility = View.GONE
        spinner.visibility = View.GONE
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- player

    private fun initPlayer() {
        if (player != null) return
        val renderers = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)
        // Start playing after ~1s of video (was 2.5s) and prioritise time over size.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 60_000, 1_000, 3_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        // Climb to a better quality sooner after the fast first start.
        val selector = DefaultTrackSelector(this, AdaptiveTrackSelection.Factory(4_000, 20_000, 25_000, 0.75f))
        val p = ExoPlayer.Builder(this, renderers)
            .setLoadControl(load)
            .setTrackSelector(selector)
            .build()
        p.setAudioAttributes(AudioAttributes.DEFAULT, true)
        p.playWhenReady = true
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> spinner.visibility = View.VISIBLE
                    Player.STATE_READY -> {
                        hideStatus()
                        workingAttempt = attempt
                        rememberWorkingAttempt()
                        sameRetries = 0
                        cycles = 0
                    }
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val pl = player ?: return
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    pl.seekToDefaultPosition(); pl.prepare(); return
                }
                fail()
            }
        })
        playerView.player = p
        player = p
    }

    private fun releasePlayer() {
        try {
            playerView.player = null
            player?.release()
        } catch (e: Throwable) {
        }
        player = null
    }

    private fun rememberWorkingAttempt() {
        try {
            val ch = channels.getOrNull(index) ?: return
            val a = attempts.getOrNull(attempt) ?: return
            val key = ch.url.hashCode().toString()
            if (attemptPrefs.getInt(key, 0) != a.id) attemptPrefs.edit().putInt(key, a.id).apply()
        } catch (e: Throwable) {
        }
    }

    private fun guessType(url: String): Int {
        val l = url.lowercase()
        return when {
            l.contains(".mpd") -> C.CONTENT_TYPE_DASH
            l.contains(".m3u8") -> C.CONTENT_TYPE_HLS
            l.contains(".ism") -> C.CONTENT_TYPE_SS
            l.startsWith("rtsp://") -> C.CONTENT_TYPE_RTSP
            else -> AUTO
        }
    }

    private fun buildAttempts(ch: Channel): List<Attempt> {
        val base = guessType(ch.url)
        val drm = ch.drmType != null
        val types: List<Int> = when {
            base != AUTO -> listOf(base)
            drm -> listOf(C.CONTENT_TYPE_DASH, C.CONTENT_TYPE_HLS)
            else -> listOf(AUTO, C.CONTENT_TYPE_HLS, C.CONTENT_TYPE_DASH)
        }
        val uas = if (ch.userAgent != null) listOf(ch.userAgent) else listOf(Net.UA, Net.UA_VLC)
        val list = ArrayList<Attempt>()
        types.forEach { list.add(Attempt(it, uas[0], list.size)) }
        if (uas.size > 1) types.take(2).forEach { list.add(Attempt(it, uas[1], list.size)) }
        // Start with the combination that worked last time for this channel (faster start).
        val saved = attemptPrefs.getInt(ch.url.hashCode().toString(), 0)
        val first = list.firstOrNull { it.id == saved }
        return if (first != null && saved != 0) listOf(first) + list.filter { it.id != saved } else list
    }

    private fun play(i: Int) {
        if (channels.isEmpty()) return
        val n = channels.size
        index = ((i % n) + n) % n
        val ch = channels[index]
        token++
        attempt = 0; workingAttempt = -1; sameRetries = 0; cycles = 0
        attempts = buildAttempts(ch)
        titleView.text = "${index + 1}. ${ch.name}"
        prefs.edit().putString("last_url", ch.url).putString("last_name", ch.name).apply()
        showStatus("Loading…", true)
        showOverlay()
        if (player == null) return
        startAttempt(0)
    }

    private fun schedule(i: Int, delayMs: Long) {
        val t = token
        ui.postDelayed({ if (t == token) startAttempt(i) }, delayMs)
    }

    private fun startAttempt(i: Int) {
        val p = player ?: return
        val ch = channels.getOrNull(index) ?: return
        if (i >= attempts.size) return
        attempt = i
        try {
            p.setMediaSource(buildSource(ch, attempts[i]))
            p.prepare()
            p.playWhenReady = true
        } catch (e: Throwable) {
            fail()
        }
    }

    // Called whenever the current attempt dies. Never throws, never crashes the app.
    private fun fail() {
        if (workingAttempt >= 0 && sameRetries < 3) {
            sameRetries++
            showStatus("Reconnecting…", true)
            schedule(workingAttempt, 1500)
            return
        }
        if (attempt + 1 < attempts.size) {
            schedule(attempt + 1, 200)
            return
        }
        if (cycles < 3) {
            cycles++
            workingAttempt = -1
            showStatus("Retrying…", true)
            schedule(0, 6000)
            return
        }
        showStatus("Channel unavailable.\nPress up/down to switch channel.", false)
        showOverlay()
    }

    private fun buildSource(ch: Channel, a: Attempt): MediaSource {
        val ua = ch.userAgent ?: a.ua
        val okFactory = OkHttpDataSource.Factory(Net.client)
            .setUserAgent(ua)
            .setDefaultRequestProperties(ch.headers)
        val ds = DefaultDataSource.Factory(this, okFactory)

        val item = MediaItem.Builder().setUri(ch.url)
        when (a.type) {
            C.CONTENT_TYPE_HLS -> item.setMimeType(MimeTypes.APPLICATION_M3U8)
            C.CONTENT_TYPE_DASH -> item.setMimeType(MimeTypes.APPLICATION_MPD)
            C.CONTENT_TYPE_SS -> item.setMimeType(MimeTypes.APPLICATION_SS)
            C.CONTENT_TYPE_RTSP -> item.setMimeType(MimeTypes.APPLICATION_RTSP)
        }

        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                        DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
            )
        val factory = DefaultMediaSourceFactory(ds, extractors)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))

        applyDrm(ch, item, factory)
        return factory.createMediaSource(item.build())
    }

    // ---------------------------------------------------------------- DRM (ClearKey / Widevine / PlayReady)

    private fun applyDrm(ch: Channel, item: MediaItem.Builder, factory: DefaultMediaSourceFactory) {
        val type = ch.drmType?.lowercase() ?: return
        val key = ch.drmKey?.trim().orEmpty()

        if (type.contains("clearkey")) {
            val json = clearKeyJson(key)
            if (json != null) {
                val mgr = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(true)
                    .build(LocalMediaDrmCallback(json.toByteArray()))
                factory.setDrmSessionManagerProvider { mgr }
                return
            }
        }
        val uuid = when {
            type.contains("widevine") -> C.WIDEVINE_UUID
            type.contains("playready") -> C.PLAYREADY_UUID
            type.contains("clearkey") -> C.CLEARKEY_UUID
            else -> return
        }
        if (key.startsWith("http", ignoreCase = true)) {
            item.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(uuid)
                    .setLicenseUri(key.substringBefore('|'))
                    .setMultiSession(true)
                    .setLicenseRequestHeaders(ch.headers)
                    .build()
            )
        }
    }

    private fun hexToBytes(s: String): ByteArray? {
        val h = s.replace("-", "").trim()
        if (h.isEmpty() || h.length % 2 != 0) return null
        if (!h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun b64(b: ByteArray): String =
        Base64.encodeToString(b, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)

    private fun clearKeyJson(key: String): String? {
        if (key.startsWith("{")) return key
        val arr = JSONArray()
        for (pair in key.split(",")) {
            val kv = pair.trim().split(":")
            if (kv.size != 2) continue
            val kid = hexToBytes(kv[0]) ?: continue
            val k = hexToBytes(kv[1]) ?: continue
            arr.put(JSONObject().put("kty", "oct").put("k", b64(k)).put("kid", b64(kid)))
        }
        if (arr.length() == 0) return null
        return JSONObject().put("keys", arr).put("type", "temporary").toString()
    }

    // ---------------------------------------------------------------- playlist storage

    private val playlistFile get() = File(filesDir, "playlist.m3u")

    private fun loadSaved() {
        if (!playlistFile.exists()) {
            loadPlaylist(DEFAULT_M3U_URL); return
        }
        io.execute {
            val list = try {
                M3uParser.parse(playlistFile.readText())
            } catch (e: Throwable) {
                emptyList()
            }
            runOnUiThread {
                if (list.isEmpty()) showM3uDialog() else setChannels(list, true)
            }
            val url = prefs.getString("url", null)
            if (url != null && list.isNotEmpty()) refreshFromUrl(url)
        }
    }

    private fun setChannels(list: List<Channel>, restart: Boolean) {
        val currentUrl = channels.getOrNull(index)?.url
        channels = list
        if (restart) {
            play(lastChannelIndex(list))
        } else {
            val i = list.indexOfFirst { it.url == currentUrl }
            index = if (i >= 0) i else index.coerceIn(0, list.size - 1)
        }
    }

    // Index of the last watched channel in this list (0 if it is no longer there).
    private fun lastChannelIndex(list: List<Channel>): Int {
        val u = prefs.getString("last_url", null) ?: return 0
        val n = prefs.getString("last_name", null)
        val exact = list.indexOfFirst { it.url == u && it.name == n }
        if (exact >= 0) return exact
        return list.indexOfFirst { it.url == u }.coerceAtLeast(0)
    }

    // Quietly updates the channel list from the saved link without interrupting playback.
    private fun refreshFromUrl(url: String, toastResult: Boolean = false) {
        io.execute {
            try {
                val content = Net.download(url)
                val list = M3uParser.parse(content)
                if (list.isNotEmpty()) {
                    playlistFile.writeText(content)
                    runOnUiThread {
                        setChannels(list, false)
                        if (toastResult) toast("Playlist updated: ${list.size} channels")
                    }
                } else if (toastResult) runOnUiThread { toast("No channels found at that link") }
            } catch (e: Throwable) {
                if (toastResult) runOnUiThread { toast("Could not reload: ${e.message}") }
            }
        }
    }

    private fun loadPlaylist(text: String) {
        showStatus("Loading playlist…", true)
        io.execute {
            try {
                val isUrl = (text.startsWith("http://", true) || text.startsWith("https://", true)) && !text.contains('\n')
                val content = if (isUrl) Net.download(text) else text
                val list = M3uParser.parse(content)
                if (list.isEmpty()) throw IllegalStateException("No channels found in that M3U")
                playlistFile.writeText(content)
                val ed = prefs.edit()
                if (isUrl) ed.putString("url", text) else ed.remove("url")
                ed.apply()
                runOnUiThread { hideStatus(); setChannels(list, true) }
            } catch (e: Throwable) {
                runOnUiThread {
                    hideStatus()
                    toast("Could not load M3U: ${e.message}")
                    showM3uDialog()
                }
            }
        }
    }

    // ---------------------------------------------------------------- dialogs

    private fun showM3uDialog() {
        val forced = channels.isEmpty()
        val input = EditText(this).apply {
            hint = "Paste your M3U link or the full M3U text here"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            setText(prefs.getString("url", null) ?: DEFAULT_M3U_URL)
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val b = AlertDialog.Builder(this)
            .setTitle(if (forced) "Add your M3U" else "Change / update M3U")
            .setView(box)
            .setPositiveButton("Save", null)
            .setNeutralButton("Paste", null)
        if (!forced) b.setNegativeButton("Cancel", null)
        val d = b.create()
        d.setCanceledOnTouchOutside(false)
        d.setOnCancelListener { if (channels.isEmpty()) finish() }
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isEmpty()) {
                toast("Please paste your M3U link or text.")
            } else {
                d.dismiss()
                loadPlaylist(text)
            }
        }
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (clip.isNullOrBlank()) toast("Clipboard is empty") else input.setText(clip)
        }
    }

    private fun showMenu() {
        val labels = ArrayList<String>()
        labels.add("Channel list")
        labels.add("Change / update M3U")
        val url = prefs.getString("url", null)
        if (url != null) labels.add("Reload M3U from link")
        labels.add("Use default M3U")
        AlertDialog.Builder(this)
            .setTitle("KleinTV")
            .setItems(labels.toTypedArray()) { _, which ->
                when (labels[which]) {
                    "Channel list" -> showChannelList()
                    "Change / update M3U" -> showM3uDialog()
                    "Use default M3U" -> loadPlaylist(DEFAULT_M3U_URL)
                    else -> if (url != null) refreshFromUrl(url, true)
                }
            }
            .show()
    }

    private fun showChannelList() {
        if (channels.isEmpty()) {
            showM3uDialog(); return
        }
        val search = EditText(this).apply {
            hint = "Search channel"
            setSingleLine()
        }
        val list = ListView(this)
        var shown: List<Int> = channels.indices.toList()
        fun label(i: Int) = "${i + 1}.  ${channels[i].name}"
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, shown.map { label(it) }.toMutableList())
        list.adapter = adapter
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)))
        }
        val d = AlertDialog.Builder(this).setTitle("Channels (${channels.size})").setView(box).create()
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                shown = channels.indices.filter { q.isEmpty() || channels[it].name.contains(q, ignoreCase = true) }
                adapter.clear()
                adapter.addAll(shown.map { label(it) })
                adapter.notifyDataSetChanged()
            }
        })
        list.setOnItemClickListener { _, _, pos, _ ->
            shown.getOrNull(pos)?.let { play(it) }
            d.dismiss()
        }
        d.show()
        list.setSelection(index)
        list.requestFocus()
    }
}
