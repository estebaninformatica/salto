package com.salto.core

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * BOMBITA: the maze mode.
 *
 * The controls are the point. You march on the spot and your character walks forward; you turn
 * your body and the character turns with you; you throw a punch and it drops a bomb. Nothing is
 * mapped to a button, so the way you play it is by *moving like the character moves* — which is
 * the only reason to have a camera in the first place.
 *
 * Tank steering rather than "lean left to go left" is deliberate: with four directions on a grid,
 * leaning cannot express "down", and turning your shoulders is something the tracking reads well
 * from three metres away.
 *
 * Pure logic, driven by an injected clock, so all of it is unit tested.
 */
enum class Tile { EMPTY, SOFT, HARD }

enum class Dir(val dx: Int, val dy: Int) {
    UP(0, -1), RIGHT(1, 0), DOWN(0, 1), LEFT(-1, 0);

    fun left(): Dir = entries[(ordinal + 3) % 4]
    fun right(): Dir = entries[(ordinal + 1) % 4]
    fun opposite(): Dir = entries[(ordinal + 2) % 4]
}

data class MazeConfig(
    val width: Int = 13,
    val height: Int = 9,
    val softChance: Float = 0.40f,
    val lives: Int = 3,
    val fuseMs: Long = 2_200L,
    val fireMs: Long = 520L,
    val bombRange: Int = 2,
    val maxBombs: Int = 2,
    /** Cells per second at a full march. */
    val playerSpeed: Float = 3.2f,
    val enemySpeed: Float = 1.45f,
    val invulnerableMs: Long = 2_000L,
    /** Enemies on the first level; each level adds one, up to six. */
    val enemiesAtLevel1: Int = 2,
    val pointsBlock: Int = 15,
    val pointsEnemy: Int = 250,
    val pointsLevel: Int = 800,
)

class Bomb(val x: Int, val y: Int, val explodesAt: Long, val range: Int)

class Fire(val x: Int, val y: Int, val until: Long)

class Enemy(var x: Float, var y: Float, var dir: Dir, var alive: Boolean = true)

sealed interface MazeEvent {
    data object Started : MazeEvent
    data class BombPlaced(val x: Int, val y: Int) : MazeEvent
    data class Exploded(val x: Int, val y: Int, val cells: List<Int>) : MazeEvent
    data class BlockBroken(val x: Int, val y: Int) : MazeEvent
    data class EnemyKilled(val x: Float, val y: Float, val points: Int) : MazeEvent
    data class Hurt(val livesLeft: Int) : MazeEvent
    data class LevelCleared(val level: Int, val bonus: Int) : MazeEvent
    data class Over(val score: Int, val level: Int, val newHighScore: Boolean) : MazeEvent
}

class MazeGame(val cfg: MazeConfig = MazeConfig(), seed: Long = 7L) {

    private var rng = Random(seed)
    private val seed0 = seed

    private val tiles = Array(cfg.width * cfg.height) { Tile.EMPTY }
    val bombs = ArrayList<Bomb>(4)
    val fires = ArrayList<Fire>(24)
    val enemies = ArrayList<Enemy>(8)

    var phase: GamePhase = GamePhase.IDLE
        private set
    var score = 0
        private set
    var lives = cfg.lives
        private set
    var level = 1
        private set
    var highScore = 0

    var playerX = 1.5f
        private set
    var playerY = 1.5f
        private set
    var facing = Dir.RIGHT
        private set
    var walking = 0f
        private set

    private var invulnerableUntil = 0L
    /** A level with nobody in it was never "cleared": without this a bomb-only room resets itself. */
    private var spawnedThisLevel = 0
    private var lastTick = 0L
    private var startedAt = 0L

    val elapsedMs: Long get() = if (phase == GamePhase.IDLE) 0L else lastTick - startedAt
    val isInvulnerable: Boolean get() = lastTick < invulnerableUntil

    fun tileAt(x: Int, y: Int): Tile =
        if (x < 0 || y < 0 || x >= cfg.width || y >= cfg.height) Tile.HARD else tiles[y * cfg.width + x]

    private fun setTile(x: Int, y: Int, tile: Tile) {
        if (x in 0 until cfg.width && y in 0 until cfg.height) tiles[y * cfg.width + x] = tile
    }

    fun walkable(x: Int, y: Int): Boolean = tileAt(x, y) == Tile.EMPTY

    // ---------------------------------------------------------------- lifecycle

    fun start(nowMs: Long) {
        rng = Random(seed0)
        score = 0
        lives = cfg.lives
        level = 1
        startedAt = nowMs
        lastTick = nowMs
        phase = GamePhase.RUNNING
        buildLevel(nowMs)
    }

