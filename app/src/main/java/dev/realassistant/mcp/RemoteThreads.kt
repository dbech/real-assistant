package dev.realassistant.mcp

import dev.realassistant.runtime.Settings
import dev.realassistant.runtime.T3Host
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class ToolCallOutcome(
    val response: JSONObject,
    val appAddedArgs: JSONObject = JSONObject(),
)

/**
 * 1-to-1 T3 MCP pass-through. Never contacts T3 until a T3 tool is actually invoked.
 *
 * The one intentional multi-environment enhancement: when `t3_thread_list` or `t3_thread_search`
 * is called without an `environmentId` (and without `projectId`), fans out in parallel across all
 * paired hosts and their reachable linked environments, and enriches `t3_thread_search` matches
 * with live thread status from `t3_thread_list` / `t3_thread_read`.
 */
internal class RemoteThreads(
    config: Settings,
    private val cacheFile: File? = null,
    private val enrichTimeoutMs: Long = ENRICH_TIMEOUT_MS,
    private val clientFor: (T3Host) -> McpClient = { McpClient(it) },
) : Closeable {
    private val hosts = config.hosts.toList()
    private val clients = ConcurrentHashMap<T3Host, McpClient>()

    // Maps a discovered environmentId -> (paired T3Host, whether it is that host's local environment).
    private data class EnvRoute(val host: T3Host, val label: String, val isLocal: Boolean)
    private val envRoutes = ConcurrentHashMap<String, EnvRoute>()
    private val cachedHosts = ConcurrentHashMap.newKeySet<String>()

    val tools: List<Tool> = if (hosts.isEmpty()) {
        emptyList()
    } else {
        val base = VoiceTools.readCache(cacheFile, hosts.map { it.url }).ifEmpty { VoiceTools.defaultT3Tools() }
        base.map(::annotateMultiEnvTool)
    }

    private fun annotateMultiEnvTool(tool: Tool): Tool {
        val schema = JSONObject(tool.schema.toString())
        val props = schema.optJSONObject("properties") ?: JSONObject().also { schema.put("properties", it) }
        // If multiple separate T3 Connect hosts are paired, expose an optional host name selector.
        if (hosts.size > 1 && !props.has("host")) {
            props.put(
                "host",
                JSONObject()
                    .put("type", "string")
                    .put("description", "Optional paired T3 host name when multiple hosts are connected."),
            )
        }
        val desc = when (tool.name) {
            THREAD_LIST ->
                "List threads newest first with live status (status, waitingForInput, settled, snoozed, updatedAt). " +
                    "Omit environmentId to list across all paired and linked environments in parallel."
            THREAD_SEARCH ->
                "Search threads by title, branch, PR, project, and message text, returning matches with live thread status. " +
                    "Omit environmentId to search across all paired and linked environments in parallel."
            else -> tool.description
        }
        return Tool(tool.name, desc, schema)
    }

    suspend fun call(name: String, input: JSONObject): JSONObject = callDetailed(name, input).response

    suspend fun callDetailed(name: String, input: JSONObject): ToolCallOutcome {
        if (hosts.isEmpty()) return ToolCallOutcome(error("T3 Code is not connected in Real Assistant settings."))
        val args = stripNulls(input)
        val requestedHost = (args.opt("host") as? String)?.trim().orEmpty()
        if (args.has("host")) args.remove("host")

        val requestedEnv = (args.opt("environmentId") as? String)?.trim().orEmpty()
        if (args.has("environmentId") && requestedEnv.isBlank()) args.remove("environmentId")

        // Custom multi-environment enhancement for thread listing & searching when no specific environment is targeted.
        if (name == THREAD_LIST && requestedEnv.isBlank() && requestedHost.isBlank() && !args.has("projectId") && !args.has("cursor")) {
            return listAllEnvironments(args)
        }
        if (name == THREAD_SEARCH && requestedEnv.isBlank() && requestedHost.isBlank() && !args.has("projectId")) {
            return searchAllEnvironments(args)
        }

        // Single-host / single-environment 1-to-1 pass-through.
        val host = resolveHost(requestedHost, requestedEnv)
            ?: return ToolCallOutcome(error("Unknown T3 host \"$requestedHost\"."))
        val route = if (requestedEnv.isNotBlank()) envRoutes[requestedEnv] else null
        val forwardArgs = JSONObject(args.toString())
        // If the environmentId is that host's own local environmentId, omit it so the host runs locally.
        if (route != null && route.host == host && route.isLocal) {
            forwardArgs.remove("environmentId")
        }

        val appAdded = JSONObject()
        return try {
            val remote = clientForHost(host)
            val liveTools = remote.tools()
            persistToolsOnce(host, liveTools)
            val offered = liveTools.find { it.name == name }
                ?: return ToolCallOutcome(error("T3 host ${host.name} does not advertise $name."))
            val offeredProps = offered.schema.optJSONObject("properties") ?: JSONObject()
            if (offeredProps.has("clientRequestId") && !forwardArgs.has("clientRequestId")) {
                val requestId = UUID.randomUUID().toString()
                forwardArgs.put("clientRequestId", requestId)
                appAdded.put("clientRequestId", requestId)
            }
            val result = remote.call(name, forwardArgs)
            clearAuthRequired(host)
            if (name == ENV_LINKS && !result.optBoolean("isError")) {
                recordEnvironmentLinks(host, result)
            }
            val finalResult = if (name == THREAD_SEARCH && !result.optBoolean("isError")) {
                enrichSearchResult(host, remote, requestedEnv.takeIf { it.isNotBlank() && route?.isLocal != true }, result)
            } else {
                result
            }
            ToolCallOutcome(finalResult, appAdded)
        } catch (_: McpClient.SignInRequired) {
            markAuthRequired(host)
            ToolCallOutcome(error("Reconnect ${host.name} in Real Assistant settings."), appAdded)
        } catch (e: IllegalArgumentException) {
            ToolCallOutcome(error(e.message ?: "Invalid T3 arguments."), appAdded)
        } catch (_: IOException) {
            ToolCallOutcome(
                error("Couldn’t reach ${host.name}. Check the thread before retrying any change."),
                appAdded,
            )
        }
    }

    private fun resolveHost(requestedHost: String, requestedEnv: String): T3Host? {
        if (requestedHost.isNotBlank()) {
            return hosts.firstOrNull { it.name.equals(requestedHost, ignoreCase = true) }
        }
        if (requestedEnv.isNotBlank()) {
            envRoutes[requestedEnv]?.let { return it.host }
        }
        return hosts.firstOrNull()
    }

    private fun clientForHost(host: T3Host): McpClient =
        clients.computeIfAbsent(host) { clientFor(it) }

    private fun persistToolsOnce(host: T3Host, liveTools: List<Tool>) {
        if (cacheFile != null && liveTools.isNotEmpty() && cachedHosts.add(host.url)) {
            VoiceTools.writeCache(cacheFile, host.url, liveTools)
        }
    }

    private data class EnvTarget(
        val host: T3Host,
        val environmentId: String?,
        val label: String,
        val isLocal: Boolean,
        val preKnownStatus: String? = null,
    )

    private fun recordEnvironmentLinks(host: T3Host, linksResult: JSONObject): List<EnvTarget> {
        val discovered = mutableListOf<EnvTarget>()
        val localEnvId = (linksResult.opt("environmentId") as? String)?.trim().orEmpty()
        if (localEnvId.isNotBlank()) {
            envRoutes[localEnvId] = EnvRoute(host, host.name, isLocal = true)
        }
        discovered.add(
            EnvTarget(
                host = host,
                environmentId = localEnvId.ifBlank { null },
                label = host.name,
                isLocal = true,
            ),
        )
        val links = linksResult.optJSONArray("links") ?: return discovered
        val seenPeerIds = mutableSetOf<String>()
        for (i in 0 until links.length()) {
            val link = links.optJSONObject(i) ?: continue
            val peerId = (link.opt("environmentId") as? String)?.trim().orEmpty()
            val label = (link.opt("label") as? String)?.trim().orEmpty().ifBlank { peerId }
            if (peerId.isBlank() || !seenPeerIds.add(peerId)) continue
            val status = (link.opt("status") as? String)?.trim().orEmpty()
            // Never let a linked peer route overwrite a direct paired host route for the same environmentId.
            envRoutes.compute(peerId) { _, existing ->
                if (existing != null && existing.isLocal) existing else EnvRoute(host, label, isLocal = false)
            }
            discovered.add(
                EnvTarget(
                    host = host,
                    environmentId = peerId,
                    label = label,
                    isLocal = false,
                    preKnownStatus = status.takeIf { it.isNotBlank() && !it.equals("reachable", ignoreCase = true) },
                ),
            )
        }
        return discovered
    }

    private suspend fun discoverAllEnvironments(): List<EnvTarget> {
        val perHost = supervisorScope {
            hosts.map { host ->
                async {
                    try {
                        withTimeout(DISCOVERY_TIMEOUT_MS) {
                            val remote = clientForHost(host)
                            val liveTools = remote.tools()
                            persistToolsOnce(host, liveTools)
                            if (liveTools.any { it.name == ENV_LINKS }) {
                                val res = remote.call(ENV_LINKS, JSONObject())
                                clearAuthRequired(host)
                                if (!res.optBoolean("isError")) {
                                    return@withTimeout recordEnvironmentLinks(host, res)
                                }
                            }
                            listOf(EnvTarget(host, null, host.name, isLocal = true))
                        }
                    } catch (_: McpClient.SignInRequired) {
                        markAuthRequired(host)
                        listOf(EnvTarget(host, null, host.name, isLocal = true, preKnownStatus = "needs_pairing"))
                    } catch (_: TimeoutCancellationException) {
                        listOf(EnvTarget(host, null, host.name, isLocal = true, preKnownStatus = "unreachable"))
                    } catch (_: IOException) {
                        listOf(EnvTarget(host, null, host.name, isLocal = true, preKnownStatus = "unreachable"))
                    }
                }
            }.awaitAll()
        }
        // Deduplicate by environmentId, always preferring a direct paired route (isLocal)
        // over a linked route, and a reachable route over an unreachable/expired one.
        val chosen = LinkedHashMap<String, EnvTarget>()
        for (target in perHost.flatten()) {
            val key = target.environmentId ?: "host:${target.host.endpoint}"
            val existing = chosen[key]
            if (existing == null || prefersTarget(target, existing)) {
                chosen[key] = target
            }
        }
        for (target in chosen.values) {
            val envId = target.environmentId ?: continue
            envRoutes[envId] = EnvRoute(target.host, target.label, target.isLocal)
        }
        return chosen.values.toList()
    }

    private fun prefersTarget(candidate: EnvTarget, current: EnvTarget): Boolean {
        if (candidate.isLocal != current.isLocal) return candidate.isLocal
        return candidate.preKnownStatus == null && current.preKnownStatus != null
    }

    private suspend fun listAllEnvironments(baseArgs: JSONObject): ToolCallOutcome {
        val targets = discoverAllEnvironments()
        if (targets.isEmpty()) return ToolCallOutcome(error("No T3 environments are connected."))

        val totalLimit = baseArgs.optInt("limit", 20).coerceIn(1, 40)
        val perEnvLimit = baseArgs.optInt("limit", 10).coerceIn(1, 20)

        data class EnvListResult(
            val target: EnvTarget,
            val status: String,
            val errorMessage: String? = null,
            val nextCursor: Any? = null,
            val rows: List<JSONObject> = emptyList(),
        )

        val results = supervisorScope {
            targets.map { target ->
                async {
                    if (target.preKnownStatus != null) {
                        return@async EnvListResult(target, target.preKnownStatus)
                    }
                    try {
                        withTimeout(FANOUT_TIMEOUT_MS) {
                            val remote = clientForHost(target.host)
                            val liveTools = remote.tools()
                            val offered = liveTools.find { it.name == THREAD_LIST }
                                ?: return@withTimeout EnvListResult(target, "unsupported")
                            val offeredProps = offered.schema.optJSONObject("properties") ?: JSONObject()
                            if (!target.isLocal && !offeredProps.has("environmentId")) {
                                return@withTimeout EnvListResult(target, "unsupported")
                            }
                            val callArgs = JSONObject(baseArgs.toString())
                            if (offeredProps.has("limit")) callArgs.put("limit", perEnvLimit)
                            if (offeredProps.has("allProjects") && !callArgs.has("projectId")) {
                                callArgs.put("allProjects", true)
                            }
                            if (!target.isLocal && target.environmentId != null) {
                                callArgs.put("environmentId", target.environmentId)
                            } else {
                                callArgs.remove("environmentId")
                            }
                            val res = remote.call(THREAD_LIST, callArgs)
                            clearAuthRequired(target.host)
                            if (res.optBoolean("isError")) {
                                return@withTimeout EnvListResult(
                                    target,
                                    "error",
                                    res.optString("message").ifBlank { "List failed." }.take(160),
                                )
                            }
                            val arr = res.optJSONArray("threads")
                            val list = mutableListOf<JSONObject>()
                            if (arr != null) {
                                val take = arr.length().coerceAtMost(perEnvLimit)
                                for (i in 0 until take) {
                                    val row = arr.optJSONObject(i) ?: continue
                                    list.add(tagThread(row, target))
                                }
                            }
                            val rawCursor = res.opt("nextCursor")
                            val nextCursor: Any? = when (rawCursor) {
                                is Number -> rawCursor
                                is String -> rawCursor.trim().ifBlank { null }
                                else -> null
                            }
                            EnvListResult(target, "ok", nextCursor = nextCursor, rows = list)
                        }
                    } catch (_: McpClient.SignInRequired) {
                        markAuthRequired(target.host)
                        EnvListResult(target, "needs_pairing")
                    } catch (_: TimeoutCancellationException) {
                        EnvListResult(target, "unreachable")
                    } catch (_: IllegalArgumentException) {
                        EnvListResult(target, "unsupported")
                    } catch (_: IOException) {
                        EnvListResult(target, "unreachable")
                    }
                }
            }.awaitAll()
        }

        val merged = mergeRoundRobin(results.map { it.rows }, totalLimit)
        val searched = JSONArray()
        results.forEachIndexed { idx, res ->
            val emitted = merged.emittedPerBucket[idx]
            val truncatedLocal = emitted < res.rows.size
            val row = JSONObject()
                .put("label", res.target.label)
                .put("status", res.status)
            res.target.environmentId?.let { row.put("environmentId", it) }
            if (res.status == "ok") row.put("threadCount", emitted)
            if (truncatedLocal) {
                row.put("truncated", true)
            } else {
                res.nextCursor?.let { row.put("nextCursor", it) }
            }
            res.errorMessage?.let { row.put("error", it) }
            searched.put(row)
        }
        val payload = JSONObject()
            .put("threads", merged.items)
            .put("searchedEnvironments", searched)
        if (results.none { it.status == "ok" }) {
            payload.put("isError", true).put("message", "Could not reach any T3 environment.")
        }
        return ToolCallOutcome(payload)
    }

    private suspend fun searchAllEnvironments(baseArgs: JSONObject): ToolCallOutcome {
        val targets = discoverAllEnvironments()
        if (targets.isEmpty()) return ToolCallOutcome(error("No T3 environments are connected."))

        val query = baseArgs.optString("query").trim()
        if (query.isBlank()) return ToolCallOutcome(error("Provide a search query."))

        val totalLimit = baseArgs.optInt("limit", 20).coerceIn(1, 30)
        val perEnvLimit = baseArgs.optInt("limit", 10).coerceIn(1, 20)

        data class EnvSearchResult(
            val target: EnvTarget,
            val status: String,
            val errorMessage: String? = null,
            val matches: List<JSONObject> = emptyList(),
        )

        val results = supervisorScope {
            targets.map { target ->
                async {
                    if (target.preKnownStatus != null) {
                        return@async EnvSearchResult(target, target.preKnownStatus)
                    }
                    try {
                        val remote = clientForHost(target.host)
                        val peerEnv = if (!target.isLocal) target.environmentId else null
                        val searchRes = withTimeout(FANOUT_TIMEOUT_MS) {
                            val liveTools = remote.tools()
                            val offered = liveTools.find { it.name == THREAD_SEARCH }
                                ?: return@withTimeout null
                            val offeredProps = offered.schema.optJSONObject("properties") ?: JSONObject()
                            if (!target.isLocal && !offeredProps.has("environmentId")) {
                                return@withTimeout null
                            }
                            val callArgs = JSONObject().put("query", query)
                            if (offeredProps.has("limit")) callArgs.put("limit", perEnvLimit)
                            if (peerEnv != null) callArgs.put("environmentId", peerEnv)
                            remote.call(THREAD_SEARCH, callArgs).also { clearAuthRequired(target.host) }
                        } ?: return@async EnvSearchResult(target, "unsupported")
                        if (searchRes.optBoolean("isError")) {
                            return@async EnvSearchResult(
                                target,
                                "error",
                                searchRes.optString("message").ifBlank { "Search failed." }.take(160),
                            )
                        }
                        // Enrich under its own short best-effort budget so a slow status lookup never
                        // discards matches that t3_thread_search already returned.
                        val enriched = enrichSearchResult(target.host, remote, peerEnv, searchRes)
                        val arr = enriched.optJSONArray("matches")
                        val matches = mutableListOf<JSONObject>()
                        if (arr != null) {
                            val take = arr.length().coerceAtMost(perEnvLimit)
                            for (i in 0 until take) {
                                val row = arr.optJSONObject(i) ?: continue
                                matches.add(tagThread(row, target))
                            }
                        }
                        EnvSearchResult(target, "ok", matches = matches)
                    } catch (_: McpClient.SignInRequired) {
                        markAuthRequired(target.host)
                        EnvSearchResult(target, "needs_pairing")
                    } catch (_: TimeoutCancellationException) {
                        EnvSearchResult(target, "unreachable")
                    } catch (_: IllegalArgumentException) {
                        EnvSearchResult(target, "unsupported")
                    } catch (_: IOException) {
                        EnvSearchResult(target, "unreachable")
                    }
                }
            }.awaitAll()
        }

        val merged = mergeRoundRobin(results.map { it.matches }, totalLimit).items
        val searched = JSONArray()
        for (res in results) {
            val row = JSONObject()
                .put("label", res.target.label)
                .put("status", res.status)
            res.target.environmentId?.let { row.put("environmentId", it) }
            if (res.status == "ok") row.put("matchCount", res.matches.size)
            res.errorMessage?.let { row.put("error", it) }
            searched.put(row)
        }
        val payload = JSONObject()
            .put("query", query)
            .put("matches", merged)
            .put("searchedEnvironments", searched)
        if (results.none { it.status == "ok" }) {
            payload.put("isError", true).put("message", "Could not search any T3 environment.")
        }
        return ToolCallOutcome(payload)
    }

    /**
     * T3 Code's `t3_thread_search` returns `{threadId, projectId, title, link, source}` without
     * live status fields. Enrich matches with live status (`status`, `waitingForInput`, `settled`,
     * `snoozed`, `pendingBackgroundTasks`, `updatedAt`, `model`) from `t3_thread_list` (or
     * `t3_thread_read` for older matches outside the recent page).
     */
    private suspend fun enrichSearchResult(
        host: T3Host,
        remote: McpClient,
        peerEnvId: String?,
        rawResult: JSONObject,
    ): JSONObject {
        val matches = rawResult.optJSONArray("matches") ?: return rawResult
        if (matches.length() == 0) return rawResult
        val needsStatus = (0 until matches.length()).any { idx ->
            val m = matches.optJSONObject(idx)
            m != null && m.optString("status").isBlank()
        }
        if (!needsStatus) return rawResult

        val statusByThread = ConcurrentHashMap<String, JSONObject>()

        withTimeoutOrNull(enrichTimeoutMs) {
            val liveTools = try {
                remote.tools().also { clearAuthRequired(host) }
            } catch (_: McpClient.SignInRequired) {
                markAuthRequired(host)
                emptyList()
            } catch (_: IOException) {
                emptyList()
            }

            val listTool = liveTools.find { it.name == THREAD_LIST }
            if (listTool != null) {
                val listProps = listTool.schema.optJSONObject("properties") ?: JSONObject()
                if (peerEnvId == null || listProps.has("environmentId")) {
                    try {
                        val listArgs = JSONObject()
                        if (listProps.has("allProjects")) listArgs.put("allProjects", true)
                        if (listProps.has("limit")) listArgs.put("limit", 50)
                        if (peerEnvId != null) listArgs.put("environmentId", peerEnvId)
                        val listRes = remote.call(THREAD_LIST, listArgs)
                        clearAuthRequired(host)
                        val threadsArr = listRes.optJSONArray("threads")
                        if (threadsArr != null) {
                            for (i in 0 until threadsArr.length()) {
                                val row = threadsArr.optJSONObject(i) ?: continue
                                val tid = row.optString("threadId")
                                if (tid.isNotBlank()) statusByThread[tid] = row
                            }
                        }
                    } catch (_: McpClient.SignInRequired) {
                        markAuthRequired(host)
                    } catch (_: IllegalArgumentException) {
                    } catch (_: IOException) {
                    }
                }
            }

            // Fall back to lightweight t3_thread_read(limit=1, runLimit=1) for up to 5 unmatched older threads.
            val readTool = liveTools.find { it.name == THREAD_READ }
            if (readTool != null) {
                val readProps = readTool.schema.optJSONObject("properties") ?: JSONObject()
                if (peerEnvId == null || readProps.has("environmentId")) {
                    val missing = (0 until matches.length())
                        .mapNotNull { matches.optJSONObject(it)?.optString("threadId")?.takeIf { tid -> tid.isNotBlank() && !statusByThread.containsKey(tid) } }
                        .distinct()
                        .take(5)
                    if (missing.isNotEmpty()) {
                        supervisorScope {
                            missing.map { tid ->
                                async {
                                    try {
                                        val readArgs = JSONObject().put("threadId", tid)
                                        if (readProps.has("limit")) readArgs.put("limit", 1)
                                        if (readProps.has("runLimit")) readArgs.put("runLimit", 1)
                                        if (peerEnvId != null) readArgs.put("environmentId", peerEnvId)
                                        val readRes = remote.call(THREAD_READ, readArgs)
                                        clearAuthRequired(host)
                                        readRes.optJSONObject("thread")?.let { statusByThread[tid] = it }
                                    } catch (_: McpClient.SignInRequired) {
                                        markAuthRequired(host)
                                    } catch (_: IllegalArgumentException) {
                                    } catch (_: IOException) {
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }
            }
        }

        val enrichedMatches = JSONArray()
        for (i in 0 until matches.length()) {
            val row = matches.optJSONObject(i) ?: continue
            val copy = JSONObject(row.toString())
            val tid = copy.optString("threadId")
            val meta = statusByThread[tid]
            if (meta != null) {
                for (field in STATUS_FIELDS) {
                    if (!copy.has(field) && meta.has(field) && !meta.isNull(field)) {
                        copy.put(field, meta.get(field))
                    }
                }
            }
            enrichedMatches.put(copy)
        }
        return JSONObject(rawResult.toString()).put("matches", enrichedMatches)
    }

    private fun tagThread(row: JSONObject, target: EnvTarget): JSONObject =
        JSONObject(row.toString()).apply {
            target.environmentId?.let { put("environmentId", it) }
            put("environmentLabel", target.label)
            if (hosts.size > 1) put("host", target.host.name)
        }

    private class MergeOutcome(val items: JSONArray, val emittedPerBucket: IntArray)

    private fun mergeRoundRobin(buckets: List<List<JSONObject>>, totalLimit: Int): MergeOutcome {
        val out = JSONArray()
        val emitted = IntArray(buckets.size)
        var aggregateChars = 0
        val cursors = IntArray(buckets.size)
        var progressed = true
        while (progressed && out.length() < totalLimit && aggregateChars < MAX_AGGREGATE_CHARS) {
            progressed = false
            for (idx in buckets.indices) {
                if (out.length() >= totalLimit || aggregateChars >= MAX_AGGREGATE_CHARS) break
                val bucket = buckets[idx]
                val pos = cursors[idx]
                if (pos >= bucket.size) continue
                cursors[idx] = pos + 1
                progressed = true
                val item = bucket[pos]
                val size = item.toString().length
                if (out.length() > 0 && aggregateChars + size > MAX_AGGREGATE_CHARS) continue
                aggregateChars += size
                out.put(item)
                emitted[idx]++
            }
        }
        return MergeOutcome(out, emitted)
    }

    private fun stripNulls(input: JSONObject): JSONObject {
        val out = JSONObject()
        for (key in input.keys()) {
            if (!input.isNull(key)) out.put(key, input.get(key))
        }
        return out
    }

    private fun markAuthRequired(host: T3Host) {
        if (authRequiredEndpoints.add(host.endpoint.toString())) {
            onAuthStateChanged?.invoke()
        }
    }

    private fun clearAuthRequired(host: T3Host) {
        if (authRequiredEndpoints.remove(host.endpoint.toString())) {
            onAuthStateChanged?.invoke()
        }
    }

    override fun close() {
        clients.values.forEach { it.close() }
        clients.clear()
        envRoutes.clear()
    }

    companion object {
        val authRequiredEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet()
        @Volatile var onAuthStateChanged: (() -> Unit)? = null

        fun clearAuthRequiredEndpoint(endpoint: String) {
            if (authRequiredEndpoints.remove(endpoint)) {
                onAuthStateChanged?.invoke()
            }
        }

        private const val ENV_LINKS = "t3_environment_links"
        private const val THREAD_LIST = "t3_thread_list"
        private const val THREAD_SEARCH = "t3_thread_search"
        private const val THREAD_READ = "t3_thread_read"
        private const val DISCOVERY_TIMEOUT_MS = 10_000L
        private const val FANOUT_TIMEOUT_MS = 15_000L
        private const val ENRICH_TIMEOUT_MS = 4_000L
        private const val MAX_AGGREGATE_CHARS = 36_000
        private val STATUS_FIELDS = listOf(
            "status",
            "waitingForInput",
            "settled",
            "snoozed",
            "pendingBackgroundTasks",
            "pendingRequestCount",
            "activeRunId",
            "model",
            "updatedAt",
        )

        private fun error(message: String) = JSONObject().put("isError", true).put("message", message)
    }
}
