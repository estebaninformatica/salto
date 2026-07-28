package com.salto.tv

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.salto.core.Dir
import com.salto.core.MazeGame
import com.salto.core.Tile
import kotlin.math.abs
import kotlin.math.sin

/**
 * Draws BOMBITA: a top-down board, seen slightly from above so blocks have a face and the player
 * can tell depth apart at three metres.
 *
 * Kept apart from the runner's renderer because they share nothing but the screen — mixing both
 * into one draw method is how that method becomes unreadable.
 */
class MazeRenderer {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private var cell = 0f
    private var originX = 0f
    private var originY = 0f

    fun layout(width: Int, height: Int, game: MazeGame) {
        cell = minOf(width * 0.70f / game.cfg.width, height * 0.74f / game.cfg.height)
        originX = (width - cell * game.cfg.width) / 2f
        originY = height * 0.15f
    }

    private fun px(x: Float) = originX + x * cell
    private fun py(y: Float) = originY + y * cell

    fun draw(canvas: Canvas, game: MazeGame, now: Long, unit: Float) {
        val board = RectF(
            px(0f) - 10f * unit,
            py(0f) - 10f * unit,
            px(game.cfg.width.toFloat()) + 10f * unit,
            py(game.cfg.height.toFloat()) + 10f * unit,
        )
        fill.color = 0xFF0C0A1E.toInt()
        canvas.drawRoundRect(board, 18f * unit, 18f * unit, fill)
        stroke.strokeWidth = 4f * unit
        stroke.color = 0x5522E7FF
        canvas.drawRoundRect(board, 18f * unit, 18f * unit, stroke)

        drawTiles(canvas, game, unit)
        drawBombs(canvas, game, now, unit)
        drawFires(canvas, game, now, unit)
        drawEnemies(canvas, game, now, unit)
        drawPlayer(canvas, game, now, unit)
    }

    private fun drawTiles(canvas: Canvas, game: MazeGame, unit: Float) {
        for (y in 0 until game.cfg.height) {
            for (x in 0 until game.cfg.width) {
                val left = px(x.toFloat())
                val top = py(y.toFloat())
                val rect = RectF(left, top, left + cell, top + cell)
                when (game.tileAt(x, y)) {
                    Tile.EMPTY -> {
                        fill.color = if ((x + y) % 2 == 0) 0xFF17123A.toInt() else 0xFF141031.toInt()
                        canvas.drawRect(rect, fill)
                    }
                    Tile.HARD -> {
                        // Body plus a lighter top face: cheap volume, reads instantly.
                        fill.color = 0xFF3B3170.toInt()
                        canvas.drawRect(rect, fill)
                        fill.color = 0xFF574A9E.toInt()
                        canvas.drawRect(RectF(left, top, left + cell, top + cell * 0.32f), fill)
                        stroke.strokeWidth = 2f * unit
                        stroke.color = 0x33000000
                        canvas.drawRect(rect, stroke)
                    }
                    Tile.SOFT -> {
                        fill.color = 0xFF8A5A2B.toInt()
                        canvas.drawRoundRect(rect, 6f * unit, 6f * unit, fill)
                        fill.color = 0xFFB0763A.toInt()
                        canvas.drawRoundRect(
                            RectF(left + cell * 0.08f, top + cell * 0.08f, left + cell * 0.92f, top + cell * 0.42f),
                            5f * unit, 5f * unit, fill,
                        )
                        stroke.strokeWidth = 3f * unit
                        stroke.color = 0x66000000
                        canvas.drawLine(left + cell * 0.5f, top + cell * 0.45f, left + cell * 0.5f, top + cell * 0.92f, stroke)
                    }
                }
            }
        }
    }