    private fun buildLevel(nowMs: Long) {
        bombs.clear()
        fires.clear()
        enemies.clear()
        for (y in 0 until cfg.height) {
            for (x in 0 until cfg.width) {
                val border = x == 0 || y == 0 || x == cfg.width - 1 || y == cfg.height - 1
                val pillar = x % 2 == 0 && y % 2 == 0
                setTile(
                    x, y,
                    when {
                        border || pillar -> Tile.HARD
                        rng.nextFloat() < cfg.softChance -> Tile.SOFT
                        else -> Tile.EMPTY
                    },
                )
            }
        }
        // The spawn corner is always clear, or the first bomb has nowhere to go.
        for ((x, y) in listOf(1 to 1, 2 to 1, 1 to 2)) setTile(x, y, Tile.EMPTY)

        playerX = 1.5f
        playerY = 1.5f
        facing = Dir.RIGHT
        invulnerableUntil = nowMs + cfg.invulnerableMs

        val count = (cfg.enemiesAtLevel1 + level - 1).coerceAtMost(6)
        spawnedThisLevel = 0
        var placed = 0
        var guard = 0
        while (placed < count && guard++ < 500) {
            val x = rng.nextInt(cfg.width)
            val y = rng.nextInt(cfg.height)
            // Far from the spawn, so nothing is waiting on top of the player.
            if (!walkable(x, y) || (x + y) < 6) continue
            enemies.add(Enemy(x + 0.5f, y + 0.5f, Dir.entries[rng.nextInt(4)]))
            placed++
        }
        spawnedThisLevel = placed
    }

    // ---------------------------------------------------------------- input

    /** 0 standing still, 1 marching hard. */
    fun setWalking(speed: Float) {
        walking = speed.coerceIn(0f, 1f)
    }

    fun submit(action: PlayerAction, nowMs: Long) {
        if (phase != GamePhase.RUNNING) return
        when (action) {
            PlayerAction.TURN_LEFT -> turn(facing.left())
            PlayerAction.TURN_RIGHT -> turn(facing.right())
            PlayerAction.PUNCH_LEFT, PlayerAction.PUNCH_RIGHT -> pendingBomb = true
            // A jump is the emergency brake: stop where you are.
            PlayerAction.JUMP -> walking = 0f
            else -> Unit
        }
    }

    private var pendingBomb = false

    private fun turn(next: Dir) {
        facing = next
        // Snap to the middle of the cell so a turn never leaves you wedged in a wall.
        playerX = cellX() + 0.5f
        playerY = cellY() + 0.5f
    }

    fun cellX(): Int = (playerX - 0.5f).roundToInt().coerceIn(0, cfg.width - 1)
    fun cellY(): Int = (playerY - 0.5f).roundToInt().coerceIn(0, cfg.height - 1)

    // ---------------------------------------------------------------- the loop

    fun tick(nowMs: Long): List<MazeEvent> {
        val out = ArrayList<MazeEvent>(4)
        if (phase != GamePhase.RUNNING) return out
        val dt = ((nowMs - lastTick).coerceIn(0L, 100L)) / 1000f
        lastTick = nowMs

        if (pendingBomb) {
            pendingBomb = false
            placeBomb(nowMs, out)
        }
        movePlayer(dt)
        moveEnemies(dt)
        updateBombs(nowMs, out)
        updateFires(nowMs, out)
        checkContact(nowMs, out)

        if (spawnedThisLevel > 0 && enemies.none { it.alive } && phase == GamePhase.RUNNING) {
            val bonus = cfg.pointsLevel * level
            score += bonus
            level += 1
            out.add(MazeEvent.LevelCleared(level - 1, bonus))
            buildLevel(nowMs)
        }
        return out
    }

    private fun placeBomb(nowMs: Long, out: MutableList<MazeEvent>) {
        if (bombs.size >= cfg.maxBombs) return
        val x = cellX()
        val y = cellY()
        if (bombs.any { it.x == x && it.y == y }) return
        bombs.add(Bomb(x, y, nowMs + cfg.fuseMs, cfg.bombRange + (level - 1) / 3))
        out.add(MazeEvent.BombPlaced(x, y))
    }

    private fun movePlayer(dt: Float) {
        if (walking <= 0.05f) return
        val step = cfg.playerSpeed * walking * dt
        var nx = playerX + facing.dx * step
        var ny = playerY + facing.dy * step

        // Slide towards the middle of the corridor on the axis we are not travelling along: it is
        // what makes marching into a doorway feel forgiving instead of fiddly.
        if (facing.dx != 0) ny += ((cellY() + 0.5f) - ny).coerceIn(-step, step)
        if (facing.dy != 0) nx += ((cellX() + 0.5f) - nx).coerceIn(-step, step)

        val edge = 0.36f
        val aheadX = (nx + facing.dx * edge).toInt()
        val aheadY = (ny + facing.dy * edge).toInt()
        val blocked = !walkable(aheadX, aheadY) ||
            bombs.any { it.x == aheadX && it.y == aheadY && (it.x != cellX() || it.y != cellY()) }
        if (blocked) {
            // Stop flush against the wall instead of shivering against it.
            if (facing.dx != 0) nx = cellX() + 0.5f
            if (facing.dy != 0) ny = cellY() + 0.5f
        }
        playerX = nx.coerceIn(0.5f, cfg.width - 0.5f)
        playerY = ny.coerceIn(0.5f, cfg.height - 0.5f)
    }

