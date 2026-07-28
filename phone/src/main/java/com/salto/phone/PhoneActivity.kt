package com.salto.phone

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.salto.core.ActionEvent
import com.salto.core.BodyState
import com.salto.core.FeedbackMsg
import com.salto.core.GestureEngine
import com.salto.core.MoveScript
import com.salto.core.PairingCode
import com.salto.core.PlayerAction
import com.salto.core.PoseRig
import com.salto.core.PoseSnapshot
import com.salto.core.Wire
import com.salto.phone.databinding.ActivityMainBinding
import kotlin.random.Random

/**
 * The phone is the sensor: it watches the player with the front camera, turns what it sees into
 * moves, and streams both the moves and the body to the TV over the local network.
 */
class PhoneActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var client: TvClient
    private lateinit var finder: TvFinder
    private val lan = LanDiscovery()
    private var tracker: PoseTracker? = null

    private val gestures = GestureEngine()
    private val main = Handler(Looper.getMainLooper())

    private var pendingCode: String? = null
    private var lastFound: TvFinder.Found? = null
    private var reconnectAttempts = 0
    private var userStopped = false

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCamera()
        } else {
            status(getString(R.string.camera_needed), 0xFFFF3B5C.toInt())
        }
    }

    // ------------------------------------------------------------------ simulation mode
    private val simRig = PoseRig()
    private val simRandom = Random(9)
    private var simAction: PlayerAction? = null
    private var simStart = 0L
    private var simEnd = 0L
    private var simRunning = false

    private val simTick = object : Runnable {
        override fun run() {
            if (!simRunning) return
            val now = SystemClock.elapsedRealtime()
            val action = simAction
            if (action == null) {
                if (now > simEnd + 900L) {
                    val pick = SIM_MOVES[simRandom.nextInt(SIM_MOVES.size)]
                    simAction = pick
                    simStart = now
                    simEnd = now + MoveScript.durationMs(pick)
                }
            } else {
                val p = (now - simStart).toFloat() / (simEnd - simStart).coerceAtLeast(1L)
                if (p >= 1f) simAction = null
            }
            simRig.reset()
            simAction?.let { MoveScript.apply(simRig, it, (now - simStart).toFloat() / (simEnd - simStart).coerceAtLeast(1L)) }
            handleSnapshot(simRig.snapshot(now, 0.0022f, simRandom))
            main.postDelayed(this, 33L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        client = TvClient { event -> runOnUiThread { onLinkEvent(event) } }
        finder = TvFinder(this)

        binding.connect.setOnClickListener { connectWithCode() }
        binding.code.setOnEditorActionListener { _, _, _ ->
            connectWithCode()
            true
        }
        binding.advancedToggle.setOnClickListener {
            binding.advancedRow.visibility =
                if (binding.advancedRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        binding.connectAddress.setOnClickListener { connectWithAddress() }
        binding.simMode.setOnCheckedChangeListener { _, checked -> setSimulation(checked) }

        status("Poné el código que muestra la tele", 0xFFFFE24A.toInt())
        requestCamera()
        handleLaunchExtras()
    }

    /**
     * Automation hook, used by the test scripts and handy for demos on a stand:
     *
     * `am start -n com.salto.phone/.PhoneActivity --es salto.code AB12 \
     *    --es salto.host 192.168.0.10 --ei salto.port 8787 --ez salto.sim true`
     */
    private fun handleLaunchExtras() {
        val extras = intent?.extras ?: return
        extras.getString("salto.code")?.let { binding.code.setText(PairingCode.normalize(it)) }
        if (extras.getBoolean("salto.sim", false)) binding.simMode.isChecked = true
        val host = extras.getString("salto.host")
        if (host != null) {
            val port = extras.getInt("salto.port", Wire.DEFAULT_PORT)
            binding.address.setText("$host:$port")
            main.postDelayed({ connectWithAddress() }, 700L)
        } else if (extras.getString("salto.code") != null) {
            main.postDelayed({ connectWithCode() }, 700L)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        simRunning = false
        main.removeCallbacksAndMessages(null)
        finder.stop()
        lan.stop()
        client.close("me fui")
        tracker?.release()
    }

    override fun onPause() {
        super.onPause()
        // Keep the link alive: the phone is a sensor, and the player is looking at the TV.
    }

    // ------------------------------------------------------------------ camera

    private fun requestCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        if (tracker != null || binding.simMode.isChecked) return
        tracker = PoseTracker(
            context = this,
            lifecycleOwner = this,
            previewView = binding.preview,
            onSnapshot = { snapshot -> handleSnapshot(snapshot) },
            onPreviewJpeg = { jpeg -> client.sendPreview(jpeg) },
            onSourceAspect = { aspect -> runOnUiThread { binding.overlay.sourceAspect = aspect } },
        ).also { it.start() }
    }

    private fun setSimulation(on: Boolean) {
        if (on) {
            tracker?.stop()
            tracker?.release()
            tracker = null
            binding.preview.visibility = View.INVISIBLE
            binding.overlay.sourceAspect = 0.75f
            gestures.reset()
            simRunning = true
            main.post(simTick)
            status("Modo simulación: un cuerpo de prueba hace los movimientos", 0xFFFFE24A.toInt())
        } else {
            simRunning = false
            main.removeCallbacks(simTick)
            binding.preview.visibility = View.VISIBLE
            gestures.reset()
            requestCamera()
        }
    }

    /**
     * The single path every body frame takes, whether it came from the camera or the simulator:
     * detect moves, ship them to the TV, and mirror everything on screen.
     */
    private fun handleSnapshot(snapshot: PoseSnapshot) {
        val result = gestures.update(snapshot)
        client.sendPose(snapshot, result.state)
        var label: String? = null
        for (event in result.events) {
            client.sendAction(event)
            label = label(event)
        }
        val state = result.state
        runOnUiThread { binding.overlay.update(snapshot, state, label) }
    }

    private fun label(event: ActionEvent): String = when (event.action) {
        PlayerAction.JUMP -> "¡SALTO!"
        PlayerAction.DUCK -> "¡ABAJO!"
        PlayerAction.DODGE_LEFT -> "¡IZQUIERDA!"
        PlayerAction.DODGE_RIGHT -> "¡DERECHA!"
        PlayerAction.PUNCH_LEFT -> "¡PIÑA IZQ!"
        PlayerAction.PUNCH_RIGHT -> "¡PIÑA DER!"
        PlayerAction.ONE_LEG -> "¡UN PIE!"
        PlayerAction.HANDS_UP -> "¡MANOS ARRIBA!"
        PlayerAction.TURN_LEFT -> "↰ GIRÁS"
        PlayerAction.TURN_RIGHT -> "↱ GIRÁS"
        PlayerAction.STEP -> "PASO"
    }

    // ------------------------------------------------------------------ pairing

    private fun connectWithCode() {
        val code = PairingCode.normalize(binding.code.text?.toString() ?: "")
        if (code.length < PairingCode.LENGTH) {
            status("Faltan caracteres del código", 0xFFFF3B5C.toInt())
            return
        }
        hideKeyboard()
        pendingCode = code
        userStopped = false
        reconnectAttempts = 0

        val known = lastFound
        if (known != null && (known.code == null || known.code == code)) {
            client.connect(known.host, known.port, code)
            return
        }
        status("Buscando la tele con el código $code…", 0xFFFFE24A.toInt())
        // Two ways at once: mDNS is tidy, the UDP shout is what gets through routers that filter
        // multicast. Whichever answers first wins.
        finder.start { found -> runOnUiThread { onTvFound(found) } }
        lan.search { found -> runOnUiThread { onLanFound(found) } }
        main.postDelayed({
            if (!client.isPaired && pendingCode != null) {
                status("No la encuentro sola: probá «Conectar por dirección»", 0xFFFFB020.toInt())
                binding.advancedRow.visibility = View.VISIBLE
            }
        }, 9_000L)
    }

    private fun connectWithAddress() {
        val code = PairingCode.normalize(binding.code.text?.toString() ?: "")
        if (code.length < PairingCode.LENGTH) {
            status("Primero poné el código de la tele", 0xFFFF3B5C.toInt())
            return
        }
        val raw = binding.address.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            status("Escribí la dirección que muestra la tele", 0xFFFF3B5C.toInt())
            return
        }
        val host = raw.substringBefore(':').trim()
        val port = raw.substringAfter(':', "").trim().toIntOrNull() ?: Wire.DEFAULT_PORT
        hideKeyboard()
        pendingCode = code
        userStopped = false
        reconnectAttempts = 0
        client.connect(host, port, code)
    }

    private fun onLanFound(found: LanDiscovery.Found) {
        onTvFound(TvFinder.Found(found.host, found.wsPort, found.code, found.name))
    }

    private fun onTvFound(found: TvFinder.Found) {
        lastFound = found
        val code = pendingCode ?: return
        if (found.code != null && found.code != code) {
            Log.i(TAG, "ignoring TV with a different code (${found.code})")
            return
        }
        if (client.isPaired) return
        client.connect(found.host, found.port, code)
    }

    private fun onLinkEvent(event: TvClient.Event) {
        when (event) {
            is TvClient.Event.Connecting -> status("Conectando a ${event.target}…", 0xFFFFE24A.toInt())
            is TvClient.Event.Connected -> {
                finder.stop()
                reconnectAttempts = 0
                status("Conectado a ${event.tv} · movete", 0xFF7CFF4A.toInt())
                binding.panel.visibility = View.GONE
                buzz(60)
            }
            is TvClient.Event.Rejected -> {
                pendingCode = null
                status(event.reason, 0xFFFF3B5C.toInt())
                binding.panel.visibility = View.VISIBLE
                Toast.makeText(this, event.reason, Toast.LENGTH_LONG).show()
            }
            is TvClient.Event.Closed -> {
                binding.panel.visibility = View.VISIBLE
                if (!userStopped && pendingCode != null && reconnectAttempts < 12) {
                    reconnectAttempts++
                    status("Se cortó, reintentando ($reconnectAttempts)…", 0xFFFFB020.toInt())
                    main.postDelayed({ retry() }, 2_500L)
                } else {
                    status("Sin conexión: ${event.reason}", 0xFFFF3B5C.toInt())
                }
            }
            is TvClient.Event.State -> {
                val msg = event.msg
                binding.scoreMirror.text = when (msg.screen) {
                    "playing", "countdown" -> "${msg.score} · x${msg.combo} · ♥${msg.lives}"
                    "over" -> "FIN ${msg.score} · récord ${msg.high}"
                    else -> msg.mode
                }
            }
            is TvClient.Event.Feedback -> showFeedback(event.msg)
        }
    }

    private fun retry() {
        val code = pendingCode ?: return
        val known = lastFound
        if (known != null) {
            client.connect(known.host, known.port, code)
        } else {
            finder.start { found -> runOnUiThread { onTvFound(found) } }
            lan.search { found -> runOnUiThread { onLanFound(found) } }
        }
    }

    private fun showFeedback(msg: FeedbackMsg) {
        val (text, color) = when (msg.kind) {
            FeedbackMsg.PERFECT -> (msg.text.ifBlank { "¡PERFECTO!" }) to 0xFF7CFF4A.toInt()
            FeedbackMsg.GOOD -> (msg.text.ifBlank { "¡BIEN!" }) to 0xFF22E7FF.toInt()
            FeedbackMsg.MISS -> (msg.text.ifBlank { "¡TE DIO!" }) to 0xFFFF3B5C.toInt()
            FeedbackMsg.LEVEL -> msg.text to 0xFFFFE24A.toInt()
            FeedbackMsg.START -> "¡DALE!" to 0xFFFFE24A.toInt()
            FeedbackMsg.OVER -> "FIN · ${msg.points}" to 0xFFFF3B5C.toInt()
            else -> msg.text to Color.WHITE
        }
        binding.feedback.text = text
        binding.feedback.setTextColor(color)
        when (msg.kind) {
            FeedbackMsg.PERFECT -> buzz(45)
            FeedbackMsg.GOOD -> buzz(25)
            FeedbackMsg.MISS -> buzz(180)
            FeedbackMsg.OVER -> buzz(300)
            else -> Unit
        }
        main.removeCallbacks(clearFeedback)
        main.postDelayed(clearFeedback, 800L)
    }

    private val clearFeedback = Runnable { binding.feedback.text = "" }

    // ------------------------------------------------------------------ small helpers

    private fun status(message: String, color: Int) {
        binding.status.text = message
        binding.linkDot.background?.mutate()?.setTint(color)
    }

    private fun buzz(ms: Long) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VibratorManager::class.java))?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            } ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            Log.w(TAG, "no vibration", e)
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(binding.root.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val TAG = "SaltoPhone"
        val SIM_MOVES = listOf(
            PlayerAction.JUMP,
            PlayerAction.DUCK,
            PlayerAction.DODGE_LEFT,
            PlayerAction.DODGE_RIGHT,
            PlayerAction.PUNCH_LEFT,
            PlayerAction.PUNCH_RIGHT,
            PlayerAction.ONE_LEG,
        )
    }
}
