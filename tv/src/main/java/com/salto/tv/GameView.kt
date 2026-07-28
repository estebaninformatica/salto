package com.salto.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import com.salto.core.BodyState
import com.salto.core.FeedbackMsg
import com.salto.core.GameEngine
import com.salto.core.GameEvent
import com.salto.core.GamePhase
import com.salto.core.Lm
import com.salto.core.Obstacle
import com.salto.core.ObstacleKind
import com.salto.core.PlayerAction
import com.salto.core.PoseSnapshot
import com.salto.core.ProceduralSource
import com.salto.core.Rating
import com.salto.core.VirtualPlayer
import com.salto.core.GestureEngine
import com.salto.core.MazeEvent
import com.salto.core.MazeGame
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * The whole TV experience in one custom view: a neon corridor the player runs down, obstacles
 * arriving in time, and the player's own body drawn as a glowing skeleton in the middle of it.
 *
 * The game loop lives in [onDraw] — the engine is ticked once per displayed frame and then the
 * frame is rendered, so what you see is always the state that was just judged.
 */
class GameView(context: Context) : View(context) {

    enum class Screen { PAIRING, MENU, READY, COUNTDOWN, PLAYING, OVER, RECORDS }

    /** What a menu card offers. The maze is a different game, the rest feed the runner. */
    enum class Kind { RUNNER, MAZE }

    class MenuEntry(
        val title: String,
        val subtitle: String,
        val kind: Kind,
        val source: com.salto.core.ObstacleSource? = null,
        /** Two players, one after the other, best score wins. */
        val duel: Boolean = false,
        val accent: Int = 0xFF22E7FF.toInt(),
    )

    /** D through S, from how the run actually went. Something to beat next time. */
    enum class Medal(val label: String, val color: Int) {
        S("S", 0xFFFFE24A.toInt()),
        A("A", 0xFF7CFF4A.toInt()),
        B("B", 0xFF22E7FF.toInt()),
        C("C", 0xFFFF9BE0.toInt()),
        D("D", 0xFF9A9AB5.toInt()),
    }

    // ---------------------------------------------------------------- state fed from outside
    var pairingCode: String = "----"
    var address: String = ""

    /**
     * `http://<tele>:8080/` — what the QR points at. Plain HTTP on purpose: reaching that page
     * proves the phone can see the TV, and the page itself explains the certificate warning that
     * comes next instead of dropping the player straight onto a red screen.
     */
    var qrTarget: String = ""
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** One line about the servers, so a network problem is visible on the TV instead of guessed. */
    var statusNote: String = ""

    var connectedDevice: String? = null
        private set
    var demoMode: Boolean = false
        private set

    val engine = GameEngine(ProceduralSource(seed = System.currentTimeMillis()))
    val maze = MazeGame()

    var menu: List<MenuEntry> = emptyList()
        set(value) {
            field = value
            menuIndex = menuIndex.coerceIn(0, (value.size - 1).coerceAtLeast(0))
            invalidate()
        }
    private var menuIndex = 0
    val selected: MenuEntry? get() = menu.getOrNull(menuIndex)

    /** Name shown on the records board; the phone sends it when it pairs. */
    var playerName: String = "JUGADOR"

    /** Top scores per mode, kept by the activity. */
    var records: Map<String, List<Pair<String, Int>>> = emptyMap()

    /** Called with (mode, name, score) when a run ends, so the activity can store it. */
    var onRecord: ((String, String, Int) -> Unit)? = null

    private var medal: Medal? = null
    private var duelScores = intArrayOf(-1, -1)
    private var duelTurn = 0

    var screen: Screen = Screen.PAIRING
        private set

    var onSound: ((Sfx.Kind) -> Unit)? = null
    var onFeedback: ((FeedbackMsg) -> Unit)? = null
    var onScreenChanged: ((Screen) -> Unit)? = null

    private var pose: PoseSnapshot? = null
    private var poseAtMs: Long = 0L
    private var body: BodyState = BodyState()
    private var cameraFrame: Bitmap? = null
    private var cameraFrameAtMs: Long = 0L
    private var lastActionLabel: String? = null
    private var lastActionAtMs: Long = 0L

    // ---------------------------------------------------------------- demo mode (no phone)
    private val mazeRenderer = MazeRenderer()
    private val virtual = VirtualPlayer(skill = 0.9f, seed = 7L)
    private val demoGestures = GestureEngine()

