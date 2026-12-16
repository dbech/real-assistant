package dev.realassistant.runtime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

enum class ToolCallStatus { RUNNING, SUCCEEDED, FAILED, CANCELLED }

sealed interface TimelineItem {
    val id: String
    val timestampMs: Long

    data class UserSpeech(
        override val id: String = UUID.randomUUID().toString(),
        override val timestampMs: Long = System.currentTimeMillis(),
        val text: String,
    ) : TimelineItem

    data class AssistantSpeech(
        override val id: String = UUID.randomUUID().toString(),
        override val timestampMs: Long = System.currentTimeMillis(),
        val text: String,
        val interrupted: Boolean = false,
    ) : TimelineItem

    data class ToolExecution(
        override val id: String = UUID.randomUUID().toString(),
        override val timestampMs: Long = System.currentTimeMillis(),
        val callId: String,
        val name: String,
        val title: String,
        val isWrite: Boolean,
        val modelArgsJson: String = "{}",
        val appAddedArgsJson: String = "{}",
        val status: ToolCallStatus = ToolCallStatus.RUNNING,
        val durationMs: Long = 0L,
        val resultJson: String? = null,
        val errorMessage: String? = null,
    ) : TimelineItem {
        val sentMessage: String?
            get() {
                if (!isWrite) return null
                return runCatching {
                    val obj = JSONObject(modelArgsJson)
                    obj.optString("message").ifBlank { obj.optString("reason") }.ifBlank { null }
                }.getOrNull()
            }
    }

    data class Interruption(
        override val id: String = UUID.randomUUID().toString(),
        override val timestampMs: Long = System.currentTimeMillis(),
        val elapsedSec: Int = 0,
    ) : TimelineItem
}

data class ConversationRecord(
    val id: String = UUID.randomUUID().toString(),
    val startedAtMs: Long = System.currentTimeMillis(),
    val durationSec: Int = 0,
    val title: String,
    val modelLabel: String = "",
    val seed: Float = ((startedAtMs % 997L).toFloat() / 997f) * 3.0f + 0.17f,
    val items: List<TimelineItem> = emptyList(),
) {
    val readCount: Int get() = items.count { it is TimelineItem.ToolExecution && !it.isWrite && it.status != ToolCallStatus.FAILED }
    val writeCount: Int get() = items.count { it is TimelineItem.ToolExecution && it.isWrite && it.status != ToolCallStatus.FAILED }
    val errorCount: Int get() = items.count { it is TimelineItem.ToolExecution && it.status == ToolCallStatus.FAILED }

    fun snippet(): String {
        val write = items.filterIsInstance<TimelineItem.ToolExecution>().lastOrNull { it.isWrite }
        if (write != null) {
            val msg = write.sentMessage
            return if (msg != null) "${write.title}: “${msg.take(72)}”" else write.title
        }
        val assistant = items.filterIsInstance<TimelineItem.AssistantSpeech>().lastOrNull { it.text.isNotBlank() }
        if (assistant != null) return assistant.text.trim().take(96)
        val user = items.filterIsInstance<TimelineItem.UserSpeech>().firstOrNull { it.text.isNotBlank() }
        if (user != null) return user.text.trim().take(96)
        return "Voice session"
    }
}

object ToolPresentation {
    private val writeTools = setOf(
        "t3_thread_launch",
        "t3_thread_send",
        "t3_thread_interrupt",
        "t3_thread_organize",
        "t3_thread_update",
        "t3_thread_configure",
        "t3_thread_transfer",
        "t3_project_create",
        "t3_project_update",
        "t3_project_delete",
        "t3_project_clone",
        "device_app_launch",
        "device_timer_set",
        "device_alarm_set",
        "device_media_control",
        "device_navigate",
        "device_screen_act",
        "device_screen_global",
    )

    fun isWriteTool(name: String): Boolean = name in writeTools

