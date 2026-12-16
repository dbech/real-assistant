package dev.realassistant.mcp

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

data class Tool(val name: String, val description: String, val schema: JSONObject)

/**
 * 1-to-1 MCP tool pass-through. Every tool and parameter advertised by T3 Code's MCP server
 * is exposed verbatim without stripping fields or hiding operations.
 */
internal object VoiceTools {
    fun discover(entry: JSONObject): Tool? {
        val name = entry.optString("name").trim()
        if (name.isBlank()) return null
        val rawSchema = entry.optJSONObject("inputSchema") ?: JSONObject()
        val schema = JSONObject(rawSchema.toString())
        if (!schema.has("type")) schema.put("type", "object")
        if (!schema.has("properties")) schema.put("properties", JSONObject())
        val description = entry.optString("description").trim().ifBlank { name }
        return Tool(name, description, schema)
    }

    fun arguments(tool: Tool, input: JSONObject): JSONObject {
        val properties = tool.schema.optJSONObject("properties") ?: JSONObject()
        val args = JSONObject()
        for (key in input.keys()) {
            if (input.isNull(key)) continue
            args.put(key, input.get(key))
        }
        fun default(key: String, value: Any) {
            if (properties.has(key) && !args.has(key)) args.put(key, value)
        }
        when (tool.name) {
            "t3_thread_list" -> {
                if (!args.has("projectId")) default("allProjects", true)
                default("limit", 10)
            }
            "t3_thread_read" -> {
                default("limit", 6)
                default("runLimit", 3)
                default("maxCharsPerItem", 2000)
            }
        }
        return args
    }

    fun result(raw: JSONObject): JSONObject {
        val text = raw.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        if (raw.optBoolean("isError")) {
            val message = runCatching { JSONObject(text).getString("message") }.getOrNull()
            return JSONObject().put("isError", true).put(
                "message",
                message ?: text.ifBlank { "T3 rejected the request." },
            )
        }
        return raw.optJSONObject("structuredContent") ?: JSONObject().put("text", text)
    }

    fun readCache(file: File?, hostKeys: Collection<String>): List<Tool> {
        if (file == null || !file.isFile || hostKeys.isEmpty()) return emptyList()
        return runCatching {
            val raw = file.readText().trim()
            if (raw.isEmpty()) return emptyList()
            val byName = LinkedHashMap<String, Tool>()
            var anyHostUncached = false
            if (raw.startsWith("{")) {
                val root = JSONObject(raw)
                val hostsObj = root.optJSONObject("hosts") ?: JSONObject()
                for (key in hostKeys) {
                    val arr = hostsObj.optJSONArray(key)
                    if (arr == null) {
                        anyHostUncached = true
                        continue
                    }
                    parseToolsArray(arr).forEach { byName.putIfAbsent(it.name, it) }
                }
            } else {
                // Legacy flat-array cache format: treat as single-host cache and merge defaults if >1 host.
                parseToolsArray(JSONArray(raw)).forEach { byName.putIfAbsent(it.name, it) }
                if (hostKeys.size > 1) anyHostUncached = true
            }
            if (byName.isEmpty()) return emptyList()
            if (anyHostUncached) {
                defaultT3Tools().forEach { byName.putIfAbsent(it.name, it) }
            }
            byName.values.toList()
        }.getOrDefault(emptyList())
    }

    fun writeCache(file: File?, hostKey: String, tools: List<Tool>) {
        if (file == null || hostKey.isBlank() || tools.isEmpty()) return
        synchronized(this) {
            runCatching {
                val hostsObj = if (file.isFile) {
                    val existing = file.readText().trim()
                    if (existing.startsWith("{")) {
                        runCatching { JSONObject(existing).optJSONObject("hosts") }.getOrNull() ?: JSONObject()
                    } else {
                        JSONObject()
                    }
                } else {
                    JSONObject()
                }
                val arr = JSONArray()
                for (t in tools) {
                    arr.put(
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("schema", t.schema),
                    )
                }
                hostsObj.put(hostKey, arr)
                val payload = JSONObject().put("version", 2).put("hosts", hostsObj).toString()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(payload)
                if (!tmp.renameTo(file)) {
                    file.writeText(payload)
                    tmp.delete()
                }
            }
        }
    }