    private fun moveEnemies(dt: Float) {
        val speed = (cfg.enemySpeed + (level - 1) * 0.12f) * dt
        for (enemy in enemies) {
            if (!enemy.alive) continue
            var nx = enemy.x + enemy.dir.dx * speed
            var ny = enemy.y + enemy.dir.dy * speed
            val aheadX = (nx + enemy.dir.dx * 0.4f).toInt()
            val aheadY = (ny + enemy.dir.dy * 0.4f).toInt()
            if (!walkable(aheadX, aheadY)) {
                // Pick a new way at the junction, preferring anything but a U-turn.
                val options = Dir.entries.filter {
                    it != enemy.dir.opposite() &&
                        walkable((enemy.x + it.dx * 0.6f).toInt(), (enemy.y + it.dy * 0.6f).toInt())
                }
                enemy.dir = if (options.isNotEmpty()) options[rng.nextInt(options.size)] else enemy.dir.opposite()
                nx = enemy.x.toInt() + 0.5f
                ny = enemy.y.toInt() + 0.5f
            }
            enemy.x = nx
            enemy.y = ny
        }
    }

    private fun updateBombs(nowMs: Long, out: MutableList<MazeEvent>) {
        var exploded = true
        while (exploded) {
            exploded = false
            val due = bombs.filter { nowMs >= it.explodesAt }
            for (bomb in due) {
                bombs.remove(bomb)
                detonate(bomb, nowMs, out)
                exploded = true
            }
        }
    }

    private fun detonate(bomb: Bomb, nowMs: Long, out: MutableList<MazeEvent>) {
        val cells = ArrayList<Int>(1 + bomb.range * 4)
        fun burn(x: Int, y: Int) {
            fires.add(Fire(x, y, nowMs + cfg.fireMs))
            cells.add(y * cfg.width + x)
            // A bomb caught in the blast goes off with it.
            bombs.firstOrNull { it.x == x && it.y == y }?.let {
                bombs.remove(it)
                detonate(it, nowMs, out)
            }
        }
        burn(bomb.x, bomb.y)
        for (dir in Dir.entries) {
            for (i in 1..bomb.range) {
                val x = bomb.x + dir.dx * i
                val y = bomb.y + dir.dy * i
                when (tileAt(x, y)) {
                    Tile.HARD -> break
                    Tile.SOFT -> {
                        setTile(x, y, Tile.EMPTY)
                        score += cfg.pointsBlock
                        burn(x, y)
                        out.add(MazeEvent.BlockBroken(x, y))
                        break
                    }
                    Tile.EMPTY -> burn(x, y)
                }
            }
        }
        out.add(MazeEvent.Exploded(bomb.x, bomb.y, cells))
    }

    private fun updateFires(nowMs: Long, out: MutableList<MazeEvent>) {
        fires.removeAll { it.until <= nowMs }
        if (fires.isEmpty()) return

        for (enemy in enemies) {
            if (!enemy.alive) continue
            if (fires.any { it.x == enemy.x.toInt() && it.y == enemy.y.toInt() }) {
                enemy.alive = false
                val points = cfg.pointsEnemy * level
                score += points
                out.add(MazeEvent.EnemyKilled(enemy.x, enemy.y, points))
            }
        }
        enemies.removeAll { !it.alive }

        if (!isInvulnerable && fires.any { it.x == cellX() && it.y == cellY() }) hurt(nowMs, out)
    }

    private fun checkContact(nowMs: Long, out: MutableList<MazeEvent>) {
        if (isInvulnerable) return
        val caught = enemies.any { abs(it.x - playerX) < 0.62f && abs(it.y - playerY) < 0.62f }
        if (caught) hurt(nowMs, out)
    }

    private fun hurt(nowMs: Long, out: MutableList<MazeEvent>) {
        lives -= 1
        invulnerableUntil = nowMs + cfg.invulnerableMs
        playerX = 1.5f
        playerY = 1.5f
        facing = Dir.RIGHT
        out.add(MazeEvent.Hurt(lives))
        if (lives <= 0) {
            phase = GamePhase.OVER
            val isHigh = score > highScore
            if (isHigh) highScore = score
            out.add(MazeEvent.Over(score, level, isHigh))
        }
    }

    fun stop(nowMs: Long): List<MazeEvent> {
        if (phase != GamePhase.RUNNING) return emptyList()
        lastTick = nowMs
        phase = GamePhase.OVER
        val isHigh = score > highScore
        if (isHigh) highScore = score
        return listOf(MazeEvent.Over(score, level, isHigh))
    }
}