    fun friendlyTitle(name: String, args: JSONObject, status: ToolCallStatus): String {
        val failed = status == ToolCallStatus.FAILED
        val running = status == ToolCallStatus.RUNNING
        val query = args.optString("query").trim()
        val title = args.optString("title").trim()
        val action = args.optString("action").trim()
        val destination = args.optString("destination").trim()
        return when (name) {
            "t3_environment_links", "t3_machine_list" -> when {
                failed -> "Couldn’t check linked environments"
                running -> "Checking linked environments"
                else -> "Checked linked environments"
            }
            "t3_environment_read" -> when {
                failed -> "Couldn’t check environment health"
                running -> "Checking environment health"
                else -> "Checked environment health"
            }
            "t3_project_list" -> when {
                failed -> "Couldn’t list projects"
                running -> "Listing projects"
                else -> "Listed projects"
            }
            "t3_project_read" -> when {
                failed -> "Couldn’t read project"
                running -> "Reading project"
                else -> "Read project details"
            }
            "t3_project_create" -> when {
                failed -> "Couldn’t create project"
                running -> "Creating project"
                else -> "Created project"
            }
            "t3_project_update" -> when {
                failed -> "Couldn’t update project"
                running -> "Updating project"
                else -> "Updated project"
            }
            "t3_project_delete" -> when {
                failed -> "Couldn’t delete project"
                running -> "Deleting project"
                else -> "Deleted project"
            }
            "t3_project_clone" -> when {
                failed -> "Couldn’t clone repository"
                running -> "Cloning repository"
                else -> "Cloned repository"
            }
            "t3_thread_list" -> {
                val allEnvs = args.optString("environmentId").isBlank() && args.optString("projectId").isBlank()
                val scopeLabel = if (allEnvs) " across all environments" else ""
                when {
                    failed -> "Couldn’t list threads"
                    running -> "Listing threads$scopeLabel"
                    else -> "Listed threads$scopeLabel"
                }
            }
            "t3_thread_search" -> {
                val allEnvs = args.optString("environmentId").isBlank() && args.optString("projectId").isBlank()
                val scopeLabel = if (allEnvs) " all environments" else ""
                when {
                    failed -> "Search failed"
                    running -> if (query.isNotEmpty()) "Searching$scopeLabel for “$query”" else "Searching$scopeLabel"
                    else -> if (query.isNotEmpty()) "Searched$scopeLabel for “$query”" else "Searched$scopeLabel"
                }
            }
            "t3_thread_read" -> when {
                failed -> "Couldn’t read thread"
                running -> "Reading thread"
                else -> "Read thread"
            }
            "t3_thread_launch" -> when {
                failed -> "Couldn’t start thread"
                running -> if (title.isNotEmpty()) "Starting “$title”" else "Starting new thread"
                else -> if (title.isNotEmpty()) "Started “$title”" else "Started new thread"
            }
            "t3_thread_send" -> when {
                failed -> "Couldn’t send message"
                running -> "Sending message"
                else -> "Sent message"
            }
            "t3_thread_wait" -> when {
                failed -> "Wait timed out"
                running -> "Waiting for thread"
                else -> "Finished waiting"
            }
            "t3_thread_interrupt" -> when {
                failed -> "Couldn’t stop thread"
                running -> "Stopping thread"
                else -> "Stopped thread"
            }
            "t3_thread_organize" -> when {
                failed -> "Couldn’t organize thread"
                running -> "Organizing thread"
                else -> "Organized thread"
            }
            "t3_thread_update" -> when {
                failed -> "Couldn’t update thread"
                running -> "Updating thread"
                else -> "Updated thread"
            }
            "t3_thread_configure" -> when {
                failed -> "Couldn’t configure thread"
                running -> "Configuring thread"
                else -> "Configured thread"
            }
            "t3_thread_transfer" -> when {
                failed -> "Couldn’t transfer thread"
                running -> "Transferring thread"
                else -> "Transferred thread"
            }
            "orchestrator_capabilities" -> when {
                failed -> "Couldn’t list providers"
                running -> "Checking available providers"
                else -> "Checked available providers"
            }
            "device_app_list" -> when {
                failed -> "Couldn’t list apps"
                running -> if (query.isNotEmpty()) "Finding app “$query”" else "Listing installed apps"
                else -> if (query.isNotEmpty()) "Searched apps for “$query”" else "Listed installed apps"
            }
            "device_app_launch" -> when {
                failed -> "Couldn’t open app"
                running -> "Opening app"
                else -> "Opened app"
            }
            "device_timer_set" -> when {
                failed -> "Couldn’t set timer"
                running -> "Setting timer"
                else -> "Set timer"
            }
            "device_alarm_set" -> when {
                failed -> "Couldn’t set alarm"
                running -> "Setting alarm"
                else -> "Set alarm"
            }
            "device_media_control" -> when {
                failed -> "Media control failed"
                running -> "Controlling media"
                else -> if (action.isNotEmpty()) "Media: $action" else "Controlled media"
            }
            "device_navigate" -> when {
                failed -> "Couldn’t start navigation"
                running -> if (destination.isNotEmpty()) "Navigating to $destination" else "Opening navigation"
                else -> if (destination.isNotEmpty()) "Started navigation to $destination" else "Opened navigation"
            }
            "device_screen_read" -> when {
                failed -> "Couldn’t read screen"
                running -> "Reading screen"
                else -> "Read screen controls"
            }
            "device_screen_act" -> when {
                failed -> "Screen action failed"
                running -> if (action.isNotEmpty()) "Screen: $action" else "Interacting with app"
                else -> if (action.isNotEmpty()) "Performed $action" else "Interacted with app"
            }
            "device_screen_global" -> when {
                failed -> "Navigation action failed"
                running -> if (action.isNotEmpty()) "Pressing $action" else "Navigating Android"
                else -> if (action.isNotEmpty()) "Pressed $action" else "Navigated Android"
            }
            else -> if (running) "Running $name" else name
        }
    }

