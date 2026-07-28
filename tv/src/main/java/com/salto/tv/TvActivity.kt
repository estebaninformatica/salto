package com.salto.tv

import android.content.Context
import android.graphics.BitmapFactory
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.app.Activity
import com.salto.core.CueTrack
import com.salto.core.CueTrackSource
import com.salto.core.GamePhase
import com.salto.core.GestureEngine
import com.salto.core.ObstacleSource
import com.salto.core.PairingCode
import com.salto.core.ProceduralSource
import com.salto.core.Msg
import com.salto.core.StateMsg
import com.salto.core.Wire
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The TV side of the game. Shows a pairing code, runs the WebSocket server the phone streams body
 * tracking into, and hosts the game view.
 */
class TvActivity : Activity() {

    private lateinit var view: GameView
    private lateinit var sfx: Sfx
    private lateinit var music: Music
    /**
     * Moves for the browser client are detected here: that page only sends landmarks, so the same
     * engine the native app runs on the phone runs on this side for it.
     */
    private val webGestures = GestureEngine()

    private val main = Handler(Looper.getMainLooper())
    private val jpegWorker = Executors.newSingleThreadExecutor()
    private val decoding = AtomicBoolean(false)



    private val statePush = object : Runnable {
        override fun run() {
            pushState()
            main.postDelayed(this, 400L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )

        sfx = Sfx(this)
        music = Music(this)
        view = GameView(this)
        setContentView(view)
        view.requestFocus()

        view.pairingCode = NetLink.code
        view.engine.highScore = prefs().getInt(KEY_HIGH_SCORE, 0)
        view.onSound = { sfx.play(it) }
        view.onFeedback = { sendToPhone(it) }
        view.onScreenChanged = { screen ->
            music.play(
                if (screen == GameView.Screen.PLAYING || screen == GameView.Screen.COUNTDOWN) {
                    Music.Track.GAME
                } else {
                    Music.Track.MENU
                },
            )
            if (screen == GameView.Screen.OVER) {
                prefs().edit().putInt(KEY_HIGH_SCORE, view.engine.highScore).apply()
            }
            pushState()
        }

        view.records = loadRecords()
        view.onRecord = { mode, name, score -> saveRecord(mode, name, score) }
        view.menu = buildMenu()

        music.play(Music.Track.MENU)
        NetLink.listen { event -> onLink(event) }
        NetLink.start(this)
        main.post(statePush)
    }

    override fun onPause() {
        super.onPause()
        music.pause()
    }

    override fun onResume() {
        super.onResume()
        music.resume()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacks(statePush)
        NetLink.listen(null)
        // Only tear the servers down when the app is really going away: on a plain recreate they
        // must keep their ports, or the address on screen stops matching the one that is listening.
        if (isFinishing) NetLink.stop()
        jpegWorker.shutdownNow()
        sfx.release()
        music.release()
    }

    // ---------------------------------------------------------------- networking

    /** Both links — native app and browser — arrive here. */
    private fun onLink(event: LinkEvent) {
        when (event) {
            is LinkEvent.Paired -> {
                webGestures.reset()
                main.post {
                    Log.i(TAG, "paired: ${event.device} (${event.player})")
                    view.playerName = event.player.ifBlank { "JUGADOR" }.take(10).uppercase()
                    view.onPhonePaired(event.device)
                }
            }
            is LinkEvent.Dropped -> main.post { view.onPhoneDropped() }
            is LinkEvent.WrongCode -> Log.w(TAG, "wrong code: ${event.tried}")
            is LinkEvent.Action -> main.post { view.onAction(event.event.action, event.event.timestampMs) }
            is LinkEvent.Pose -> {
                val body = event.body
                if (body != null) {
                    main.post { view.onPose(event.snapshot, body) }
                } else {
                    // Detect on this thread so the move keeps its arrival timestamp.
                    val result = webGestures.update(event.snapshot)
                    main.post {
                        view.onPose(event.snapshot, result.state)
                        for (move in result.events) view.onAction(move.action, move.timestampMs)
                    }
                }
            }
            is LinkEvent.Camera -> decodeCameraFrame(event.jpeg)
        }
    }

    private fun sendToPhone(msg: Msg) = NetLink.send(msg)

    /** Decode the phone's preview off the UI thread, dropping frames if we fall behind. */
    private fun decodeCameraFrame(jpeg: ByteArray) {
        if (!decoding.compareAndSet(false, true)) return
        jpegWorker.execute {
            val bitmap = try {
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            } catch (e: Exception) {
                null
            }
            decoding.set(false)
            if (bitmap != null) main.post { view.onCamera(bitmap) }
        }
    }

    private fun pushState() {
        publishNetworkStatus()
        val engine = view.engine
        music.setLevel(engine.level)
        sendToPhone(
            StateMsg(
                screen = view.screen.name.lowercase(),
                mode = engine.modeTitle,
                score = engine.score,
                combo = engine.combo,
                lives = engine.lives,
                level = engine.level,
                high = engine.highScore,
            ),
        )
    }

    /** What the pairing screen shows about the network, refreshed as the self-test lands. */
    private fun publishNetworkStatus() {
        NetLink.refreshStatus()
        val status = NetLink.status
        view.qrTarget = NetLink.httpUrl()
        view.address = status.addresses.joinToString("  ·  ").ifEmpty { "" }
        view.statusNote = buildString {
            append(if (status.http.listening) "servidor OK" else "abriendo el servidor…")
            if (status.http.moved || status.web.moved || status.ws.moved) {
                append(" · puertos ${status.ws.bound}/${status.web.bound}/${status.http.bound}")
            }
            if (status.lastAskFrom != null) append(" · te busca ${status.lastAskFrom}")
            if (status.gatewayVisited) append(" · el celular abrió la página")
        }
    }

    // ---------------------------------------------------------------- routines

    private fun loadRoutines(): List<CueTrack> = try {
        assets.open("rutinas.json").bufferedReader().use { CueTrack.parseList(it.readText()) }
    } catch (e: Exception) {
        Log.w(TAG, "no routines bundled", e)
        emptyList()
    }

    /**
     * The modes on offer. Arcade and the maze are the two games; the daily challenge is the same
     * arcade run for everybody on a given day, which is what makes comparing scores mean something.
     */
    private fun buildMenu(): List<GameView.MenuEntry> {
        val calendar = java.util.Calendar.getInstance()
        val daySeed = (calendar.get(java.util.Calendar.YEAR) * 1000L +
            calendar.get(java.util.Calendar.DAY_OF_YEAR))
        val entries = ArrayList<GameView.MenuEntry>()
        entries += GameView.MenuEntry(
            "ARCADE",
            "Esquivá todo lo que venga: barras, frutas, bombas y estrellas. Se acelera y no termina.",
            GameView.Kind.RUNNER,
            ProceduralSource(seed = System.currentTimeMillis()),
            accent = 0xFF22E7FF.toInt(),
        )
        entries += GameView.MenuEntry(
            "BOMBITA",
            "Marchá en el lugar y caminás. Girá el cuerpo y doblás. Tirá una piña y dejás una bomba.",
            GameView.Kind.MAZE,
            accent = 0xFF7CFF4A.toInt(),
        )
        entries += GameView.MenuEntry(
            "DESAFÍO DEL DÍA",
            "El mismo recorrido para todos, hoy. Mañana cambia: a ver quién lo hace mejor.",
            GameView.Kind.RUNNER,
            ProceduralSource(seed = daySeed),
            accent = 0xFFFFE24A.toInt(),
        )
        entries += GameView.MenuEntry(
            "DUELO",
            "Dos jugadores, un turno cada uno, el mismo recorrido. Gana el que más puntos hace.",
            GameView.Kind.RUNNER,
            ProceduralSource(seed = daySeed + 7),
            duel = true,
            accent = 0xFFFF2E88.toInt(),
        )
        for (routine in loadRoutines()) {
            entries += GameView.MenuEntry(
                routine.title,
                "Rutina con tiempos, ${routine.cues.size} movimientos en ${routine.durationMs / 1000} segundos.",
                GameView.Kind.RUNNER,
                CueTrackSource(routine),
                accent = 0xFFB07CFF.toInt(),
            )
        }
        return entries
    }

    // ---------------------------------------------------------------- records

    private fun loadRecords(): Map<String, List<Pair<String, Int>>> {
        val stored = prefs().getString(KEY_RECORDS, "").orEmpty()
        if (stored.isBlank()) return emptyMap()
        return stored.split('\n').mapNotNull { line ->
            val mode = line.substringBefore('=', "")
            val body = line.substringAfter('=', "")
            if (mode.isBlank() || body.isBlank()) return@mapNotNull null
            val rows = body.split('|').mapNotNull { row ->
                val name = row.substringBeforeLast(':', "")
                val score = row.substringAfterLast(':', "").toIntOrNull()
                if (name.isBlank() || score == null) null else name to score
            }
            mode to rows
        }.toMap()
    }

    /** Top five per mode, kept as one flat string: it is a scoreboard, not a database. */
    private fun saveRecord(mode: String, name: String, score: Int) {
        if (score <= 0) return
        val current = HashMap(view.records)
        val rows = (current[mode].orEmpty() + (name to score))
            .sortedByDescending { it.second }
            .take(5)
        current[mode] = rows
        view.records = current
        val flat = current.entries.joinToString("\n") { (key, list) ->
            key + "=" + list.joinToString("|") { "${it.first}:${it.second}" }
        }
        prefs().edit().putString(KEY_RECORDS, flat).apply()
    }

    // ---------------------------------------------------------------- remote control

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            -> {
                view.onConfirm()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MUTE, KeyEvent.KEYCODE_VOLUME_MUTE -> {
                val on = music.toggle()
                view.flashNote(if (on) "MÚSICA ON" else "MÚSICA OFF")
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (view.onNavigate(-1)) return true
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (view.onNavigate(1)) return true
            KeyEvent.KEYCODE_DPAD_DOWN -> if (view.onRecords()) return true
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (view.onBackPressed()) return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun prefs() = getSharedPreferences("salto", Context.MODE_PRIVATE)

    private companion object {
        const val TAG = "SaltoTV"
        const val NanoHttpTimeoutMs = 30_000
        const val KEY_HIGH_SCORE = "high_score"
        const val KEY_RECORDS = "records"
    }
}