    private fun drawBombs(canvas: Canvas, game: MazeGame, now: Long, unit: Float) {
        for (bomb in game.bombs) {
            val cx = px(bomb.x + 0.5f)
            val cy = py(bomb.y + 0.5f)
            val left = (bomb.explodesAt - now).coerceAtLeast(0L)
            // Beats faster the closer it is to going off.
            val urgency = 1f - (left / game.cfg.fuseMs.toFloat()).coerceIn(0f, 1f)
            val beat = 1f + 0.14f * sin(now / (140.0 - urgency * 90.0)).toFloat()
            val r = cell * 0.34f * beat

            fill.color = 0x66000000
            canvas.drawOval(RectF(cx - r, cy + r * 0.55f, cx + r, cy + r * 1.15f), fill)
            fill.color = 0xFF14141F.toInt()
            canvas.drawCircle(cx, cy, r, fill)
            fill.color = 0xFF3A3A55.toInt()
            canvas.drawCircle(cx - r * 0.3f, cy - r * 0.32f, r * 0.22f, fill)
            stroke.strokeWidth = 4f * unit
            stroke.color = 0xFF8A6A3A.toInt()
            canvas.drawLine(cx + r * 0.35f, cy - r * 0.85f, cx + r * 0.7f, cy - r * 1.3f, stroke)
            fill.color = if (urgency > 0.7f) 0xFFFF7A2A.toInt() else 0xFFFFE24A.toInt()
            canvas.drawCircle(cx + r * 0.7f, cy - r * 1.3f, r * (0.18f + 0.12f * beat), fill)
        }
    }

    private fun drawFires(canvas: Canvas, game: MazeGame, now: Long, unit: Float) {
        for (fire in game.fires) {
            val left = px(fire.x.toFloat())
            val top = py(fire.y.toFloat())
            val life = ((fire.until - now).toFloat() / game.cfg.fireMs).coerceIn(0f, 1f)
            val inset = cell * 0.06f * (1f - life)
            val rect = RectF(left + inset, top + inset, left + cell - inset, top + cell - inset)
            fill.color = withAlpha(0xFFFF7A2A.toInt(), (230 * life).toInt())
            canvas.drawRoundRect(rect, 8f * unit, 8f * unit, fill)
            val inner = cell * 0.22f
            fill.color = withAlpha(0xFFFFE24A.toInt(), (235 * life).toInt())
            canvas.drawRoundRect(
                RectF(left + inner, top + inner, left + cell - inner, top + cell - inner),
                6f * unit, 6f * unit, fill,
            )
        }
    }

    private fun drawEnemies(canvas: Canvas, game: MazeGame, now: Long, unit: Float) {
        for ((index, enemy) in game.enemies.withIndex()) {
            val cx = px(enemy.x)
            val cy = py(enemy.y)
            val r = cell * 0.36f
            val bob = sin(now / 220.0 + index).toFloat() * cell * 0.04f

            fill.color = 0x66000000
            canvas.drawOval(RectF(cx - r * 0.8f, cy + r * 0.6f, cx + r * 0.8f, cy + r), fill)
            fill.color = if (index % 2 == 0) 0xFFFF3B5C.toInt() else 0xFFB07CFF.toInt()
            canvas.drawCircle(cx, cy + bob, r, fill)
            // eyes, looking where it is going
            val lookX = enemy.dir.dx * r * 0.18f
            val lookY = enemy.dir.dy * r * 0.18f
            fill.color = Color.WHITE
            canvas.drawCircle(cx - r * 0.34f, cy + bob - r * 0.12f, r * 0.26f, fill)
            canvas.drawCircle(cx + r * 0.34f, cy + bob - r * 0.12f, r * 0.26f, fill)
            fill.color = 0xFF0B0B14.toInt()
            canvas.drawCircle(cx - r * 0.34f + lookX, cy + bob - r * 0.12f + lookY, r * 0.13f, fill)
            canvas.drawCircle(cx + r * 0.34f + lookX, cy + bob - r * 0.12f + lookY, r * 0.13f, fill)
        }
    }