    fun deriveConversationTitle(items: List<TimelineItem>): String {
        val search = items.filterIsInstance<TimelineItem.ToolExecution>()
            .firstOrNull { it.name == "t3_thread_search" || it.name == "t3_thread_launch" }
        if (search != null) {
            val fromArgs = runCatching {
                val obj = JSONObject(search.modelArgsJson)
                obj.optString("title").ifBlank { obj.optString("query") }.trim()
            }.getOrNull()
            if (!fromArgs.isNullOrBlank()) return fromArgs.take(64)
        }
        val firstUser = items.filterIsInstance<TimelineItem.UserSpeech>()
            .firstOrNull { it.text.isNotBlank() }?.text?.trim()
        if (!firstUser.isNullOrBlank()) return firstUser.take(64)
        val firstTool = items.filterIsInstance<TimelineItem.ToolExecution>().firstOrNull()
        if (firstTool != null) return firstTool.title.take(64)
        return "Voice session"
    }
}

object HistoryCodec {
    private const val DAY_MS = 86_400_000L
    private const val MAX_STORED_CONVERSATIONS = 200

    fun encodeList(records: List<ConversationRecord>): JSONObject =
        JSONObject().put("version", 1).put("conversations", JSONArray().apply {
            for (r in records) put(encodeRecord(r))
        })

    fun decodeList(json: JSONObject): List<ConversationRecord> {
        val arr = json.optJSONArray("conversations") ?: return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                runCatching { decodeRecord(obj) }.getOrNull()?.let(::add)
            }
        }
    }

    fun prune(
        records: List<ConversationRecord>,
        retentionDays: Int?,
        nowMs: Long = System.currentTimeMillis(),
    ): List<ConversationRecord> {
        val cutoff = retentionDays?.takeIf { it > 0 }?.let { nowMs - it * DAY_MS }
        return records
            .filter { cutoff == null || it.startedAtMs >= cutoff }
            .sortedByDescending { it.startedAtMs }
            .take(MAX_STORED_CONVERSATIONS)
    }

    fun search(records: List<ConversationRecord>, query: String): List<ConversationRecord> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return records
        return records.filter { rec ->
            rec.title.lowercase().contains(q) ||
                rec.modelLabel.lowercase().contains(q) ||
                rec.items.any { item ->
                    when (item) {
                        is TimelineItem.UserSpeech -> item.text.lowercase().contains(q)
                        is TimelineItem.AssistantSpeech -> item.text.lowercase().contains(q)
                        is TimelineItem.ToolExecution -> item.name.lowercase().contains(q) ||
                            item.title.lowercase().contains(q) ||
                            item.modelArgsJson.lowercase().contains(q) ||
                            (item.resultJson?.lowercase()?.contains(q) == true) ||
                            (item.errorMessage?.lowercase()?.contains(q) == true)
                        is TimelineItem.Interruption -> "interrupted cut in".contains(q)
                    }
                }
        }
    }

    private fun encodeRecord(r: ConversationRecord): JSONObject = JSONObject()
        .put("id", r.id)
        .put("startedAtMs", r.startedAtMs)
        .put("durationSec", r.durationSec)
        .put("title", r.title)
        .put("modelLabel", r.modelLabel)
        .put("seed", r.seed.toDouble())
        .put("items", JSONArray().apply {
            for (item in r.items) put(encodeItem(item))
        })

    private fun decodeRecord(obj: JSONObject): ConversationRecord {
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val items = buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                decodeItem(it)?.let(::add)
            }
        }
        return ConversationRecord(
            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
            startedAtMs = obj.optLong("startedAtMs", 0L),
            durationSec = obj.optInt("durationSec", 0).coerceAtLeast(0),
            title = obj.optString("title").ifBlank { "Voice session" },
            modelLabel = obj.optString("modelLabel"),
            seed = obj.optDouble("seed", 0.5).toFloat(),
            items = items,
        )
    }

    private fun encodeItem(item: TimelineItem): JSONObject = when (item) {
        is TimelineItem.UserSpeech -> JSONObject()
            .put("type", "user")
            .put("id", item.id)
            .put("ts", item.timestampMs)
            .put("text", item.text)
        is TimelineItem.AssistantSpeech -> JSONObject()
            .put("type", "assistant")
            .put("id", item.id)
            .put("ts", item.timestampMs)
            .put("text", item.text)
            .put("interrupted", item.interrupted)
        is TimelineItem.ToolExecution -> JSONObject()
            .put("type", "tool")
            .put("id", item.id)
            .put("ts", item.timestampMs)
            .put("callId", item.callId)
            .put("name", item.name)
            .put("title", item.title)
            .put("isWrite", item.isWrite)
            .put("modelArgsJson", item.modelArgsJson)
            .put("appAddedArgsJson", item.appAddedArgsJson)
            .put("status", item.status.name)
            .put("durationMs", item.durationMs)
            .put("resultJson", item.resultJson ?: JSONObject.NULL)
            .put("errorMessage", item.errorMessage ?: JSONObject.NULL)
        is TimelineItem.Interruption -> JSONObject()
            .put("type", "cut")
            .put("id", item.id)
            .put("ts", item.timestampMs)
            .put("elapsedSec", item.elapsedSec)
    }

    private fun decodeItem(obj: JSONObject): TimelineItem? {
        val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
        val ts = obj.optLong("ts", 0L)
        return when (obj.optString("type")) {
            "user" -> TimelineItem.UserSpeech(id, ts, obj.optString("text"))
            "assistant" -> TimelineItem.AssistantSpeech(id, ts, obj.optString("text"), obj.optBoolean("interrupted"))
            "tool" -> TimelineItem.ToolExecution(
                id = id,
                timestampMs = ts,
                callId = obj.optString("callId"),
                name = obj.optString("name"),
                title = obj.optString("title"),
                isWrite = obj.optBoolean("isWrite"),
                modelArgsJson = obj.optString("modelArgsJson", "{}"),
                appAddedArgsJson = obj.optString("appAddedArgsJson", "{}"),
                status = runCatching { ToolCallStatus.valueOf(obj.optString("status")) }
                    .getOrDefault(ToolCallStatus.SUCCEEDED),
                durationMs = obj.optLong("durationMs", 0L),
                resultJson = if (obj.isNull("resultJson")) null else obj.optString("resultJson"),
                errorMessage = if (obj.isNull("errorMessage")) null else obj.optString("errorMessage"),
            )
            "cut" -> TimelineItem.Interruption(id, ts, obj.optInt("elapsedSec", 0))
            else -> null
        }
    }
}

