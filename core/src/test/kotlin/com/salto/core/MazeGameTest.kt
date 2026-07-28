package com.salto.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MazeGameTest {

    /** A room with no soft blocks and no enemies: room to assert one thing at a time. */
    private fun emptyRoom(): MazeGame {
        val game = MazeGame(MazeConfig(softChance = 0f, enemiesAtLevel1 = 0), seed = 3L)
        game.start(0L)
        return game
    }

    private fun run(game: MazeGame, fromMs: Long, toMs: Long, stepMs: Long = 16L): List<MazeEvent> {
        val events = ArrayList<MazeEvent>()
        var t = fromMs
        while (t <= toMs) {
            events += game.tick(t)
            t += stepMs
        }
        return events
    }

    @Test
    fun `marching walks the player and a wall stops them`() {
        val game = emptyRoom()
        game.setWalking(1f)
        run(game, 0L, 3_000L)
        assertEquals(Dir.RIGHT, game.facing)
        assertTrue(game.playerX > 2f, "the player should have walked, x=${game.playerX}")
        assertTrue(game.playerX < game.cfg.width - 1f, "the wall should have stopped them")
        assertEquals(1, game.cellY(), "walking right must not drift off the row")
    }

    @Test
    fun `turning the body turns the character`() {
        val game = emptyRoom()
        assertEquals(Dir.RIGHT, game.facing)
        game.submit(PlayerAction.TURN_RIGHT, 0L)
        assertEquals(Dir.DOWN, game.facing)
        game.submit(PlayerAction.TURN_RIGHT, 0L)
        assertEquals(Dir.LEFT, game.facing)
        game.submit(PlayerAction.TURN_LEFT, 0L)
        assertEquals(Dir.DOWN, game.facing)
        game.submit(PlayerAction.TURN_LEFT, 0L)
        assertEquals(Dir.RIGHT, game.facing)
    }

    @Test
    fun `a punch drops a bomb that goes off in a cross`() {
        val game = MazeGame(MazeConfig(softChance = 0f, enemiesAtLevel1 = 0), seed = 5L)
        game.start(0L)
        game.submit(PlayerAction.PUNCH_RIGHT, 0L)
        game.tick(0L)
        assertEquals(1, game.bombs.size, "the punch should have dropped a bomb")

        val events = run(game, 16L, game.cfg.fuseMs + 100L)
        val blast = events.filterIsInstance<MazeEvent.Exploded>().firstOrNull()
        assertNotNull(blast, "the bomb never went off")
        assertEquals(1, blast.x)
        assertEquals(1, blast.y)
        // From (1,1): the flame runs right and down, and is stopped by the border wall up and left.
        val cells = blast.cells.map { it % game.cfg.width to it / game.cfg.width }.toSet()
        assertTrue(1 to 1 in cells)
        assertTrue(2 to 1 in cells, "should burn to the right")
        assertTrue(1 to 2 in cells, "should burn downwards")
        assertTrue(0 to 1 !in cells, "the border wall must stop it")
    }

    @Test
    fun `hard pillars stop the flame`() {
        val game = MazeGame(MazeConfig(softChance = 0f, bombRange = 4, enemiesAtLevel1 = 0), seed = 5L)
        game.start(0L)
        // Standing at (1,1), the pillar at (2,2) is not in line; the one blocking a long right
        // run is the border. Walk to (3,1) so the pillar at (4,2) is irrelevant and check reach.
        game.setWalking(1f)
        run(game, 0L, 800L)
        game.setWalking(0f)
        game.submit(PlayerAction.PUNCH_LEFT, 900L)
        val events = run(game, 900L, 900L + game.cfg.fuseMs + 100L)
        val blast = events.filterIsInstance<MazeEvent.Exploded>().first()
        val cells = blast.cells.map { it % game.cfg.width to it / game.cfg.width }.toSet()
        assertTrue(cells.all { (x, y) -> game.tileAt(x, y) != Tile.HARD }, "no flame inside a wall")
    }

    @Test
    fun `soft blocks break and score`() {
        val game = MazeGame(MazeConfig(softChance = 1f, enemiesAtLevel1 = 0), seed = 11L)
        game.start(0L)
        game.submit(PlayerAction.PUNCH_LEFT, 0L)
        val events = run(game, 0L, game.cfg.fuseMs + 100L)
        val broken = events.filterIsInstance<MazeEvent.BlockBroken>()
        assertTrue(broken.isNotEmpty(), "a wall of soft blocks should break")
        assertTrue(game.score >= game.cfg.pointsBlock * broken.size)
        for (block in broken) assertEquals(Tile.EMPTY, game.tileAt(block.x, block.y))
    }

    @Test
    fun `one bomb sets off another`() {
        val game = MazeGame(MazeConfig(softChance = 0f, enemiesAtLevel1 = 0), seed = 5L)
        game.start(0L)
        game.submit(PlayerAction.PUNCH_LEFT, 0L)
        game.tick(0L)
        // Walk two cells and drop the second bomb inside the first one's reach.
        game.setWalking(1f)
        run(game, 16L, 700L)
        game.setWalking(0f)
        game.submit(PlayerAction.PUNCH_LEFT, 720L)
        game.tick(720L)
        assertEquals(2, game.bombs.size)

        val events = run(game, 736L, game.cfg.fuseMs + 200L)
        assertEquals(2, events.filterIsInstance<MazeEvent.Exploded>().size, "the chain should take both")
        assertTrue(game.bombs.isEmpty())
    }

    @Test
    fun `an enemy caught in the fire dies and scores`() {
        // Short fuse: over a full two-second one the enemy would have wandered out of reach.
        val game = MazeGame(MazeConfig(softChance = 0f, enemiesAtLevel1 = 0, fuseMs = 150L), seed = 5L)
        game.start(0L)
        game.enemies.add(Enemy(2.5f, 1.5f, Dir.RIGHT))
        val before = game.score
        game.submit(PlayerAction.PUNCH_LEFT, 0L)
        val events = run(game, 0L, game.cfg.fuseMs + 200L)
        assertTrue(events.any { it is MazeEvent.EnemyKilled }, "the enemy should have burned")
        assertTrue(game.score > before)
    }

    @Test
    fun `being caught costs a life and ends the game at zero`() {
        val game = MazeGame(
            MazeConfig(softChance = 0f, invulnerableMs = 0L, lives = 1, enemiesAtLevel1 = 0),
            seed = 5L,
        )
        game.start(0L)
        game.enemies.add(Enemy(1.6f, 1.5f, Dir.LEFT))
        val events = run(game, 10L, 400L)
        assertTrue(events.any { it is MazeEvent.Hurt }, "walking into an enemy should hurt")
        val over = events.filterIsInstance<MazeEvent.Over>().firstOrNull()
        assertNotNull(over, "with one life that should end the game")
        assertEquals(GamePhase.OVER, game.phase)
    }

    @Test
    fun `clearing the enemies advances the level`() {
        val game = MazeGame(MazeConfig(softChance = 0f), seed = 5L)
        game.start(0L)
        game.enemies.clear()
        val events = game.tick(16L)
        assertTrue(events.any { it is MazeEvent.LevelCleared })
        assertEquals(2, game.level)
        assertTrue(game.enemies.size >= 2, "the next level should be busier")
        assertTrue(game.score >= game.cfg.pointsLevel)
    }

    @Test
    fun `the player never spawns boxed in`() {
        repeat(30) { seed ->
            val game = MazeGame(MazeConfig(softChance = 0.95f), seed = seed.toLong())
            game.start(0L)
            assertTrue(game.walkable(1, 1), "spawn must be clear (seed $seed)")
            assertTrue(
                game.walkable(2, 1) || game.walkable(1, 2),
                "there must be a way out of the corner (seed $seed)",
            )
        }
    }
}