    private fun drawPlayer(canvas: Canvas, game: MazeGame, now: Long, unit: Float) {
        val cx = px(game.playerX)
        val cy = py(game.playerY)
        val r = cell * 0.38f
        // Blink while the respawn grace period is running.
        if (game.isInvulnerable && (now / 120L) % 2L == 0L) return

        fill.color = 0x66000000
        canvas.drawOval(RectF(cx - r * 0.85f, cy + r * 0.62f, cx + r * 0.85f, cy + r * 1.05f), fill)

        // where the body is pointing: the whole control scheme, shown on screen
        val arrow = Path()
        val tipX = cx + game.facing.dx * r * 1.75f
        val tipY = cy + game.facing.dy * r * 1.75f
        val sideX = -game.facing.dy * r * 0.55f
        val sideY = game.facing.dx * r * 0.55f
        arrow.moveTo(tipX, tipY)
        arrow.lineTo(cx + game.facing.dx * r * 0.9f + sideX, cy + game.facing.dy * r * 0.9f + sideY)
        arrow.lineTo(cx + game.facing.dx * r * 0.9f - sideX, cy + game.facing.dy * r * 0.9f - sideY)
        arrow.close()
        fill.color = withAlpha(0xFF22E7FF.toInt(), if (game.walking > 0.1f) 235 else 120)
        canvas.drawPath(arrow, fill)

        // little bomber: body, helmet, eyes
        val step = if (game.walking > 0.1f) sin(now / 90.0).toFloat() * cell * 0.05f else 0f
        fill.color = 0xFF22E7FF.toInt()
        canvas.drawCircle(cx, cy + step, r, fill)
        fill.color = 0xFF0B2A33.toInt()
        canvas.drawArc(RectF(cx - r, cy + step - r, cx + r, cy + step + r), 180f, 180f, true, fill)
        fill.color = Color.WHITE
        canvas.drawCircle(cx - r * 0.3f, cy + step + r * 0.18f, r * 0.2f, fill)
        canvas.drawCircle(cx + r * 0.3f, cy + step + r * 0.18f, r * 0.2f, fill)
    }

    /** Top strip: score, level, lives and how hard the player is marching. */
    fun drawHud(canvas: Canvas, game: MazeGame, unit: Float, width: Int, walk: Float) {
        val margin = 54f * unit
        text.textAlign = Paint.Align.LEFT
        text.textSize = 82f * unit
        text.color = Color.WHITE
        canvas.drawText("${game.score}", margin, margin + 70f * unit, text)
        text.textSize = 32f * unit
        text.color = 0xAA22E7FF.toInt()
        canvas.drawText("BOMBITA · NIVEL ${game.level}", margin, margin + 112f * unit, text)

        text.textAlign = Paint.Align.RIGHT
        text.textSize = 32f * unit
        text.color = 0xAAFFFFFF.toInt()
        canvas.drawText("VIDAS", width - margin, margin + 32f * unit, text)
        for (i in 0 until 3) {
            fill.color = if (i < game.lives) 0xFFFF3B5C.toInt() else 0x33FFFFFF
            canvas.drawCircle(width - margin - i * 62f * unit - 20f * unit, margin + 82f * unit, 22f * unit, fill)
        }

        // marching meter: immediate feedback that the steps are being read
        val barW = 280f * unit
        val x0 = width - margin - barW
        val y0 = margin + 130f * unit
        fill.color = 0x33FFFFFF
        canvas.drawRoundRect(RectF(x0, y0, x0 + barW, y0 + 16f * unit), 8f * unit, 8f * unit, fill)
        fill.color = 0xFF7CFF4A.toInt()
        canvas.drawRoundRect(RectF(x0, y0, x0 + barW * walk.coerceIn(0f, 1f), y0 + 16f * unit), 8f * unit, 8f * unit, fill)
        text.textSize = 24f * unit
        text.color = 0x99FFFFFF.toInt()
        canvas.drawText("MARCHÁ EN EL LUGAR", width - margin, y0 + 48f * unit, text)
        text.textAlign = Paint.Align.CENTER
    }

    /** Cell centre in screen coordinates, for particles and popups. */
    fun cellCenter(x: Float, y: Float): FloatArray = floatArrayOf(px(x), py(y))

    fun cellSize(): Float = cell

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun sin(v: Double) = kotlin.math.sin(v)

    private fun abs(v: Float) = kotlin.math.abs(v)
}