    private fun parseToolsArray(arr: JSONArray): List<Tool> = buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim()
            val desc = obj.optString("description").trim()
            val schema = obj.optJSONObject("schema") ?: continue
            if (name.isNotBlank()) add(Tool(name, desc.ifBlank { name }, schema))
        }
    }

    /**
     * Exact 1-to-1 baseline matching T3 Code's live MCP catalogue so voice sessions never have to
     * contact T3 on startup. Replaced automatically by each host's cached live tools/list once used.
     */
    fun defaultT3Tools(): List<Tool> = listOf(
        t3Tool(
            "t3_environment_links",
            "List linked environments (your other machines) and whether each answers now. Pass an environmentId to target a specific machine.",
            obj(),
        ),
        t3Tool(
            "t3_environment_read",
            "Read a T3 server's identity, preferences, and current machine load (CPU, memory, disk). Omit environmentId for the default host.",
            obj("environmentId" to str()),
        ),
        t3Tool(
            "t3_project_list",
            "List projects on T3 Code.",
            obj("environmentId" to str(), "cursor" to int(), "limit" to int()),
        ),
        t3Tool(
            "t3_project_read",
            "Read one project's workspace and saved scripts.",
            obj("environmentId" to str(), "projectId" to str()),
            required = listOf("projectId"),
        ),
        t3Tool(
            "t3_thread_list",
            "List threads newest first with live status (status, waitingForInput, settled, snoozed, updatedAt). Omit environmentId to list across all connected and linked environments in parallel.",
            obj(
                "environmentId" to str(),
                "projectId" to str(),
                "allProjects" to bool(),
                "statuses" to strArray(
                    "idle", "preparing", "queued", "starting", "running",
                    "waiting", "completed", "interrupted", "failed", "cancelled", "rolled_back",
                ),
                "titleContains" to str(),
                "settled" to bool(),
                "snoozed" to bool(),
                "includeSubagents" to bool(),
                "cursor" to int(),
                "limit" to int(),
            ),
        ),
        t3Tool(
            "t3_thread_search",
            "Search threads by title, branch, PR, project, and message text, returning matches with live thread status. Omit environmentId to search across all connected and linked environments in parallel.",
            obj(
                "environmentId" to str(),
                "query" to str(),
                "projectId" to str(),
                "limit" to int(),
            ),
            required = listOf("query"),
        ),
        t3Tool(
            "t3_thread_read",
            "Read a thread's status, recent runs, and messages or activity items.",
            obj(
                "environmentId" to str(),
                "threadId" to str(),
                "view" to strEnum("messages", "activity"),
                "itemId" to str(),
                "textOffset" to int(),
                "afterPosition" to int(),
                "beforePosition" to int(),
                "limit" to int(),
                "runLimit" to int(),
                "maxCharsPerItem" to int(),
            ),
            required = listOf("threadId"),
        ),
        t3Tool(
            "t3_thread_launch",
            "Create a top-level thread in a project or scratch workspace and optionally start a turn with message.",
            obj(
                "environmentId" to str(),
                "projectId" to str(),
                "scratch" to bool(),
                "title" to str(),
                "generateTitle" to bool(),
                "message" to str(),
                "branch" to str(),
                "workspaceStrategy" to strEnum("shared", "worktree"),
                "runtimeMode" to strEnum("approval-required", "auto-accept-edits", "auto", "full-access"),
                "interactionMode" to strEnum("default", "plan"),
                "modelSelection" to JSONObject().put("type", "object"),
                "clientRequestId" to str(),
            ),
            required = listOf("title"),
        ),
        t3Tool(
            "t3_thread_send",
            "Send a message to an existing thread (auto starts idle, steers running, or queues).",
            obj(
                "environmentId" to str(),
                "threadId" to str(),
                "message" to str(),
                "mode" to strEnum("auto", "queue", "steer", "restart"),
                "freshContext" to bool(),
                "clientRequestId" to str(),
            ),
            required = listOf("threadId", "message"),
        ),
        t3Tool(
            "t3_thread_wait",
            "Wait for a thread's run to finish. Timeout in milliseconds, maximum 45000.",
            obj(
                "environmentId" to str(),
                "threadId" to str(),
                "runId" to str(),
                "timeoutMs" to int(),
                "untilDelegatedWorkSettled" to bool(),
            ),
            required = listOf("threadId"),
        ),
        t3Tool(
            "t3_thread_interrupt",
            "Interrupt a thread's running turn.",
            obj(
                "environmentId" to str(),
                "threadId" to str(),
                "runId" to str(),
                "reason" to str(),
                "stop" to bool(),
                "clientRequestId" to str(),
            ),
            required = listOf("threadId"),
        ),
        t3Tool(
            "t3_thread_organize",
            "Pin, unpin, snooze, unsnooze, settle, unsettle, archive, unarchive, or mark a thread unread.",
            obj(
                "environmentId" to str(),
                "threadId" to str(),
                "action" to strEnum(
                    "pin", "unpin", "snooze", "unsnooze", "settle", "unsettle", "archive", "unarchive", "mark_unread",
                ),
                "snoozedUntil" to str(),
            ),
            required = listOf("action"),
        ),
        t3Tool(
            "t3_thread_update",
            "Rename a thread or regenerate its title.",
            obj(
                "environmentId" to str(),
                "threadId" to str(),
                "action" to strEnum("rename", "regenerate_title"),
                "title" to str(),
                "clientRequestId" to str(),
            ),
            required = listOf("action"),
        ),
        t3Tool(
            "orchestrator_capabilities",
            "List available providers, models, options, and runtime modes.",
            obj("environmentId" to str(), "search" to str(), "refresh" to bool()),
        ),
    )

    private fun t3Tool(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList(),
    ): Tool = Tool(
        name = name,
        description = description,
        schema = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .apply { if (required.isNotEmpty()) put("required", JSONArray(required)) },
    )

    private fun obj(vararg pairs: Pair<String, JSONObject>): JSONObject = JSONObject().apply {
        for ((k, v) in pairs) put(k, v)
    }

    private fun str() = JSONObject().put("type", "string")
    private fun int() = JSONObject().put("type", "integer")
    private fun bool() = JSONObject().put("type", "boolean")
    private fun strEnum(vararg values: String) = JSONObject()
        .put("type", "string")
        .put("enum", JSONArray(values.toList()))

    private fun strArray(vararg values: String) = JSONObject()
        .put("type", "array")
        .put("items", strEnum(*values))
}