    // ---------------------------------------------------------------- effects
    private class Particle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var life: Float,
        val color: Int,
        val size: Float,
    )

    private val particles = ArrayList<Particle>(256)
    private val popups = ArrayList<Popup>(16)
    private val skyStars = ArrayList<FloatArray>(70)
    private var ridge: Path? = null
    private class Popup(val text: String, val x: Float, var y: Float, var life: Float, val color: Int)

    private val rng = Random(42)
    private var shake = 0f
    private var flash = 0f
    private var flashColor = Color.WHITE
    private var judgment: String? = null
    private var judgmentColor = Color.WHITE
    private var judgmentAtMs = 0L
    private var comboPop = 0f
    private var countdownEndsAt = 0L
    private var lastCountdownShown = -1
    private var lastFrameMs = 0L
    private var note: String? = null
    private var noteAtMs = 0L
    private var qrCache: Bitmap? = null
    private var qrCacheFor: String = ""

    // ---------------------------------------------------------------- geometry
    private var horizonY = 0f
    private var floorY = 0f
    private var vpX = 0f
    private var unit = 1f // one "screen unit" = height / 1000, keeps sizes resolution independent

    /**
     * Height of the box the player's body is drawn into. Obstacle heights are expressed as a
     * fraction of it, which is what makes "duck under this" land just above the avatar's head no
     * matter the screen size.
     */
    private var avatarHeight = 0f

    // ---------------------------------------------------------------- paints
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val bgPaint = Paint()
    private var bgShader: Shader? = null

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        keepScreenOn = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        horizonY = h * 0.34f
        floorY = h * 0.95f
        vpX = w / 2f
        unit = h / 1000f
        avatarHeight = h * AVATAR_BOX_FRACTION
        bgShader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF120A2A.toInt(), 0xFF2A0B4A.toInt(), 0xFF06060F.toInt()),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
        bgPaint.shader = bgShader
    }

    // ---------------------------------------------------------------- input from the link

    fun onPhonePaired(device: String) {
        connectedDevice = device
        demoMode = false
        virtual.reset()
        if (screen == Screen.PAIRING) goTo(Screen.MENU)
        onSound?.invoke(Sfx.Kind.PAIR)
        invalidate()
    }

    fun onPhoneDropped() {
        connectedDevice = null
        pose = null
        body = BodyState()
        cameraFrame = null
        if (!demoMode) {
            if (engine.phase == GamePhase.RUNNING) engine.stop(SystemClock.elapsedRealtime())
            goTo(Screen.PAIRING)
        }
        invalidate()
    }

    fun onPose(snapshot: PoseSnapshot, state: BodyState) {
        if (demoMode) return
        pose = snapshot
        poseAtMs = SystemClock.elapsedRealtime()
        body = state
    }

    fun onCamera(bitmap: Bitmap?) {
        if (bitmap == null) return
        cameraFrame?.takeIf { it != bitmap }?.recycle()
        cameraFrame = bitmap
        cameraFrameAtMs = SystemClock.elapsedRealtime()
    }

    fun onAction(action: PlayerAction, timestampMs: Long) {
        if (action != PlayerAction.STEP) {
            lastActionLabel = label(action)
            lastActionAtMs = SystemClock.elapsedRealtime()
        }
        when (screen) {
            Screen.PLAYING -> if (isMaze) maze.submit(action, timestampMs) else engine.submit(action, timestampMs)
            Screen.READY -> if (action == PlayerAction.HANDS_UP) startCountdown()
            Screen.MENU -> when (action) {
                // The remote is not required: turning your body walks the menu, hands up picks.
                PlayerAction.TURN_LEFT, PlayerAction.DODGE_LEFT -> onNavigate(-1)
                PlayerAction.TURN_RIGHT, PlayerAction.DODGE_RIGHT -> onNavigate(1)
                PlayerAction.HANDS_UP -> chooseSelected()
                else -> Unit
            }
            Screen.OVER -> if (action == PlayerAction.HANDS_UP) goTo(Screen.MENU)
            else -> Unit
        }
    }

    private val isMaze: Boolean get() = selected?.kind == Kind.MAZE

    /** OK / Enter on the remote. */
    /** Corner note for things like the music toggle. */
    fun flashNote(text: String) {
        note = text
        noteAtMs = SystemClock.elapsedRealtime()
        invalidate()
    }

    fun onConfirm() {
        when (screen) {
            Screen.PAIRING -> startDemo()
            Screen.MENU -> chooseSelected()
            Screen.READY -> startCountdown()
            Screen.PLAYING, Screen.COUNTDOWN -> Unit
            Screen.OVER -> goTo(Screen.MENU)
            Screen.RECORDS -> goTo(Screen.MENU)
        }
    }

    /** Left/right on the remote: walks the mode carousel. */
    fun onNavigate(delta: Int): Boolean {
        if (screen != Screen.MENU || menu.isEmpty()) return false
        menuIndex = ((menuIndex + delta) % menu.size + menu.size) % menu.size
        onSound?.invoke(Sfx.Kind.TICK)
        invalidate()
        return true
    }

    fun onRecords(): Boolean {
        if (screen != Screen.MENU && screen != Screen.OVER) return false
        goTo(Screen.RECORDS)
        return true
    }

    private fun chooseSelected() {
        val entry = selected ?: return
        duelScores = intArrayOf(-1, -1)
        duelTurn = 0
        if (entry.kind == Kind.RUNNER) entry.source?.let { engine.setSource(it) }
        onSound?.invoke(Sfx.Kind.PAIR)
        goTo(Screen.READY)
    }

    fun onBackPressed(): Boolean = when (screen) {
        Screen.PLAYING, Screen.COUNTDOWN -> {
            val now = SystemClock.elapsedRealtime()
            engine.stop(now)
            maze.stop(now)
            goTo(Screen.MENU)
            true
        }
        Screen.RECORDS, Screen.OVER -> {
            goTo(Screen.MENU)
            true
        }
        Screen.READY -> {
            goTo(Screen.MENU)
            true
        }
        Screen.MENU -> {
            if (demoMode) {
                demoMode = false
                goTo(Screen.PAIRING)
                true
            } else {
                false
            }
        }
        Screen.PAIRING -> false
    }

    private fun startDemo() {
        demoMode = true
        virtual.reset()
        demoGestures.reset()
        // The demo plays the runner: it knows how to read obstacles, not how to march a maze.
        menu.firstOrNull { it.kind == Kind.RUNNER && !it.duel }?.let {
            menuIndex = menu.indexOf(it)
            it.source?.let { source -> engine.setSource(source) }
        }
        goTo(Screen.READY)
        startCountdown()
    }

    private fun startCountdown() {
        countdownEndsAt = SystemClock.elapsedRealtime() + 3_200L
        lastCountdownShown = -1
        goTo(Screen.COUNTDOWN)
        onSound?.invoke(Sfx.Kind.START)
    }

    private fun goTo(next: Screen) {
        if (screen == next) return
        screen = next
        onScreenChanged?.invoke(next)
        invalidate()
    }

    // ---------------------------------------------------------------- game loop

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.elapsedRealtime()
        val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 100L)) / 1000f
        lastFrameMs = now

        if (demoMode) driveDemo(now)

        when (screen) {
            Screen.COUNTDOWN -> {
                val remaining = countdownEndsAt - now
                val shown = ((remaining + 999) / 1000).toInt()
                if (shown != lastCountdownShown && shown in 1..3) {
                    lastCountdownShown = shown
                    onSound?.invoke(Sfx.Kind.TICK)
                }
                if (remaining <= 0) {
                    if (isMaze) maze.start(now) else engine.start(now)
                    goTo(Screen.PLAYING)
                    onFeedback?.invoke(FeedbackMsg(FeedbackMsg.START, "¡DALE!"))
                }
            }
            Screen.PLAYING -> if (isMaze) {
                maze.setWalking(effectiveBody(now).walk)
                consumeMaze(maze.tick(now), now)
            } else {
                consume(engine.tick(now, effectiveBody(now)), now)
            }
            else -> Unit
        }

        stepEffects(dt)

        val saved = canvas.save()
        if (shake > 0.01f) {
            canvas.translate(
                (rng.nextFloat() - 0.5f) * shake * 40f * unit,
                (rng.nextFloat() - 0.5f) * shake * 26f * unit,
            )
        }

        if (isMaze && (screen == Screen.PLAYING || screen == Screen.COUNTDOWN)) {
            drawSkyOnly(canvas, now)
            mazeRenderer.layout(width, height, maze)
            mazeRenderer.draw(canvas, maze, now, unit)
        } else {
            drawWorld(canvas, now)
            // The corridor only holds obstacles while a run is on: nothing lingers behind menus.
            if (screen == Screen.PLAYING) drawObstacles(canvas, now, inFront = false)
            drawPlayer(canvas, now)
            if (screen == Screen.PLAYING) drawObstacles(canvas, now, inFront = true)
        }
        drawParticles(canvas)
        canvas.restoreToCount(saved)

        if (screen == Screen.PLAYING || screen == Screen.COUNTDOWN) {
            if (isMaze) mazeRenderer.drawHud(canvas, maze, unit, width, body.walk) else drawHud(canvas, now)
        }
        if (screen == Screen.PLAYING) drawJudgment(canvas, now)

        when (screen) {
            Screen.PAIRING -> drawPairing(canvas, now)
            Screen.MENU -> drawMenu(canvas, now)
            Screen.READY -> drawReady(canvas, now)
            Screen.COUNTDOWN -> drawCountdown(canvas, now)
            Screen.OVER -> drawGameOver(canvas)
            Screen.RECORDS -> drawRecords(canvas)
            Screen.PLAYING -> Unit
        }

        // Drawn last so the live thumbnail of the player stays visible over the menus.
        drawCameraPip(canvas, now)
        drawBrand(canvas, now)

        if (flash > 0.01f) {
            fill.shader = null
            fill.color = withAlpha(flashColor, (flash * 150).toInt())
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        }

        postInvalidateOnAnimation()
    }

    /** In demo mode a virtual body plays the game through the real gesture pipeline. */
    private fun driveDemo(now: Long) {
        val snapshot = virtual.snapshotFor(now, engine.obstacles)
        val result = demoGestures.update(snapshot)
        pose = snapshot
        poseAtMs = now
        body = result.state
        for (event in result.events) {
            lastActionLabel = label(event.action)
            lastActionAtMs = now
            if (screen == Screen.PLAYING) engine.submit(event)
        }
    }

    private fun effectiveBody(now: Long): BodyState =
        if (now - poseAtMs > 600L) BodyState(tracked = false) else body

    private fun consume(events: List<GameEvent>, now: Long) {
        for (event in events) when (event) {
            is GameEvent.Cleared -> {
                val perfect = event.rating == Rating.PERFECT
                val kind = event.obstacle.kind
                judgment = when {
                    kind == ObstacleKind.STAR -> "¡ESTRELLA!"
                    kind.avoid -> "¡BIEN ESQUIVADA!"
                    perfect -> "¡PERFECTO!"
                    else -> "¡BIEN!"
                }
                judgmentColor = when {
                    kind == ObstacleKind.STAR -> COLOR_LEVEL
                    perfect -> COLOR_PERFECT
                    else -> COLOR_GOOD
                }
                judgmentAtMs = now
                comboPop = 1f
                flash = if (perfect) 0.55f else 0.25f
                flashColor = judgmentColor
                val splash = when {
                    kind == ObstacleKind.STAR -> COLOR_LEVEL
                    kind.isPunchTarget -> fruitPalette(event.obstacle.id).first
                    else -> judgmentColor
                }
                burst(event.obstacle, if (kind == ObstacleKind.STAR) 48 else if (perfect) 34 else 16, splash)
                popup(event.obstacle, "+${event.points}", judgmentColor)
                onSound?.invoke(if (perfect) Sfx.Kind.PERFECT else Sfx.Kind.GOOD)
                onFeedback?.invoke(
                    FeedbackMsg(
                        if (perfect) FeedbackMsg.PERFECT else FeedbackMsg.GOOD,
                        judgment ?: "",
                        event.points,
                        event.combo,
                    ),
                )
            }
            is GameEvent.Missed -> {
                val exploded = event.obstacle.kind.avoid
                judgment = if (exploded) "¡BOOM!" else "¡TE DIO!"
                judgmentColor = COLOR_MISS
                judgmentAtMs = now
                shake = if (exploded) 1.6f else 1f
                flash = if (exploded) 1f else 0.7f
                flashColor = COLOR_MISS
                burst(event.obstacle, if (exploded) 46 else 22, COLOR_MISS)
                if (exploded) burst(event.obstacle, 20, 0xFFFFB020.toInt())
                onSound?.invoke(Sfx.Kind.MISS)
                onFeedback?.invoke(FeedbackMsg(FeedbackMsg.MISS, "¡TE DIO!", 0, 0))
            }
            is GameEvent.LevelUp -> {
                judgment = "NIVEL ${event.level}"
                judgmentColor = COLOR_LEVEL
                judgmentAtMs = now
                onSound?.invoke(Sfx.Kind.LEVEL)
                onFeedback?.invoke(FeedbackMsg(FeedbackMsg.LEVEL, "NIVEL ${event.level}", 0, engine.combo))
            }
            is GameEvent.Over -> finishRun(event.score, quality = event.stats.accuracy)
            is GameEvent.Whiff -> {
                lastActionLabel = label(event.action) + " (al aire)"
                lastActionAtMs = now
            }
            else -> Unit
        }
    }

    private fun popup(obstacle: Obstacle, text: String, color: Int) {
        val p = obstacle.progress(SystemClock.elapsedRealtime()).coerceIn(0f, 1.2f)
        val pos = project(laneOf(obstacle.kind, obstacle.id), heightOf(obstacle.kind), p)
        popups.add(Popup(text, pos[0], pos[1], 1f, color))
        if (popups.size > 12) popups.removeAt(0)
    }

    private fun stepEffects(dt: Float) {
        shake = (shake - dt * 3.2f).coerceAtLeast(0f)
        flash = (flash - dt * 2.6f).coerceAtLeast(0f)
        comboPop = (comboPop - dt * 2.4f).coerceAtLeast(0f)
        val fading = popups.iterator()
        while (fading.hasNext()) {
            val p = fading.next()
            p.y -= dt * 110f * unit
            p.life -= dt * 0.9f
            if (p.life <= 0f) fading.remove()
        }
        val it = particles.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.vy += 900f * unit * dt
            p.life -= dt * 1.4f
            if (p.life <= 0f) it.remove()
        }
    }

    private fun burst(obstacle: Obstacle, count: Int, color: Int) {
        val p = obstacle.progress(SystemClock.elapsedRealtime()).coerceIn(0f, 1.2f)
        val pos = project(laneOf(obstacle.kind, obstacle.id), heightOf(obstacle.kind), p)
        repeat(count) {
            val angle = rng.nextFloat() * 6.2832f
            val speed = (180f + rng.nextFloat() * 620f) * unit
            particles.add(
                Particle(
                    x = pos[0],
                    y = pos[1],
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed - 220f * unit,
                    life = 0.6f + rng.nextFloat() * 0.5f,
                    color = color,
                    size = (4f + rng.nextFloat() * 9f) * unit,
                ),
            )
        }
        if (particles.size > 400) repeat(particles.size - 400) { particles.removeAt(0) }
    }

    // ---------------------------------------------------------------- projection

    /** lane: -1 left .. +1 right. height: 0 floor .. 1 head. depth: 0 horizon .. 1 at player. */
    private fun project(lane: Float, height: Float, depth: Float): FloatArray {
        val s = perspective(depth)
        val groundY = horizonY + (floorY - horizonY) * s
        val x = vpX + lane * width * 0.46f * s
        val y = groundY - height * avatarHeight * s
        return floatArrayOf(x, y, s)
    }

    private fun perspective(depth: Float): Float = 0.10f + 0.90f * depth.coerceIn(0f, 1.4f).pow(2.1f)

    private fun laneOf(kind: ObstacleKind, id: Long = 0L): Float = when (kind) {
        ObstacleKind.WALL_LEFT -> -0.62f
        ObstacleKind.WALL_RIGHT -> 0.62f
        ObstacleKind.FRUIT_LEFT -> -0.34f
        ObstacleKind.FRUIT_RIGHT -> 0.34f
        // Off the centre line, alternating: a fruit dead ahead lands on the avatar's head and you
        // cannot read it until it is on top of you.
        ObstacleKind.FRUIT, ObstacleKind.BOMB -> if (id % 2L == 0L) -0.22f else 0.22f
        else -> 0f
    }

    /** Fractions of [avatarHeight]: 0 is the floor, ~0.78 is the head, 1 is above it. */
    private fun heightOf(kind: ObstacleKind): Float = when (kind) {
        ObstacleKind.LOW_BAR -> 0.22f   // knee high: you have to jump
        ObstacleKind.HIGH_BAR -> 0.95f  // just over the head: you have to duck
        ObstacleKind.FRUIT, ObstacleKind.FRUIT_LEFT, ObstacleKind.FRUIT_RIGHT -> 0.62f
        ObstacleKind.BOMB -> 0.58f
        ObstacleKind.STAR -> 1.16f      // above the head: both hands up
        ObstacleKind.LASER -> 0.05f
        ObstacleKind.WALL_LEFT, ObstacleKind.WALL_RIGHT -> 0.50f
    }

    private fun colorOf(kind: ObstacleKind): Int = when (kind) {
        ObstacleKind.LOW_BAR -> 0xFFFF2E88.toInt()
        ObstacleKind.HIGH_BAR -> 0xFF22E7FF.toInt()
        ObstacleKind.WALL_LEFT, ObstacleKind.WALL_RIGHT -> 0xFFFFB020.toInt()
        ObstacleKind.FRUIT, ObstacleKind.FRUIT_LEFT, ObstacleKind.FRUIT_RIGHT -> 0xFF7CFF4A.toInt()
        ObstacleKind.BOMB -> 0xFFFF3B3B.toInt()
        ObstacleKind.STAR -> 0xFFFFE24A.toInt()
        ObstacleKind.LASER -> 0xFFFF3B3B.toInt()
    }

    /** Watermelon, orange, lemon, grape: picked by id so a fruit keeps its colour as it flies. */
    private fun fruitPalette(id: Long): Pair<Int, Int> = when ((id % 4L).toInt()) {
        0 -> 0xFFFF4D6D.toInt() to 0xFF7CFF4A.toInt()
        1 -> 0xFFFF9F1C.toInt() to 0xFFFFD166.toInt()
        2 -> 0xFFC8FF4A.toInt() to 0xFF7CFF4A.toInt()
        else -> 0xFFB07CFF.toInt() to 0xFFE0C3FF.toInt()
    }

    // ---------------------------------------------------------------- world

    private fun drawWorld(canvas: Canvas, now: Long) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        drawSky(canvas, now)

        // horizon glow
        stroke.shader = null
        stroke.strokeWidth = 3f * unit
        stroke.color = 0x8822E7FF.toInt()
        canvas.drawLine(0f, horizonY, width.toFloat(), horizonY, stroke)

        // floor: perspective grid, scrolling towards the player
        val speed = if (screen == Screen.PLAYING) 0.00042f else 0.00016f
        val phase = (now * speed) % 1f
        stroke.strokeWidth = 2f * unit
        for (i in 0 until 14) {
            val d = ((i / 14f) + phase) % 1f
            val s = perspective(d)
            val y = horizonY + (floorY - horizonY) * s
            stroke.color = withAlpha(0xFF22E7FF.toInt(), (28 + 150 * s).toInt().coerceAtMost(255))
            canvas.drawLine(0f, y, width.toFloat(), y, stroke)
        }
        for (lane in -3..3) {
            val far = project(lane * 0.42f, 0f, 0.02f)
            val near = project(lane * 0.42f, 0f, 1.25f)
            stroke.color = if (lane == 0) 0x3322E7FF else 0x2222E7FF
            stroke.strokeWidth = 2f * unit
            canvas.drawLine(far[0], far[1], near[0], near[1], stroke)
        }

        // side rails
        for (side in intArrayOf(-1, 1)) {
            val path = Path()
            val far = project(side * 1.02f, 0f, 0.02f)
            val near = project(side * 1.02f, 0f, 1.3f)
            path.moveTo(far[0], far[1])
            path.lineTo(near[0], near[1])
            stroke.color = 0x55FF2E88
            stroke.strokeWidth = 4f * unit
            canvas.drawPath(path, stroke)
        }
    }

    /**
     * Obstacles further away than the player are drawn behind their body, and the ones already
     * sweeping past them in front, so a bar you failed to jump visibly hits you.
     */
    /** Star field, moon and a ridge on the horizon: depth for free, drawn once per frame. */
    private fun drawSky(canvas: Canvas, now: Long) {
        if (skyStars.isEmpty()) {
            val seeded = Random(99)
            repeat(70) {
                skyStars.add(
                    floatArrayOf(
                        seeded.nextFloat(),
                        seeded.nextFloat() * 0.85f,
                        0.6f + seeded.nextFloat() * 1.9f,
                        seeded.nextFloat() * 6.28f,
                    ),
                )
            }
        }
        fill.shader = null
        for (star in skyStars) {
            val twinkle = 0.55f + 0.45f * sin(now / 900.0 + star[3]).toFloat()
            fill.color = withAlpha(Color.WHITE, (110 * twinkle).toInt())
            canvas.drawCircle(star[0] * width, star[1] * horizonY, star[2] * unit, fill)
        }

        // moon
        fill.color = 0x22FFE24A
        canvas.drawCircle(width * 0.78f, horizonY * 0.34f, 120f * unit, fill)
        fill.color = 0xCCFFF3C4.toInt()
        canvas.drawCircle(width * 0.78f, horizonY * 0.34f, 52f * unit, fill)
        fill.color = 0xFF120A2A.toInt()
        canvas.drawCircle(width * 0.80f, horizonY * 0.32f, 44f * unit, fill)

        // the big sun-glow behind the corridor, kept from the original look
        fill.color = 0x33FF2E88
        canvas.drawCircle(vpX, horizonY - 40f * unit, 150f * unit, fill)
        fill.color = 0x22FFB020
        canvas.drawCircle(vpX, horizonY - 40f * unit, 220f * unit, fill)

        // ridge line
        if (ridge == null) {
            val path = Path()
            val peaks = 9
            path.moveTo(0f, horizonY)
            val seeded = Random(7)
            for (i in 0..peaks) {
                val x = width * i / peaks.toFloat()
                val h = (0.10f + seeded.nextFloat() * 0.22f) * horizonY
                path.lineTo(x - width / (peaks * 2f), horizonY - h)
                path.lineTo(x, horizonY)
            }
            path.lineTo(width.toFloat(), horizonY)
            ridge = path
        }
        fill.color = 0xFF160A33.toInt()
        ridge?.let { canvas.drawPath(it, fill) }
    }

    private fun drawObstacles(canvas: Canvas, now: Long, inFront: Boolean) {
        val list = engine.obstacles.sortedBy { it.progress(now) }
        for (obstacle in list) {
            val p = obstacle.progress(now)
            if (p < 0f) continue
            if ((p > 1f) != inFront) continue
            if (obstacle.resolved) {
                // cleared obstacles blow past the player instead of vanishing
                if (obstacle.rating != Rating.MISS && now - obstacle.resolvedMs > 260L) continue
                if (obstacle.rating == Rating.MISS && now - obstacle.resolvedMs > 380L) continue
            }
            drawObstacle(canvas, obstacle, p.coerceAtMost(1.35f), now)
        }
    }

    private fun drawObstacle(canvas: Canvas, obstacle: Obstacle, depth: Float, now: Long) {
        val kind = obstacle.kind
        val base = colorOf(kind)
        val pos = project(laneOf(kind, obstacle.id), heightOf(kind), depth)
        val s = pos[2]
        val alpha = (255 * min(1f, depth * 3.4f)).toInt().coerceIn(0, 255)
        val hitGlow = if (obstacle.resolved && obstacle.rating != Rating.MISS) {
            1f - ((now - obstacle.resolvedMs) / 260f).coerceIn(0f, 1f)
        } else 0f

        when (kind) {
            ObstacleKind.LOW_BAR -> {
                val halfW = width * 0.30f * s
                val h = 46f * unit * s
                glowRect(canvas, pos[0] - halfW, pos[1] - h, pos[0] + halfW, pos[1] + h * 0.4f, base, alpha, s)
                stroke.color = withAlpha(base, alpha)
                stroke.strokeWidth = 5f * unit * s
                var x = pos[0] - halfW
                while (x < pos[0] + halfW) {
                    canvas.drawLine(x, pos[1] - h, x + 22f * unit * s, pos[1] - h - 26f * unit * s, stroke)
                    x += 60f * unit * s
                }
            }
            ObstacleKind.HIGH_BAR -> {
                val halfW = width * 0.34f * s
                val h = 40f * unit * s
                glowRect(canvas, pos[0] - halfW, pos[1] - h, pos[0] + halfW, pos[1] + h, base, alpha, s)
                stroke.color = withAlpha(base, (alpha * 0.7f).toInt())
                stroke.strokeWidth = 6f * unit * s
                canvas.drawLine(pos[0] - halfW, pos[1] - h, pos[0] - halfW, pos[1] + 220f * unit * s, stroke)
                canvas.drawLine(pos[0] + halfW, pos[1] - h, pos[0] + halfW, pos[1] + 220f * unit * s, stroke)
            }
            ObstacleKind.WALL_LEFT, ObstacleKind.WALL_RIGHT -> {
                val halfW = width * 0.17f * s
                val halfH = height * 0.30f * s
                glowRect(canvas, pos[0] - halfW, pos[1] - halfH, pos[0] + halfW, pos[1] + halfH, base, alpha, s)
                val dir = if (kind == ObstacleKind.WALL_LEFT) 1f else -1f
                stroke.color = withAlpha(Color.WHITE, alpha)
                stroke.strokeWidth = 8f * unit * s
                val cx = pos[0] + dir * halfW * 1.9f
                canvas.drawLine(cx - dir * 30f * unit * s, pos[1], cx + dir * 30f * unit * s, pos[1], stroke)
                canvas.drawLine(cx + dir * 30f * unit * s, pos[1], cx, pos[1] - 26f * unit * s, stroke)
                canvas.drawLine(cx + dir * 30f * unit * s, pos[1], cx, pos[1] + 26f * unit * s, stroke)
            }
            ObstacleKind.FRUIT, ObstacleKind.FRUIT_LEFT, ObstacleKind.FRUIT_RIGHT ->
                drawFruit(canvas, obstacle, pos, s, alpha, now)
            ObstacleKind.BOMB -> drawBomb(canvas, pos, s, alpha, now)
            ObstacleKind.STAR -> drawStar(canvas, pos, s, alpha, now)
            ObstacleKind.LASER -> {
                val halfW = width * 0.42f * s
                for (i in 3 downTo 1) {
                    stroke.strokeWidth = i * 12f * unit * s
                    stroke.color = withAlpha(base, (alpha / (i * 1.6f)).toInt())
                    canvas.drawLine(pos[0] - halfW, pos[1], pos[0] + halfW, pos[1], stroke)
                }
                stroke.strokeWidth = 5f * unit * s
                stroke.color = withAlpha(Color.WHITE, alpha)
                canvas.drawLine(pos[0] - halfW, pos[1], pos[0] + halfW, pos[1], stroke)
            }
        }

        if (hitGlow > 0f) {
            fill.shader = null
            fill.color = withAlpha(Color.WHITE, (hitGlow * 160).toInt())
            canvas.drawCircle(pos[0], pos[1], 180f * unit * s * (1f + hitGlow), fill)
        }

        // the call-out: tells the player what to do, growing as the obstacle closes in
        if (!obstacle.resolved && depth > 0.42f) {
            val a = ((depth - 0.42f) / 0.35f).coerceIn(0f, 1f)
            textPaint.textSize = (52f + 46f * a) * unit
            textPaint.color = withAlpha(if (kind.avoid) COLOR_MISS else base, (a * 255).toInt())
            // Kept in its own band: above the body, below where the PERFECTO/TE DIO verdict lands.
            val callY = (pos[1] - 150f * unit * s - 30f * unit).coerceIn(height * 0.36f, height * 0.44f)
            canvas.drawText(kind.call, pos[0], callY, textPaint)
        }
    }

    /** A piece of fruit: body, shading, shine and a leaf. Reads as "hit me" from across the room. */
    private fun drawFruit(canvas: Canvas, obstacle: Obstacle, pos: FloatArray, s: Float, alpha: Int, now: Long) {
        val (skin, leaf) = fruitPalette(obstacle.id)
        val r = 92f * unit * s
        val wobble = sin(now / 260.0 + obstacle.id).toFloat() * 4f * unit * s
        val cx = pos[0]
        val cy = pos[1] + wobble

        fill.shader = null
        fill.color = withAlpha(skin, (alpha * 0.30f).toInt())
        canvas.drawCircle(cx, cy, r * 1.45f, fill)
        fill.color = withAlpha(skin, alpha)
        canvas.drawCircle(cx, cy, r, fill)
        // darker underside, then the shine on the upper left
        fill.color = withAlpha(0xFF000000.toInt(), (alpha * 0.22f).toInt())
        canvas.drawCircle(cx + r * 0.18f, cy + r * 0.22f, r * 0.82f, fill)
        fill.color = withAlpha(Color.WHITE, (alpha * 0.75f).toInt())
        canvas.drawCircle(cx - r * 0.34f, cy - r * 0.36f, r * 0.20f, fill)

        // leaf
        fill.color = withAlpha(leaf, alpha)
        canvas.save()
        canvas.rotate(-24f, cx, cy - r)
        canvas.drawOval(RectF(cx - r * 0.10f, cy - r * 1.34f, cx + r * 0.62f, cy - r * 0.96f), fill)
        canvas.restore()
        stroke.shader = null
        stroke.strokeWidth = 6f * unit * s
        stroke.color = withAlpha(0xFF6B3B1F.toInt(), alpha)
        canvas.drawLine(cx, cy - r * 0.94f, cx, cy - r * 1.20f, stroke)

        // which hand, when the fruit asks for one
        val hand = when (obstacle.kind) {
            ObstacleKind.FRUIT_LEFT -> "IZQ"
            ObstacleKind.FRUIT_RIGHT -> "DER"
            else -> null
        }
        if (hand != null && s > 0.35f) {
            textPaint.textSize = 44f * unit * s
            textPaint.color = withAlpha(Color.WHITE, alpha)
            canvas.drawText(hand, cx, cy + 16f * unit * s, textPaint)
        }
    }

    /** The one you must let pass: black, spiky, with a lit fuse and a red warning ring. */
    private fun drawBomb(canvas: Canvas, pos: FloatArray, s: Float, alpha: Int, now: Long) {
        val r = 96f * unit * s
        val cx = pos[0]
        val cy = pos[1]
        val pulse = 0.5f + 0.5f * sin(now / 170.0).toFloat()

        stroke.shader = null
        stroke.strokeWidth = (5f + 5f * pulse) * unit * s
        stroke.color = withAlpha(COLOR_MISS, (alpha * (0.45f + 0.4f * pulse)).toInt())
        canvas.drawCircle(cx, cy, r * 1.5f, stroke)

        fill.shader = null
        fill.color = withAlpha(0xFF0B0B14.toInt(), alpha)
        canvas.drawCircle(cx, cy, r, fill)
        stroke.strokeWidth = 5f * unit * s
        stroke.color = withAlpha(0xFF6E6E86.toInt(), alpha)
        canvas.drawCircle(cx, cy, r, stroke)
        fill.color = withAlpha(0xFF3A3A55.toInt(), alpha)
        canvas.drawCircle(cx - r * 0.32f, cy - r * 0.34f, r * 0.20f, fill)

        // fuse and spark
        stroke.strokeWidth = 7f * unit * s
        stroke.color = withAlpha(0xFF8A6A3A.toInt(), alpha)
        canvas.drawLine(cx + r * 0.4f, cy - r * 0.85f, cx + r * 0.75f, cy - r * 1.35f, stroke)
        fill.color = withAlpha(0xFFFFE24A.toInt(), alpha)
        canvas.drawCircle(cx + r * 0.75f, cy - r * 1.35f, (10f + 7f * pulse) * unit * s, fill)
        fill.color = withAlpha(0xFFFF7A2A.toInt(), (alpha * 0.6f).toInt())
        canvas.drawCircle(cx + r * 0.75f, cy - r * 1.35f, (20f + 12f * pulse) * unit * s, fill)
    }

    /** The bonus: a spinning five-pointed star you catch with both hands. */
    private fun drawStar(canvas: Canvas, pos: FloatArray, s: Float, alpha: Int, now: Long) {
        val r = 92f * unit * s
        val cx = pos[0]
        val cy = pos[1] + sin(now / 320.0).toFloat() * 10f * unit * s
        val spin = (now % 3600L) / 10f

        fill.shader = null
        fill.color = withAlpha(0xFFFFE24A.toInt(), (alpha * 0.28f).toInt())
        canvas.drawCircle(cx, cy, r * 1.7f, fill)

        val path = Path()
        for (i in 0 until 10) {
            val radius = if (i % 2 == 0) r else r * 0.44f
            val angle = Math.toRadians((spin + i * 36.0 - 90.0))
            val px = cx + (cos(angle) * radius).toFloat()
            val py = cy + (sin(angle) * radius).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        fill.color = withAlpha(0xFFFFE24A.toInt(), alpha)
        canvas.drawPath(path, fill)
        stroke.shader = null
        stroke.strokeWidth = 5f * unit * s
        stroke.color = withAlpha(Color.WHITE, alpha)
        canvas.drawPath(path, stroke)
    }

    private fun glowRect(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        color: Int,
        alpha: Int,
        s: Float,
    ) {
        val rect = RectF(left, top, right, bottom)
        fill.shader = null
        fill.color = withAlpha(color, (alpha * 0.28f).toInt())
        canvas.drawRoundRect(rect, 14f * unit * s, 14f * unit * s, fill)
        stroke.shader = null
        for (i in 3 downTo 1) {
            stroke.strokeWidth = i * 7f * unit * s
            stroke.color = withAlpha(color, (alpha / (i * 1.5f)).toInt())
            canvas.drawRoundRect(rect, 14f * unit * s, 14f * unit * s, stroke)
        }
        stroke.strokeWidth = 3f * unit * s
        stroke.color = withAlpha(Color.WHITE, (alpha * 0.9f).toInt())
        canvas.drawRoundRect(rect, 14f * unit * s, 14f * unit * s, stroke)
    }

    // ---------------------------------------------------------------- the player

    private fun drawPlayer(canvas: Canvas, now: Long) {
        val snapshot = pose
        val tracked = snapshot != null && now - poseAtMs < 900L

        // shadow on the floor
        fill.shader = null
        fill.color = 0x66000000
        canvas.drawOval(
            RectF(vpX - 150f * unit, floorY - 34f * unit, vpX + 150f * unit, floorY + 22f * unit),
            fill,
        )

        if (snapshot == null || !tracked) {
            textPaint.textSize = 44f * unit
            textPaint.color = 0x99FFFFFF.toInt()
            canvas.drawText(
                if (connectedDevice == null && !demoMode) "" else "Buscando tu cuerpo…",
                vpX,
                floorY - 300f * unit,
                textPaint,
            )
            return
        }

        // Map the normalized body into a box standing on the floor, mirrored like a mirror.
        val boxH = avatarHeight
        val boxW = width * 0.30f
        val left = vpX - boxW / 2f
        val top = floorY - boxH
        fun px(i: Int) = left + snapshot.x(i) * boxW
        fun py(i: Int) = top + snapshot.y(i) * boxH

        val tint = when {
            body.isAirborne -> 0xFFFFE24A.toInt()
            body.isCrouching -> 0xFFFFB020.toInt()
            body.isOnOneLeg -> 0xFF7CFF4A.toInt()
            abs(body.leanX) > 0.5f -> 0xFFFF9BE0.toInt()
            else -> 0xFF22E7FF.toInt()
        }

        stroke.shader = null
        for (pass in 2 downTo 0) {
            stroke.strokeWidth = (10f + pass * 11f) * unit
            stroke.color = withAlpha(tint, if (pass == 0) 255 else 60 - pass * 14)
            for ((a, b) in Lm.BONES) {
                if (snapshot.v(a) < 0.2f || snapshot.v(b) < 0.2f) continue
                canvas.drawLine(px(a), py(a), px(b), py(b), stroke)
            }
        }

        // joints
        fill.color = withAlpha(Color.WHITE, 220)
        for (i in intArrayOf(
            Lm.LEFT_SHOULDER, Lm.RIGHT_SHOULDER, Lm.LEFT_ELBOW, Lm.RIGHT_ELBOW,
            Lm.LEFT_WRIST, Lm.RIGHT_WRIST, Lm.LEFT_HIP, Lm.RIGHT_HIP,
            Lm.LEFT_KNEE, Lm.RIGHT_KNEE, Lm.LEFT_ANKLE, Lm.RIGHT_ANKLE,
        )) {
            if (snapshot.v(i) < 0.2f) continue
            canvas.drawCircle(px(i), py(i), 9f * unit, fill)
        }

        // head
        val headR = max(18f * unit, snapshot.dist(Lm.LEFT_SHOULDER, Lm.RIGHT_SHOULDER) * boxW * 0.42f)
        val headX = if (snapshot.v(Lm.NOSE) > 0.2f) px(Lm.NOSE) else (px(Lm.LEFT_SHOULDER) + px(Lm.RIGHT_SHOULDER)) / 2f
        val headY = if (snapshot.v(Lm.NOSE) > 0.2f) py(Lm.NOSE) else py(Lm.LEFT_SHOULDER) - headR
        fill.color = withAlpha(tint, 70)
        canvas.drawCircle(headX, headY, headR * 1.5f, fill)
        stroke.strokeWidth = 9f * unit
        stroke.color = withAlpha(tint, 255)
        canvas.drawCircle(headX, headY, headR, stroke)

        // the move that was just recognised, floating next to the avatar
        val label = lastActionLabel
        if (label != null && screen != Screen.OVER && screen != Screen.PAIRING && now - lastActionAtMs < 700L) {
            val a = 1f - (now - lastActionAtMs) / 700f
            textPaint.textSize = 36f * unit
            textPaint.color = withAlpha(Color.WHITE, (a * 235).toInt())
            canvas.drawText(label, vpX, height * 0.43f, textPaint)
        }
    }

    private fun drawParticles(canvas: Canvas) {
        fill.shader = null
        for (p in particles) {
            fill.color = withAlpha(p.color, (255 * p.life.coerceIn(0f, 1f)).toInt())
            canvas.drawCircle(p.x, p.y, p.size, fill)
        }
        textPaint.textAlign = Paint.Align.CENTER
        for (p in popups) {
            val a = p.life.coerceIn(0f, 1f)
            textPaint.textSize = (48f + 18f * (1f - a)) * unit
            textPaint.color = withAlpha(p.color, (255 * a).toInt())
            canvas.drawText(p.text, p.x, p.y, textPaint)
        }
    }

    // ---------------------------------------------------------------- HUD

    private fun drawHud(canvas: Canvas, now: Long) {
        val margin = 54f * unit

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 92f * unit
        textPaint.color = Color.WHITE
        canvas.drawText("${engine.score}", margin, margin + 78f * unit, textPaint)

        textPaint.textSize = 34f * unit
        textPaint.color = 0xAA22E7FF.toInt()
        canvas.drawText("${engine.modeTitle} · NIVEL ${engine.level}", margin, margin + 122f * unit, textPaint)

        if (engine.combo > 1) {
            val pop = 1f + comboPop * 0.35f
            textPaint.textSize = (54f * pop) * unit
            textPaint.color = COLOR_PERFECT
            canvas.drawText(
                "x${"%.1f".format(engine.multiplier)}  COMBO ${engine.combo}",
                margin,
                margin + 190f * unit,
                textPaint,
            )
            // How far the multiplier is from its ceiling, so the streak feels like it is going
            // somewhere instead of being just a number.
            val barW = 320f * unit
            val filled = ((engine.multiplier - 1f) / 4f).coerceIn(0f, 1f)
            fill.shader = null
            fill.color = 0x33FFFFFF
            canvas.drawRoundRect(RectF(margin, margin + 212f * unit, margin + barW, margin + 228f * unit), 8f * unit, 8f * unit, fill)
            fill.color = COLOR_PERFECT
            canvas.drawRoundRect(RectF(margin, margin + 212f * unit, margin + barW * filled, margin + 228f * unit), 8f * unit, 8f * unit, fill)
        }

        // lives
        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.textSize = 34f * unit
        textPaint.color = 0xAAFFFFFF.toInt()
        canvas.drawText("VIDAS", width - margin, margin + 34f * unit, textPaint)
        fill.shader = null
        for (i in 0 until 3) {
            val filled = i < engine.lives
            val cx = width - margin - i * 62f * unit - 20f * unit
            val cy = margin + 84f * unit
            fill.color = if (filled) COLOR_MISS else 0x33FFFFFF
            canvas.drawCircle(cx, cy, 22f * unit, fill)
            if (filled) {
                fill.color = withAlpha(Color.WHITE, 90)
                canvas.drawCircle(cx - 6f * unit, cy - 6f * unit, 7f * unit, fill)
            }
        }

        // routine progress bar, when playing a fixed choreography
        val duration = engine.totalDurationMs
        if (duration != null && duration > 0) {
            val p = (engine.elapsedMs.toFloat() / duration).coerceIn(0f, 1f)
            val barW = width * 0.34f
            val x0 = width - margin - barW
            val y0 = margin + 130f * unit
            fill.color = 0x44FFFFFF
            canvas.drawRoundRect(RectF(x0, y0, x0 + barW, y0 + 14f * unit), 7f * unit, 7f * unit, fill)
            fill.color = 0xFF22E7FF.toInt()
            canvas.drawRoundRect(RectF(x0, y0, x0 + barW * p, y0 + 14f * unit), 7f * unit, 7f * unit, fill)
        }

        textPaint.textAlign = Paint.Align.CENTER
    }

    private fun drawJudgment(canvas: Canvas, now: Long) {
        val text = judgment ?: return
        val age = now - judgmentAtMs
        if (age > 950L) return
        val p = age / 950f
        val pop = if (p < 0.18f) 0.6f + p / 0.18f * 0.55f else 1.15f - (p - 0.18f) * 0.12f
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 100f * unit * pop
        textPaint.color = withAlpha(judgmentColor, (255 * (1f - p * p)).toInt())
        canvas.drawText(text, vpX, height * 0.30f, textPaint)
    }

    private fun drawCameraPip(canvas: Canvas, now: Long) {
        val frame = cameraFrame?.takeIf { !it.isRecycled && now - cameraFrameAtMs < 4_000L }
        // Nothing to show while unpaired or in demo: just the one-line status.
        if (frame == null) {
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.textSize = 28f * unit
            textPaint.color = 0x99FFFFFF.toInt()
            canvas.drawText(statusLine(), 46f * unit, height - 40f * unit, textPaint)
            textPaint.textAlign = Paint.Align.CENTER
            return
        }
        val margin = 46f * unit
        val w = width * 0.125f
        val h = w * 4f / 3f
        val left = margin
        val top = height - margin - h

        fill.shader = null
        fill.color = 0xAA000000.toInt()
        canvas.drawRoundRect(RectF(left, top, left + w, top + h), 14f * unit, 14f * unit, fill)
        canvas.save()
        val clip = Path().apply {
            addRoundRect(RectF(left, top, left + w, top + h), 14f * unit, 14f * unit, Path.Direction.CW)
        }
        canvas.clipPath(clip)
        canvas.drawBitmap(frame, null, RectF(left, top, left + w, top + h), fill)
        canvas.restore()
        stroke.shader = null
        stroke.strokeWidth = 4f * unit
        stroke.color = if (body.tracked) 0xFF7CFF4A.toInt() else 0x66FFFFFF
        canvas.drawRoundRect(RectF(left, top, left + w, top + h), 14f * unit, 14f * unit, stroke)

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 26f * unit
        textPaint.color = 0xCCFFFFFF.toInt()
        canvas.drawText(statusLine(), left, top - 14f * unit, textPaint)
        textPaint.textAlign = Paint.Align.CENTER
    }

    // ---------------------------------------------------------------- maze mode

    private fun consumeMaze(events: List<MazeEvent>, now: Long) {
        for (event in events) when (event) {
            is MazeEvent.BombPlaced -> onSound?.invoke(Sfx.Kind.TICK)
            is MazeEvent.Exploded -> {
                shake = 0.9f
                flash = 0.35f
                flashColor = 0xFFFF7A2A.toInt()
                onSound?.invoke(Sfx.Kind.MISS)
                for (index in event.cells) {
                    val cx = (index % maze.cfg.width) + 0.5f
                    val cy = (index / maze.cfg.width) + 0.5f
                    burstAt(mazeRenderer.cellCenter(cx, cy), 6, 0xFFFF7A2A.toInt())
                }
            }
            is MazeEvent.BlockBroken ->
                burstAt(mazeRenderer.cellCenter(event.x + 0.5f, event.y + 0.5f), 8, 0xFFB0763A.toInt())
            is MazeEvent.EnemyKilled -> {
                val at = mazeRenderer.cellCenter(event.x, event.y)
                burstAt(at, 26, COLOR_PERFECT)
                popups.add(Popup("+${event.points}", at[0], at[1], 1f, COLOR_PERFECT))
                onSound?.invoke(Sfx.Kind.PERFECT)
                onFeedback?.invoke(FeedbackMsg(FeedbackMsg.PERFECT, "¡LE DISTE!", event.points, 0))
            }
            is MazeEvent.Hurt -> {
                judgment = "¡TE AGARRARON!"
                judgmentColor = COLOR_MISS
                judgmentAtMs = now
                shake = 1.4f
                flash = 0.8f
                flashColor = COLOR_MISS
                onSound?.invoke(Sfx.Kind.MISS)
                onFeedback?.invoke(FeedbackMsg(FeedbackMsg.MISS, "¡TE AGARRARON!"))
            }
            is MazeEvent.LevelCleared -> {
                judgment = "NIVEL ${event.level + 1}"
                judgmentColor = COLOR_LEVEL
                judgmentAtMs = now
                onSound?.invoke(Sfx.Kind.LEVEL)
                onFeedback?.invoke(FeedbackMsg(FeedbackMsg.LEVEL, "NIVEL ${event.level + 1}"))
            }
            is MazeEvent.Over -> finishRun(event.score, quality = (event.level - 1) / 5f)
            else -> Unit
        }
    }

    private fun burstAt(at: FloatArray, count: Int, color: Int) {
        repeat(count) {
            val angle = rng.nextFloat() * 6.2832f
            val speed = (120f + rng.nextFloat() * 420f) * unit
            particles.add(
                Particle(
                    at[0], at[1],
                    cos(angle) * speed, sin(angle) * speed - 120f * unit,
                    0.5f + rng.nextFloat() * 0.4f, color, (3f + rng.nextFloat() * 7f) * unit,
                ),
            )
        }
        if (particles.size > 400) repeat(particles.size - 400) { particles.removeAt(0) }
    }

    // ---------------------------------------------------------------- end of a run

    /** One exit for both games: medal, records, and the duel's turn taking. */
    private fun finishRun(score: Int, quality: Float) {
        medal = medalFor(score, quality)
        onSound?.invoke(Sfx.Kind.OVER)
        val entry = selected
        val modeKey = entry?.title ?: "ARCADE"
        onRecord?.invoke(modeKey, playerName, score)
        onFeedback?.invoke(FeedbackMsg(FeedbackMsg.OVER, "FIN", score, 0))

        if (entry?.duel == true) {
            duelScores[duelTurn] = score
            if (duelTurn == 0) {
                duelTurn = 1
                goTo(Screen.READY)
                return
            }
        }
        goTo(Screen.OVER)
    }

    private fun medalFor(score: Int, quality: Float): Medal = when {
        quality >= 0.9f && score >= 6_000 -> Medal.S
        quality >= 0.75f && score >= 3_500 -> Medal.A
        quality >= 0.55f && score >= 1_500 -> Medal.B
        score >= 600 -> Medal.C
        else -> Medal.D
    }

    // ---------------------------------------------------------------- menu & records

    private fun drawSkyOnly(canvas: Canvas, now: Long) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        drawSky(canvas, now)
    }

    private fun drawMenu(canvas: Canvas, now: Long) {
        panel(canvas, height * 0.06f, height * 0.94f, 0.05f)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 40f * unit
        textPaint.color = 0x99FFFFFF.toInt()
        canvas.drawText("ELEGÍ CÓMO JUGAR", vpX, height * 0.155f, textPaint)

        val entry = selected ?: return
        val cardW = width * 0.46f
        val cardH = height * 0.34f
        val card = RectF(vpX - cardW / 2f, height * 0.22f, vpX + cardW / 2f, height * 0.22f + cardH)
        fill.shader = null
        fill.color = 0xFF160B2E.toInt()
        canvas.drawRoundRect(card, 24f * unit, 24f * unit, fill)
        stroke.shader = null
        stroke.strokeWidth = 6f * unit
        val pulse = 0.5f + 0.5f * sin(now / 380.0).toFloat()
        stroke.color = withAlpha(entry.accent, (170 + 85 * pulse).toInt())
        canvas.drawRoundRect(card, 24f * unit, 24f * unit, stroke)

        textPaint.textSize = 78f * unit
        textPaint.color = entry.accent
        canvas.drawText(entry.title, vpX, card.top + 100f * unit, textPaint)
        textPaint.textSize = 32f * unit
        textPaint.color = 0xCCFFFFFF.toInt()
        for ((i, line) in wrap(entry.subtitle, 42).withIndex()) {
            canvas.drawText(line, vpX, card.top + (156f + i * 44f) * unit, textPaint)
        }

        val best = records[entry.title]?.firstOrNull()
        textPaint.textSize = 30f * unit
        textPaint.color = 0xFFFFE24A.toInt()
        canvas.drawText(
            if (best == null) "todavía nadie lo jugó" else "RÉCORD  ${best.second}  ·  ${best.first}",
            vpX, card.bottom - 30f * unit, textPaint,
        )

        // the neighbours, so it reads as a carousel
        if (menu.size > 1) {
            textPaint.textSize = 34f * unit
            val prev = menu[(menuIndex - 1 + menu.size) % menu.size]
            val next = menu[(menuIndex + 1) % menu.size]
            textPaint.color = 0x55FFFFFF
            canvas.drawText("◀  ${prev.title}", vpX - cardW * 0.78f, card.centerY(), textPaint)
            canvas.drawText("${next.title}  ▶", vpX + cardW * 0.78f, card.centerY(), textPaint)
        }

        textPaint.textSize = 34f * unit
        textPaint.color = withAlpha(0xFFFFE24A.toInt(), (150 + 105 * pulse).toInt())
        canvas.drawText("OK para jugar  ·  ◀ ▶ para cambiar  ·  ▼ récords", vpX, height * 0.68f, textPaint)

        textPaint.textSize = 28f * unit
        textPaint.color = 0x99FFFFFF.toInt()
        canvas.drawText(
            if (connectedDevice != null) "Jugás como $playerName" else "Escaneá el QR con el celular para jugar",
            vpX, height * 0.75f, textPaint,
        )
        textPaint.textSize = 26f * unit
        textPaint.color = 0x77FFFFFF
        canvas.drawText("También podés girar el cuerpo para elegir y levantar las manos para entrar", vpX, height * 0.80f, textPaint)
    }

    private fun drawRecords(canvas: Canvas) {
        panel(canvas, height * 0.08f, height * 0.92f, 0.16f)
        textPaint.textAlign = Paint.Align.CENTER
        val entry = selected
        textPaint.textSize = 76f * unit
        textPaint.color = 0xFFFFE24A.toInt()
        canvas.drawText("RÉCORDS", vpX, height * 0.20f, textPaint)
        textPaint.textSize = 36f * unit
        textPaint.color = 0xCC22E7FF.toInt()
        canvas.drawText(entry?.title ?: "", vpX, height * 0.26f, textPaint)

        val rows = records[entry?.title] ?: emptyList()
        if (rows.isEmpty()) {
            textPaint.textSize = 34f * unit
            textPaint.color = 0x99FFFFFF.toInt()
            canvas.drawText("Nadie jugó todavía. Sé el primero.", vpX, height * 0.45f, textPaint)
        } else {
            var y = height * 0.36f
            for ((i, row) in rows.take(5).withIndex()) {
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.textSize = 44f * unit
                textPaint.color = if (i == 0) 0xFFFFE24A.toInt() else 0xDDFFFFFF.toInt()
                canvas.drawText("${i + 1}.  ${row.first}", width * 0.22f, y, textPaint)
                textPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText("${row.second}", width * 0.78f, y, textPaint)
                y += 66f * unit
            }
            textPaint.textAlign = Paint.Align.CENTER
        }
        textPaint.textSize = 30f * unit
        textPaint.color = 0x99FFFFFF.toInt()
        canvas.drawText("OK o ATRÁS para volver", vpX, height * 0.86f, textPaint)
    }

    private fun wrap(text: String, width: Int): List<String> {
        val out = ArrayList<String>(2)
        var line = StringBuilder()
        for (word in text.split(' ')) {
            if (line.length + word.length + 1 > width) {
                out.add(line.toString())
                line = StringBuilder()
            }
            if (line.isNotEmpty()) line.append(' ')
            line.append(word)
        }
        if (line.isNotEmpty()) out.add(line.toString())
        return out
    }

    /** Studio mark, plus whatever short note the remote just triggered. */
    private fun drawBrand(canvas: Canvas, now: Long) {
        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.textSize = 26f * unit
        textPaint.color = 0x66FFFFFF
        canvas.drawText("by sanacompany", width - 40f * unit, height - 34f * unit, textPaint)

        val shown = note
        if (shown != null && now - noteAtMs < 1_600L) {
            textPaint.textSize = 30f * unit
            textPaint.color = withAlpha(0xFFFFE24A.toInt(), (255 * (1f - (now - noteAtMs) / 1600f)).toInt())
            canvas.drawText(shown, width - 40f * unit, height - 76f * unit, textPaint)
        }
        textPaint.textAlign = Paint.Align.CENTER
    }

    private fun statusLine(): String = when {
        demoMode -> "DEMO · jugando solo, sin celular"
        connectedDevice != null && body.tracked -> "$connectedDevice · te veo"
        connectedDevice != null -> "$connectedDevice · no te veo"
        else -> "esperando el celular"
    }

    // ---------------------------------------------------------------- screens

    private fun panel(canvas: Canvas, top: Float, bottom: Float, inset: Float = 0.16f) {
        fill.shader = null
        fill.color = 0xE00A0618.toInt()
        val rect = RectF(width * inset, top, width * (1f - inset), bottom)
        canvas.drawRoundRect(rect, 26f * unit, 26f * unit, fill)
        stroke.shader = null
        stroke.strokeWidth = 4f * unit
        stroke.color = 0x8822E7FF.toInt()
        canvas.drawRoundRect(rect, 26f * unit, 26f * unit, stroke)
    }

    /**
     * The QR is rendered once into a bitmap of exactly one pixel per module and then blown up with
     * filtering off, so the squares stay hard-edged at any TV size and a phone camera locks on fast.
     */
    private fun qrBitmap(content: String): Bitmap? {
        if (content.isEmpty()) return null
        qrCache?.let { if (qrCacheFor == content && !it.isRecycled) return it }
        val bitmap = try {
            val hints = mapOf(
                com.google.zxing.EncodeHintType.MARGIN to 1,
                com.google.zxing.EncodeHintType.ERROR_CORRECTION to
                    com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M,
                com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8",
            )
            val matrix = com.google.zxing.qrcode.QRCodeWriter()
                .encode(content, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0, hints)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    pixels[y * w + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            null
        }
        qrCache = bitmap
        qrCacheFor = content
        return bitmap
    }

    private fun drawPairing(canvas: Canvas, now: Long) {
        panel(canvas, height * 0.06f, height * 0.94f, 0.04f)
        textPaint.textAlign = Paint.Align.CENTER

        textPaint.textSize = 96f * unit
        textPaint.color = 0xFF22E7FF.toInt()
        canvas.drawText("SALTO", vpX, height * 0.175f, textPaint)

        val leftX = width * 0.29f
        val rightX = width * 0.71f
        drawScanColumn(canvas, leftX)
        drawCodeColumn(canvas, rightX, now)

        // divider between the two ways in
        stroke.shader = null
        stroke.strokeWidth = 2f * unit
        stroke.color = 0x2222E7FF
        canvas.drawLine(vpX, height * 0.24f, vpX, height * 0.80f, stroke)

        textPaint.textSize = 32f * unit
        textPaint.color = 0xFFFFE24A.toInt()
        canvas.drawText("Apretá OK en el control para ver una demo sin celular", vpX, height * 0.915f, textPaint)
    }

    /** The no-install path: scan and play. */
    private fun drawScanColumn(canvas: Canvas, cx: Float) {
        textPaint.textSize = 44f * unit
        textPaint.color = 0xFF7CFF4A.toInt()
        canvas.drawText("ESCANEÁ Y JUGÁ", cx, height * 0.26f, textPaint)

        val qr = qrBitmap(qrTarget)
        if (qr == null) {
            textPaint.textSize = 32f * unit
            textPaint.color = 0xFFFF9B9B.toInt()
            canvas.drawText("Conectá esta tele al Wi-Fi", cx, height * 0.5f, textPaint)
            return
        }

        val side = height * 0.42f
        val top = height * 0.31f
        val quiet = 14f * unit
        fill.shader = null
        fill.color = Color.WHITE
        canvas.drawRoundRect(
            RectF(cx - side / 2f - quiet, top - quiet, cx + side / 2f + quiet, top + side + quiet),
            10f * unit, 10f * unit, fill,
        )
        // Filtering off: the modules must stay hard-edged for the phone camera to lock on.
        val wasFiltering = fill.isFilterBitmap
        fill.isFilterBitmap = false
        canvas.drawBitmap(qr, null, RectF(cx - side / 2f, top, cx + side / 2f, top + side), fill)
        fill.isFilterBitmap = wasFiltering

        textPaint.textSize = 30f * unit
        textPaint.color = 0xDDFFFFFF.toInt()
        canvas.drawText("con la cámara del celular · no instalás nada", cx, top + side + 50f * unit, textPaint)

        // The same address in plain text: a QR that will not focus should never be a dead end.
        textPaint.textSize = 34f * unit
        textPaint.color = 0xFF22E7FF.toInt()
        canvas.drawText(qrTarget.removeSuffix("/"), cx, top + side + 96f * unit, textPaint)

        textPaint.textSize = 23f * unit
        textPaint.color = 0x88FFFFFF.toInt()
        canvas.drawText("o escribí esa dirección en el navegador del celular", cx, top + side + 128f * unit, textPaint)
    }

    /** The installed-app path: type the code. */
    private fun drawCodeColumn(canvas: Canvas, cx: Float, now: Long) {
        textPaint.textSize = 44f * unit
        textPaint.color = 0xFFFF2E88.toInt()
        canvas.drawText("O CON LA APP", cx, height * 0.26f, textPaint)

        textPaint.textSize = 30f * unit
        textPaint.color = 0xCCFFFFFF.toInt()
        canvas.drawText("Abrí «Salto» y poné este código", cx, height * 0.325f, textPaint)

        val boxW = 96f * unit
        val gap = 18f * unit
        val totalW = pairingCode.length * boxW + (pairingCode.length - 1) * gap
        var x = cx - totalW / 2f
        val boxTop = height * 0.37f
        val pulse = 0.5f + 0.5f * sin(now / 420.0).toFloat()
        for (ch in pairingCode) {
            val rect = RectF(x, boxTop, x + boxW, boxTop + boxW * 1.25f)
            fill.shader = null
            fill.color = 0xFF160B2E.toInt()
            canvas.drawRoundRect(rect, 14f * unit, 14f * unit, fill)
            stroke.shader = null
            stroke.strokeWidth = 5f * unit
            stroke.color = withAlpha(0xFFFF2E88.toInt(), (150 + 105 * pulse).toInt())
            canvas.drawRoundRect(rect, 14f * unit, 14f * unit, stroke)
            textPaint.textSize = 84f * unit
            textPaint.color = Color.WHITE
            canvas.drawText(ch.toString(), rect.centerX(), rect.centerY() + 30f * unit, textPaint)
            x += boxW + gap
        }

        textPaint.textSize = 26f * unit
        textPaint.color = 0x99FFFFFF.toInt()
        canvas.drawText(
            if (address.isEmpty()) "Conectá la tele y el celular al mismo Wi-Fi" else "Esta tele: $address",
            cx, height * 0.60f, textPaint,
        )

        textPaint.textSize = 26f * unit
        textPaint.color = 0x88FFFFFF.toInt()
        canvas.drawText("Necesitás 2 o 3 metros libres delante del celular,", cx, height * 0.68f, textPaint)
        canvas.drawText("apoyado de forma que te vea entero", cx, height * 0.715f, textPaint)

        if (statusNote.isNotEmpty()) {
            textPaint.textSize = 24f * unit
            textPaint.color = 0x997CFF4A.toInt()
            canvas.drawText(statusNote, cx, height * 0.79f, textPaint)
        }
    }

    private fun drawReady(canvas: Canvas, now: Long) {
        panel(canvas, height * 0.12f, height * 0.88f, 0.12f)
        textPaint.textAlign = Paint.Align.CENTER

        textPaint.textSize = 96f * unit
        textPaint.color = 0xFF7CFF4A.toInt()
        val heading = when {
            demoMode -> "MODO DEMO"
            selected?.duel == true -> "TURNO DEL JUGADOR ${duelTurn + 1}"
            else -> selected?.title ?: "¡LISTO!"
        }
        canvas.drawText(heading, vpX, height * 0.25f, textPaint)

        val lines = if (isMaze) listOf(
            0xFF7CFF4A.toInt() to "MARCHÁ EN EL LUGAR y tu personaje camina",
            0xFF22E7FF.toInt() to "GIRÁ EL CUERPO y él gira para ese lado",
            0xFFFF2E88.toInt() to "PIÑA para dejar una bomba",
            0xFFFFB020.toInt() to "SALTÁ para frenar en seco",
            0xFFFF3B3B.toInt() to "No te quedes cerca de tu propia bomba",
        ) else listOf(
            0xFFFF2E88.toInt() to "SALTÁ la barra de abajo",
            0xFF22E7FF.toInt() to "AGACHATE cuando venga la viga",
            0xFFFFB020.toInt() to "MOVETE al costado que dice la flecha",
            0xFF7CFF4A.toInt() to "PIÑA a la fruta · con la mano que te pide",
            0xFFFF3B3B.toInt() to "NO le pegues a la bomba, dejala pasar",
            0xFFFFE24A.toInt() to "MANOS ARRIBA para agarrar la estrella",
            0xFFFF9BE0.toInt() to "UN PIE cuando pase el láser",
        )
        textPaint.textSize = 36f * unit
        var y = height * 0.33f
        for ((color, line) in lines) {
            textPaint.color = color
            canvas.drawText(line, vpX, y, textPaint)
            y += 50f * unit
        }

        val pulse = 0.5f + 0.5f * sin(now / 320.0).toFloat()
        textPaint.textSize = 42f * unit
        textPaint.color = withAlpha(0xFFFFE24A.toInt(), (150 + 105 * pulse).toInt())
        canvas.drawText(
            if (demoMode) "Arrancando…" else "Levantá las dos manos (o apretá OK) para arrancar",
            vpX,
            height * 0.78f,
            textPaint,
        )

        textPaint.textSize = 30f * unit
        textPaint.color = if (body.tracked) 0xFF7CFF4A.toInt() else 0xFFFF9B9B.toInt()
        canvas.drawText(
            if (body.tracked) "Te estoy viendo" else "Todavía no te veo: alejate un poco del celular",
            vpX,
            height * 0.84f,
            textPaint,
        )
    }

    private fun drawCountdown(canvas: Canvas, now: Long) {
        val remaining = countdownEndsAt - now
        val shown = ((remaining + 999) / 1000).toInt().coerceIn(0, 3)
        val fraction = 1f - ((remaining % 1000) / 1000f)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = (260f + 90f * (1f - fraction)) * unit
        textPaint.color = withAlpha(Color.WHITE, (255 * (1f - fraction * 0.55f)).toInt())
        canvas.drawText(if (shown > 0) "$shown" else "¡DALE!", vpX, height * 0.56f, textPaint)
    }

    private fun drawGameOver(canvas: Canvas) {
        panel(canvas, height * 0.10f, height * 0.90f, 0.12f)
        textPaint.textAlign = Paint.Align.CENTER
        val entry = selected
        val duel = entry?.duel == true && duelScores[0] >= 0 && duelScores[1] >= 0

        if (duel) {
            drawDuelResult(canvas)
            return
        }

        val stats = engine.stats
        val maze = isMaze
        val score = if (maze) this.maze.score else engine.score

        textPaint.textSize = 88f * unit
        textPaint.color = COLOR_MISS
        canvas.drawText("SE TERMINÓ", vpX, height * 0.22f, textPaint)

        // medal: the thing you come back to beat
        medal?.let { m ->
            val r = 78f * unit
            val cx = vpX
            val cy = height * 0.36f
            fill.shader = null
            fill.color = withAlpha(m.color, 45)
            canvas.drawCircle(cx, cy, r * 1.35f, fill)
            stroke.shader = null
            stroke.strokeWidth = 8f * unit
            stroke.color = m.color
            canvas.drawCircle(cx, cy, r, stroke)
            textPaint.textSize = 96f * unit
            textPaint.color = m.color
            canvas.drawText(m.label, cx, cy + 34f * unit, textPaint)
        }

        textPaint.textSize = 120f * unit
        textPaint.color = Color.WHITE
        canvas.drawText("$score", vpX, height * 0.56f, textPaint)

        textPaint.textSize = 34f * unit
        textPaint.color = 0xCCFFFFFF.toInt()
        canvas.drawText(
            if (maze) {
                "NIVEL ${this.maze.level}   ·   $playerName"
            } else {
                "PERFECTOS ${stats.perfect}   ·   BIEN ${stats.good}   ·   ERRADOS ${stats.missed}" +
                    "   ·   MEJOR COMBO ${stats.bestCombo}"
            },
            vpX, height * 0.64f, textPaint,
        )

        val best = records[entry?.title]?.firstOrNull()
        textPaint.textSize = 38f * unit
        textPaint.color = 0xFFFFE24A.toInt()
        canvas.drawText(
            if (best != null && best.second <= score) "¡RÉCORD NUEVO!" else "RÉCORD ${best?.second ?: score} · ${best?.first ?: playerName}",
            vpX, height * 0.72f, textPaint,
        )

        textPaint.textSize = 34f * unit
        textPaint.color = 0xFF7CFF4A.toInt()
        canvas.drawText("Manos arriba u OK para volver al menú   ·   ▼ récords", vpX, height * 0.82f, textPaint)
    }

    private fun drawDuelResult(canvas: Canvas) {
        textPaint.textSize = 84f * unit
        textPaint.color = 0xFFFFE24A.toInt()
        canvas.drawText("DUELO", vpX, height * 0.22f, textPaint)

        val winner = when {
            duelScores[0] > duelScores[1] -> 0
            duelScores[1] > duelScores[0] -> 1
            else -> -1
        }
        for (player in 0..1) {
            val x = if (player == 0) vpX - width * 0.17f else vpX + width * 0.17f
            val isWinner = winner == player
            textPaint.textSize = 40f * unit
            textPaint.color = if (isWinner) 0xFF7CFF4A.toInt() else 0x99FFFFFF.toInt()
            canvas.drawText("JUGADOR ${player + 1}", x, height * 0.36f, textPaint)
            textPaint.textSize = (if (isWinner) 108f else 84f) * unit
            textPaint.color = if (isWinner) Color.WHITE else 0xAAFFFFFF.toInt()
            canvas.drawText("${duelScores[player]}", x, height * 0.50f, textPaint)
            if (isWinner) {
                textPaint.textSize = 44f * unit
                textPaint.color = 0xFFFFE24A.toInt()
                canvas.drawText("¡GANA!", x, height * 0.60f, textPaint)
            }
        }
        if (winner < 0) {
            textPaint.textSize = 48f * unit
            textPaint.color = 0xFFFFE24A.toInt()
            canvas.drawText("EMPATE", vpX, height * 0.62f, textPaint)
        }
        textPaint.textSize = 34f * unit
        textPaint.color = 0xFF7CFF4A.toInt()
        canvas.drawText("OK para volver al menú", vpX, height * 0.80f, textPaint)
    }

    // ---------------------------------------------------------------- helpers

    private fun label(action: PlayerAction): String = when (action) {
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

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private companion object {
        /** How much of the screen height the player's body takes up. */
        const val AVATAR_BOX_FRACTION = 0.58f

        val COLOR_PERFECT = 0xFF7CFF4A.toInt()
        val COLOR_GOOD = 0xFF22E7FF.toInt()
        val COLOR_MISS = 0xFFFF3B5C.toInt()
        val COLOR_LEVEL = 0xFFFFE24A.toInt()
    }
}
