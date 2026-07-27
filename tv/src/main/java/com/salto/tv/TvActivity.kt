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
    private var server: GameServer? = null
    private var web: BrowserServer? = null

    /**
     * Moves for the browser client are detected here: that page only sends landmarks, so the same
     * engine the native app runs on the phone runs on this side for it.
     */
    private val webGestures = GestureEngine()
    private var nsd: NsdManager? = null
    private var registration: NsdManager.RegistrationListener? = null

    private val main = Handler(Looper.getMainLooper())
    private val jpegWorker = Executors.newSingleThreadExecutor()
    private val decoding = AtomicBoolean(false)

    private val code = PairingCode.generate()
    private var port = Wire.DEFAULT_PORT
    private var webPort = Wire.WEB_PORT

    /** Arcade plus every routine shipped in assets — the seam for the YouTube workouts. */
    private val modes = ArrayList<ObstacleSource>()
    private var modeIndex = 0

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
        view = GameView(this)
        setContentView(view)
        view.requestFocus()

        view.pairingCode = code
        view.engine.highScore = prefs().getInt(KEY_HIGH_SCORE, 0)
        view.onSound = { sfx.play(it) }
        view.onFeedback = { sendToPhone(it) }
        view.onScreenChanged = { screen ->
            if (screen == GameView.Screen.OVER) {
                prefs().edit().putInt(KEY_HIGH_SCORE, view.engine.highScore).apply()
            }
            pushState()
        }

        modes.add(ProceduralSource(seed = System.currentTimeMillis()))
        loadRoutines().forEach { modes.add(CueTrackSource(it)) }

        startServer()
        main.post(statePush)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacks(statePush)
        unregisterService()
        server?.shutdown()
        web?.shutdown()
        jpegWorker.shutdownNow()
        sfx.release()
    }

    // ---------------------------------------------------------------- networking

    private fun startServer() {
        port = GameServer.freePort(Wire.DEFAULT_PORT)
        view.address = "${localAddress() ?: "sin red"}:$port"

        val name = Build.MODEL ?: "Android TV"
        val created = GameServer(port, code, name) { event -> onLink(event) }
        server = created
        try {
            created.start()
        } catch (e: Exception) {
            Log.e(TAG, "could not start the native server", e)
        }

        webPort = GameServer.freePort(Wire.WEB_PORT)
        try {
            web = BrowserServer(webPort, assets, code, name) { event -> onLink(event) }
                .also { it.start(NanoHttpTimeoutMs, false) }
            Log.i(TAG, "browser client on https://${localAddress()}:$webPort")
        } catch (e: Exception) {
            // The native app still works without it.
            Log.e(TAG, "could not start the browser server", e)
            web = null
        }
        view.webUrl = localAddress()?.let { "https://$it:$webPort/?c=$code" } ?: ""
        registerService()
    }

    /** Both links — native app and browser — arrive here. */
    private fun onLink(event: LinkEvent) {
        when (event) {
            is LinkEvent.Paired -> {
                webGestures.reset()
                main.post {
                    Log.i(TAG, "paired: ${event.device}")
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

    private fun sendToPhone(msg: Msg) {
        server?.send(msg)
        web?.send(msg)
    }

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
        val engine = view.engine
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

    /** Advertise on the LAN so the phone can find the TV without typing an address. */
    private fun registerService() {
        try {
            val manager = getSystemService(Context.NSD_SERVICE) as NsdManager
            // Held in a local on purpose: inside `apply`, `port` would resolve to
            // NsdServiceInfo.getPort() (still 0) instead of this activity's port.
            val servicePort = port
            val info = NsdServiceInfo().apply {
                serviceName = "Salto $code"
                serviceType = "${Wire.SERVICE_TYPE}."
                setPort(servicePort)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    setAttribute(Wire.ATTR_CODE, code)
                    setAttribute(Wire.ATTR_NAME, Build.MODEL ?: "Android TV")
                    setAttribute(Wire.ATTR_PROTOCOL, Wire.PROTOCOL.toString())
                }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    Log.i(TAG, "mDNS up: ${info.serviceName}")
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS registration failed: $errorCode")
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            }
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsd = manager
            registration = listener
        } catch (e: Exception) {
            // Not fatal: the phone can still connect by typing the address shown on screen.
            Log.w(TAG, "no mDNS available", e)
        }
    }

    private fun unregisterService() {
        try {
            registration?.let { nsd?.unregisterService(it) }
        } catch (e: Exception) {
            Log.w(TAG, "unregister", e)
        }
        registration = null
    }

    private fun localAddress(): String? {
        // Wi-Fi first (that is the network the phone is on), then any site-local IPv4.
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val ip = wifi?.connectionInfo?.ipAddress ?: 0
            if (ip != 0) {
                return "%d.%d.%d.%d".format(ip and 0xFF, ip shr 8 and 0xFF, ip shr 16 and 0xFF, ip shr 24 and 0xFF)
            }
        } catch (_: Exception) {
        }
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in nif.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress) return address.hostAddress
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    // ---------------------------------------------------------------- routines

    private fun loadRoutines(): List<CueTrack> = try {
        assets.open("rutinas.json").bufferedReader().use { CueTrack.parseList(it.readText()) }
    } catch (e: Exception) {
        Log.w(TAG, "no routines bundled", e)
        emptyList()
    }

    private fun cycleMode(delta: Int) {
        if (modes.size < 2 || view.engine.phase == GamePhase.RUNNING) return
        modeIndex = ((modeIndex + delta) % modes.size + modes.size) % modes.size
        view.engine.setSource(modes[modeIndex])
        sfx.play(Sfx.Kind.TICK)
        view.invalidate()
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
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                cycleMode(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                cycleMode(1)
                return true
            }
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
    }
}
