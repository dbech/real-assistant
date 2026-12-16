package dev.realassistant.runtime

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HistoryTest {
    @Test fun historyRoundTripsToolsInterruptionsAndRetentionPruning() {
        val now = 1_800_000_000_000L
        val dayMs = 86_400_000L
        val recent = ConversationRecord(
            id = "c-recent",
            startedAtMs = now - 2 * dayMs,
            durationSec = 42,
            title = "Sample Project M3",
            modelLabel = "gemini-4-live",
            seed = 1.25f,
            items = listOf(
                TimelineItem.UserSpeech(id = "u1", timestampMs = now - 2 * dayMs, text = "Check Sample Project M3"),
                TimelineItem.ToolExecution(
                    id = "t1",
                    timestampMs = now - 2 * dayMs + 500,
                    callId = "call-1",
                    name = "t3_thread_send",
                    title = "Sent message",
                    isWrite = true,
                    modelArgsJson = """{"machine":"host1","threadId":"thr-1","message":"Run tests first."}""",
                    appAddedArgsJson = """{"clientRequestId":"req-123"}""",
                    status = ToolCallStatus.SUCCEEDED,
                    durationMs = 640,
                    resultJson = """{"runId":"run-9"}""",
                ),
                TimelineItem.AssistantSpeech(id = "a1", timestampMs = now - 2 * dayMs + 1500, text = "Sent that.", interrupted = true),
                TimelineItem.Interruption(id = "i1", timestampMs = now - 2 * dayMs + 2000, elapsedSec = 12),
            ),
        )
        val old = ConversationRecord(
            id = "c-old",
            startedAtMs = now - 45 * dayMs,
            durationSec = 18,
            title = "Roast chicken",
            items = listOf(TimelineItem.UserSpeech(id = "u2", timestampMs = now - 45 * dayMs, text = "Rest time?")),
        )

        val encoded = HistoryCodec.encodeList(listOf(recent, old))
        val decoded = HistoryCodec.decodeList(encoded)
        assertEquals(2, decoded.size)
        assertEquals(recent, decoded[0])
        assertEquals("Run tests first.", (decoded[0].items[1] as TimelineItem.ToolExecution).sentMessage)
        assertEquals(1, decoded[0].writeCount)
        assertEquals(0, decoded[0].readCount)

        // 30-day retention prunes the 45-day-old session; null keeps both.
        assertEquals(listOf("c-recent"), HistoryCodec.prune(decoded, retentionDays = 30, nowMs = now).map { it.id })
        assertEquals(listOf("c-recent", "c-old"), HistoryCodec.prune(decoded, retentionDays = null, nowMs = now).map { it.id })

        // Search matches speech, tool names, arguments, and results.
        assertEquals(listOf("c-recent"), HistoryCodec.search(decoded, "t3_thread_send").map { it.id })
        assertEquals(listOf("c-recent"), HistoryCodec.search(decoded, "run-9").map { it.id })
        assertEquals(listOf("c-old"), HistoryCodec.search(decoded, "rest time").map { it.id })
    }

    @Test fun settingsPersistsThemeModeAndHistoryPreferences() {
        val cfg = Settings(
            geminiKey = "k",
            themeMode = ThemeMode.DARK,
            saveHistory = false,
            historyRetentionDays = null,
        )
        val decoded = Settings.decode(cfg.encode())
        assertEquals(ThemeMode.DARK, decoded.themeMode)
        assertFalse(decoded.saveHistory)
        assertNull(decoded.historyRetentionDays)

        val legacy = JSONObject().put("geminiKey", "k")
        val migrated = Settings.decode(legacy)
        assertEquals(ThemeMode.SYSTEM, migrated.themeMode)
        assertTrue(migrated.saveHistory)
        assertEquals(90, migrated.historyRetentionDays)
    }
}
