package dev.realassistant.ui

import dev.realassistant.runtime.TimelineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingInkCanvasTest {
    @Test fun hitTestHitsExactDropCenterAndDisplacedCrescentOfOlderDrop() {
        val older = MarblingOp(type = 0, x = 0f, y = 0f, param = 45f, b0 = 0f, b1 = 4f, b2 = 0.2f, itemIndex = 0)
        val newer = MarblingOp(type = 0, x = 0f, y = 0f, param = 30f, b0 = 1f, b1 = 5f, b2 = 0.5f, itemIndex = 1)
        // Reverse chronological order (newest first), matching buildMarblingOps.
        val ops = listOf(newer, older)

        // Center is covered by newer drop (index 1).
        assertEquals(1, hitTestInkDrop(0f, 0f, seed = 0f, ops = ops))

        // Older drop of radius 45 was pushed outward by newer drop of radius 30 to outer radius sqrt(45^2 + 30^2) ~= 54.
        // A point at (48, 0) lies OUTSIDE the undisplaced radius 45, yet visually inside the displaced crescent of drop 0!
        assertEquals(0, hitTestInkDrop(48f, 0f, seed = 0f, ops = ops, edgeSnapTolerance = 0f))
    }

    @Test fun hitTestFollowsFingerSwirlDisplacement() {
        val drop = MarblingOp(type = 0, x = 0f, y = 0f, param = 24f, b0 = 2f, b1 = 3.8f, b2 = 0.1f, itemIndex = 3)
        // Finger drag pulls ink rightward (+40 on x).
        val finger = MarblingOp(type = 2, x = 20f, y = 0f, param = 45f, b0 = 40f, b1 = 0f)
        val ops = listOf(finger, drop)

        // Tapping the dragged ink streak at x = 38 hits drop 3 even though undisplaced radius is 24.
        assertEquals(3, hitTestInkDrop(38f, 0f, seed = 0f, ops = ops, edgeSnapTolerance = 0f))
    }

    @Test fun hitTestReturnsMinusOneFarAwayFromAllDrops() {
        val items = listOf(
            TimelineItem.UserSpeech(id = "u1", text = "Hello"),
            TimelineItem.AssistantSpeech(id = "a1", text = "Hi there"),
        )
        val ops = buildMarblingOps(seed = 0.42f, items = items)
        assertTrue(ops.any { it.itemIndex == 0 })
        assertTrue(ops.any { it.itemIndex == 1 })
        assertEquals(-1, hitTestInkDrop(900f, 900f, seed = 0.42f, ops = ops))
    }
}