/**
 * Encrypted on-device conversation store. Stores transcripts, tool arguments/results,
 * interruptions, and visual marbling seeds only — never audio.
 */
class HistoryStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "history.enc")

    private fun key(): SecretKey = synchronized(HistoryStore::class.java) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey("assistant_history", null) as? SecretKey
            ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                        "assistant_history",
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build(),
                )
                generateKey()
            }
    }

    fun list(retentionDays: Int? = null, nowMs: Long = System.currentTimeMillis()): List<ConversationRecord> =
        synchronized(HistoryStore::class.java) {
            val loaded = runCatching { readLocked() }.getOrElse { return@synchronized emptyList() }
            val pruned = HistoryCodec.prune(loaded, retentionDays, nowMs)
            if (pruned.size != loaded.size) runCatching { writeLocked(pruned) }
            pruned
        }

    fun save(
        record: ConversationRecord,
        retentionDays: Int? = 90,
        nowMs: Long = System.currentTimeMillis(),
    ): List<ConversationRecord> = synchronized(HistoryStore::class.java) {
        // Propagate read errors instead of silently replacing an unreadable store with a 1-item list.
        val existing = readLocked().filterNot { it.id == record.id }
        val next = HistoryCodec.prune(listOf(record) + existing, retentionDays, nowMs)
        writeLocked(next)
        next
    }

    fun delete(id: String): List<ConversationRecord> = synchronized(HistoryStore::class.java) {
        val next = readLocked().filterNot { it.id == id }
        writeLocked(next)
        next
    }

    fun clear() = synchronized(HistoryStore::class.java) {
        if (file.exists()) file.delete()
    }

    private fun readLocked(): List<ConversationRecord> {
        if (!file.isFile) return emptyList()
        val bytes = file.readBytes()
        check(bytes.size > 12) { "Corrupted encrypted history store." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        val plain = String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        return HistoryCodec.decodeList(JSONObject(plain))
    }

    private fun writeLocked(records: List<ConversationRecord>) {
        val payload = HistoryCodec.encodeList(records).toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val encrypted = cipher.iv + cipher.doFinal(payload)
        val tmp = File(file.parentFile, "history.enc.tmp")
        tmp.outputStream().use { out ->
            out.write(encrypted)
            out.fd.sync()
        }
        check(tmp.renameTo(file)) { "Could not atomically update encrypted history." }
    }
}
