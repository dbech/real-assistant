package dev.realassistant.device

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.realassistant.runtime.SettingsStore
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

data class ScreenConfirmationRequest(
    val snapshotId: String,
    val nodeId: String,
    val packageName: String,
    val action: String,
    val label: String,
)

sealed interface ScreenActionCheck {
    data object Ready : ScreenActionCheck
    data class NeedsUserConfirmation(val request: ScreenConfirmationRequest) : ScreenActionCheck
    data class Rejected(val error: JSONObject) : ScreenActionCheck
}

/**
 * On-demand Accessibility service for reading visible UI controls and performing
 * user-requested screen actions. Passive event logging is intentionally avoided.
 */
class AssistantAccessibilityService : AccessibilityService() {

    private data class CachedNode(
        val id: String,
        val node: AccessibilityNodeInfo,
        val windowId: Int,
        val packageName: String,
        val label: String,
        val isPassword: Boolean,
    )

    private data class SnapshotState(
        val snapshotId: String,
        val windowId: Int,
        val packageName: String,
        val nodes: Map<String, CachedNode>,
    )

    private val snapshotLock = Any()
    private val snapshotCounter = AtomicInteger(0)
    private var currentSnapshot: SnapshotState? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Thread { currentAppPolicy() }.apply {
            name = "real-assistant-a11y-policy"
            isDaemon = true
            start()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand snapshots only; do not passively inspect or retain screen events.
    }

    override fun onInterrupt() {
        // Nothing to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearSnapshot()
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearSnapshot()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun isDeviceLocked(): Boolean =
        getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true

    fun matchesSnapshotWindow(snapshotId: String): Boolean = synchronized(snapshotLock) {
        if (isDeviceLocked()) return@synchronized false
        val snapshot = currentSnapshot ?: return@synchronized false
        if (snapshot.snapshotId != snapshotId) return@synchronized false
        val fg = currentForegroundWindow() ?: return@synchronized false
        fg.packageName == snapshot.packageName && fg.windowId == snapshot.windowId
    }

    fun takeSnapshot(): JSONObject {
        if (isDeviceLocked()) {
            return error("Unlock your phone before reading the screen.")
        }
        val policy = currentAppPolicy()
            ?: return error("Could not load Screen Control app rules. Open Real Assistant and try again.")
        val candidateRoots = collectApplicationRoots(policy)
        if (candidateRoots.roots.isEmpty()) {
            val message = if (candidateRoots.sawBlockedWindow) {
                "Screen reading is blocked for this app for privacy and security."
            } else {
                "No readable app window is currently visible."
            }
            return error(message)
        }

        val snapshotId = "s${snapshotCounter.incrementAndGet()}"
        val activeWindow = candidateRoots.roots.first()
        val primaryPackage = activeWindow.packageName
        val primaryWindowId = activeWindow.windowId
        val nodesArray = JSONArray()
        val cachedNodes = LinkedHashMap<String, CachedNode>()
        var truncated = false

        val envelope = JSONObject()
            .put("untrustedScreenContent", true)
            .put("snapshotId", snapshotId)
            .put("package", primaryPackage)
            .put("nodes", nodesArray)

        // Reserve space for closing brackets and optional "truncated":true flag.
        var usedBytes = envelope.toString().toByteArray(Charsets.UTF_8).size + TRUNCATION_RESERVE_BYTES
        var nextNodeIndex = 1

        fun emitNode(node: AccessibilityNodeInfo, nodePkg: String, depth: Int): Boolean {
            if (depth > MAX_TREE_DEPTH) return false
            if (!node.isVisibleToUser || node.isPassword || node.isSensitiveData()) {
                return false
            }
            val effectivePkg = node.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: nodePkg
            if (ScreenSafety.isBlockedPackage(effectivePkg, policy)) return false

            if (cachedNodes.size >= ScreenSafety.MAX_SNAPSHOT_NODES) {
                truncated = true
                return false
            }

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val hasArea = rect.width() > 0 && rect.height() > 0

            val ownText = node.text?.toString()?.trim().orEmpty()
            val ownDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = node.hintText?.toString()?.trim().orEmpty()
            val stateDesc = node.stateDescription?.toString()?.trim().orEmpty()

            val clickable = node.isClickable
            val longClickable = node.isLongClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable
            val checkable = node.isCheckable
            val interactive = clickable || longClickable || editable || scrollable || checkable

            val aggregatedLabel = if (interactive && ownText.isEmpty() && ownDesc.isEmpty()) {
                collectDescendantLabel(node, effectivePkg, 0, policy)
            } else {
                ""
            }

            val displayText = ownText.ifEmpty { aggregatedLabel }
            val meaningful = hasArea && (
                interactive ||
                    displayText.isNotEmpty() ||
                    ownDesc.isNotEmpty() ||
                    hint.isNotEmpty()
                )

            var retained = false
            if (meaningful) {
                val nodeId = "n$nextNodeIndex"
                val jsonNode = buildNodeJson(
                    id = nodeId,
                    node = node,
                    text = displayText,
                    desc = ownDesc,
                    hint = hint,
                    stateDesc = stateDesc,
                    nodePkg = effectivePkg,
                    primaryPkg = primaryPackage,
                )
                val entryBytes = jsonNode.toString().toByteArray(Charsets.UTF_8).size +
                    if (nodesArray.length() > 0) 1 else 0
                if (usedBytes + entryBytes > ScreenSafety.MAX_SNAPSHOT_BYTES) {
                    truncated = true
                    return false
                }
                usedBytes += entryBytes
                nodesArray.put(jsonNode)
                nextNodeIndex++
                val confirmationLabel = combineLabelParts(displayText, ownDesc, hint)
                cachedNodes[nodeId] = CachedNode(
                    id = nodeId,
                    node = node,
                    windowId = node.windowId,
                    packageName = effectivePkg,
                    label = confirmationLabel,
                    isPassword = node.isPassword,
                )
                retained = true
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (cachedNodes.size >= ScreenSafety.MAX_SNAPSHOT_NODES || truncated) {
                    truncated = true
                    break
                }
                val child = node.getChild(i) ?: continue
                val childRetained = emitNode(child, effectivePkg, depth + 1)
                if (!childRetained) safeRecycle(child)
            }
            return retained
        }

        for (windowRoot in candidateRoots.roots) {
            val rootRetained = emitNode(windowRoot.root, windowRoot.packageName, 0)
            if (!rootRetained) safeRecycle(windowRoot.root)
            if (truncated) break
        }

        if (truncated) {
            envelope.put("truncated", true)
        }

        val previous = synchronized(snapshotLock) {
            val old = currentSnapshot
            currentSnapshot = SnapshotState(
                snapshotId = snapshotId,
                windowId = primaryWindowId,
                packageName = primaryPackage,
                nodes = cachedNodes,
            )
            old
        }
        recycleSnapshot(previous)
        return envelope
    }

    /**
     * Validates the target node against the live window and reports whether trusted user
     * confirmation in app UI is required before execution.
     */
    fun inspectAction(
        snapshotId: String,
        nodeId: String,
        action: String,
        text: String?,
    ): ScreenActionCheck = synchronized(snapshotLock) {
        if (isDeviceLocked()) {
            return@synchronized ScreenActionCheck.Rejected(error("Unlock your phone before controlling the screen."))
        }
        val normalizedAction = action.trim().lowercase(Locale.ROOT)
        if (normalizedAction !in SUPPORTED_ACTIONS) {
            return@synchronized ScreenActionCheck.Rejected(error("Unsupported screen action '$action'."))
        }
        if (normalizedAction == "set_text" && text == null) {
            return@synchronized ScreenActionCheck.Rejected(error("Argument 'text' is required for set_text."))
        }
        val snapshot = currentSnapshot
        if (snapshot == null || snapshot.snapshotId != snapshotId) {
            return@synchronized ScreenActionCheck.Rejected(
                error("Stale or unknown snapshotId '$snapshotId'. Call device_screen_read first."),
            )
        }
        val cached = snapshot.nodes[nodeId]
            ?: return@synchronized ScreenActionCheck.Rejected(
                error("Unknown nodeId '$nodeId' in snapshot '$snapshotId'. Call device_screen_read again."),
            )
        val fg = currentForegroundWindow()
        if (fg == null || fg.packageName != snapshot.packageName || fg.windowId != snapshot.windowId) {
            return@synchronized ScreenActionCheck.Rejected(
                error("The active app or window changed since the last snapshot. Call device_screen_read again."),
            )
        }
        val policy = currentAppPolicy()
            ?: return@synchronized ScreenActionCheck.Rejected(
                error("Could not load Screen Control app rules. Open Real Assistant and try again."),
            )
        if (ScreenSafety.isBlockedPackage(fg.packageName, policy) || ScreenSafety.isBlockedPackage(cached.packageName, policy)) {
            return@synchronized ScreenActionCheck.Rejected(
                error("Screen interaction is blocked for this app for privacy and security."),
            )
        }
        val refreshed = runCatching { cached.node.refresh() }.getOrDefault(false)
        if (!refreshed || !cached.node.isVisibleToUser || cached.node.windowId != cached.windowId) {
            return@synchronized ScreenActionCheck.Rejected(
                error("That control is no longer visible in the same window. Call device_screen_read again."),
            )
        }
        val livePkg = cached.node.packageName?.toString()?.trim().orEmpty()
        if (livePkg.isEmpty() || livePkg != cached.packageName || ScreenSafety.isBlockedPackage(livePkg, policy)) {
            return@synchronized ScreenActionCheck.Rejected(
                error("Screen interaction is blocked for this app for privacy and security."),
            )
        }
        if (cached.isPassword || cached.node.isPassword) {
            return@synchronized ScreenActionCheck.Rejected(error("Cannot interact with a password field."))
        }
        if (cached.node.isSensitiveData()) {
            return@synchronized ScreenActionCheck.Rejected(error("Cannot interact with a sensitive screen element."))
        }
        val liveLabel = effectiveNodeLabel(cached.node, livePkg, policy)
        val checkLabel = combineLabelParts(cached.label, liveLabel)
        val unlabeledClick = normalizedAction in setOf("click", "long_click") && liveLabel.isBlank()
        if (ScreenSafety.requiresConfirmation(normalizedAction, checkLabel) || unlabeledClick) {
            val displayLabel = liveLabel.ifEmpty { "unlabeled control ($nodeId)" }
            return@synchronized ScreenActionCheck.NeedsUserConfirmation(
                ScreenConfirmationRequest(
                    snapshotId = snapshotId,
                    nodeId = nodeId,
                    packageName = snapshot.packageName,
                    action = normalizedAction,
                    label = displayLabel,
                ),
            )
        }
        ScreenActionCheck.Ready
    }

    /**
     * Executes a validated semantic Accessibility action directly on the refreshed node.
     * Coordinate-based gesture fallbacks are intentionally disallowed to prevent tapping
     * a shifted or replaced control/window.
     */
    fun act(
        snapshotId: String,
        nodeId: String,
        action: String,
        text: String?,
        approvedRequest: ScreenConfirmationRequest? = null,
    ): JSONObject = synchronized(snapshotLock) {
        val normalizedAction = action.trim().lowercase(Locale.ROOT)
        val check = inspectAction(snapshotId, nodeId, normalizedAction, text)
        when (check) {
            is ScreenActionCheck.Rejected -> return@synchronized check.error
            is ScreenActionCheck.NeedsUserConfirmation -> {
                if (approvedRequest == null) {
                    return@synchronized error("User approval in Real Assistant is required before performing this action.")
                }
                if (approvedRequest != check.request) {
                    return@synchronized error("That control changed while waiting for approval. Call device_screen_read again.")
                }
            }
            ScreenActionCheck.Ready -> {
                if (approvedRequest != null) {
                    return@synchronized error("That control changed while waiting for approval. Call device_screen_read again.")
                }
            }
        }

        val snapshot = currentSnapshot
            ?: return@synchronized error("Stale or unknown snapshotId '$snapshotId'. Call device_screen_read first.")
        val cached = snapshot.nodes[nodeId]
            ?: return@synchronized error("Unknown nodeId '$nodeId' in snapshot '$snapshotId'. Call device_screen_read again.")
        val packageName = snapshot.packageName

        when (normalizedAction) {
            "click" -> {
                if (!cached.node.isClickable) {
                    error("Control '$nodeId' does not support direct accessibility clicks. Choose a clickable parent control.")
                } else if (cached.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    actionOk(normalizedAction, nodeId, packageName)
                } else {
                    error("Could not click '$nodeId'. Call device_screen_read to refresh.")
                }
            }
            "long_click" -> {
                if (!cached.node.isLongClickable) {
                    error("Control '$nodeId' does not support long click.")
                } else if (cached.node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                    actionOk(normalizedAction, nodeId, packageName)
                } else {
                    error("Could not long-click '$nodeId'. Call device_screen_read to refresh.")
                }
            }
            "set_text" -> {
                if (!cached.node.isFocused) {
                    cached.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                if (cached.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    actionOk(normalizedAction, nodeId, packageName)
                } else {
                    error("Could not set text on '$nodeId'. Make sure it is an editable text field.")
                }
            }
            "scroll_forward" -> {
                if (cached.node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                    actionOk(normalizedAction, nodeId, packageName)
                } else {
                    error("Could not scroll forward on '$nodeId'.")
                }
            }
            "scroll_backward" -> {
                if (cached.node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                    actionOk(normalizedAction, nodeId, packageName)
                } else {
                    error("Could not scroll backward on '$nodeId'.")
                }
            }
            "focus" -> {
                if (cached.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                    actionOk(normalizedAction, nodeId, packageName)
                } else {
                    error("Could not focus '$nodeId'.")
                }
            }
            else -> error("Unsupported screen action '$action'.")
        }
    }

    fun performGlobal(action: String): JSONObject {
        if (isDeviceLocked()) {
            return error("Unlock your phone before controlling the screen.")
        }
        val policy = currentAppPolicy()
            ?: return error("Could not load Screen Control app rules. Open Real Assistant and try again.")
        if (isForegroundBlockedForGlobalAction(policy)) {
            return error("Global screen actions are blocked for the current protected window.")
        }
        val normalized = action.trim().lowercase(Locale.ROOT)
        val globalId = when (normalized) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return error("Unsupported global action '$action'.")
        }
        return if (performGlobalAction(globalId)) {
            JSONObject().put("ok", true).put("action", normalized)
        } else {
            error("System rejected global action '$normalized'.")
        }
    }

    private fun isForegroundBlockedForGlobalAction(policy: ScreenAppPolicy): Boolean {
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        if (allWindows.isNotEmpty()) {
            return when (val choice = selectForegroundWindow(allWindows)) {
                is ForegroundWindowChoice.App -> {
                    val root = runCatching { choice.window.root }.getOrNull()
                    for (window in allWindows) safeRecycle(window)
                    if (root == null) return true
                    val pkg = root.packageName?.toString()?.trim().orEmpty()
                    safeRecycle(root)
                    pkg.isEmpty() || (pkg != packageName && ScreenSafety.isBlockedPackage(pkg, policy))
                }
                ForegroundWindowChoice.BlockedSystem -> {
                    for (window in allWindows) safeRecycle(window)
                    true
                }
                ForegroundWindowChoice.None -> {
                    for (window in allWindows) safeRecycle(window)
                    true
                }
            }
        }
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull() ?: return true
        val activePkg = activeRoot.packageName?.toString()?.trim().orEmpty()
        safeRecycle(activeRoot)
        return activePkg.isEmpty() || (activePkg != packageName && ScreenSafety.isBlockedPackage(activePkg, policy))
    }

    private data class WindowRoot(val root: AccessibilityNodeInfo, val windowId: Int, val packageName: String)
    private data class WindowIdentity(val windowId: Int, val packageName: String)
    private data class CollectedRoots(val roots: List<WindowRoot>, val sawBlockedWindow: Boolean)

    private sealed interface ForegroundWindowChoice {
        data class App(val window: AccessibilityWindowInfo) : ForegroundWindowChoice
        data object BlockedSystem : ForegroundWindowChoice
        data object None : ForegroundWindowChoice
    }

    /**
     * Resolves the focused/active non-IME interactive window BEFORE filtering to TYPE_APPLICATION,
     * so a focused system dialog, lockscreen, or shade never falls through to an app underneath.
     */
    private fun selectForegroundWindow(allWindows: List<AccessibilityWindowInfo>): ForegroundWindowChoice {
        val interactive = allWindows.filter {
            it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        }
        val primary = interactive.filter { it.isFocused }.maxByOrNull { it.layer }
            ?: interactive.filter { it.isActive }.maxByOrNull { it.layer }
            ?: return ForegroundWindowChoice.None
        return if (primary.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
            ForegroundWindowChoice.App(primary)
        } else {
            ForegroundWindowChoice.BlockedSystem
        }
    }

    /**
     * Collects ONLY the single focused/active application window so a blocked foreground app
     * or system overlay never falls through to leak another split-screen or background app's content.
     */
    private fun collectApplicationRoots(policy: ScreenAppPolicy): CollectedRoots {
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        if (allWindows.isNotEmpty()) {
            return when (val choice = selectForegroundWindow(allWindows)) {
                is ForegroundWindowChoice.App -> {
                    val topWindowId = choice.window.id
                    val root = runCatching { choice.window.root }.getOrNull()
                    for (window in allWindows) safeRecycle(window)
                    if (root == null) {
                        // Unavailable window root (protected or transitioning): fail closed.
                        return CollectedRoots(emptyList(), true)
                    }
                    val pkg = root.packageName?.toString()?.trim().orEmpty()
                    if (pkg.isEmpty() || ScreenSafety.isBlockedPackage(pkg, policy)) {
                        safeRecycle(root)
                        return CollectedRoots(emptyList(), true)
                    }
                    CollectedRoots(listOf(WindowRoot(root, topWindowId, pkg)), false)
                }
                ForegroundWindowChoice.BlockedSystem -> {
                    for (window in allWindows) safeRecycle(window)
                    CollectedRoots(emptyList(), true)
                }
                ForegroundWindowChoice.None -> {
                    for (window in allWindows) safeRecycle(window)
                    CollectedRoots(emptyList(), false)
                }
            }
        }

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull() ?: return CollectedRoots(emptyList(), false)
        val activePkg = activeRoot.packageName?.toString()?.trim().orEmpty()
        if (activePkg.isEmpty() || ScreenSafety.isBlockedPackage(activePkg, policy)) {
            safeRecycle(activeRoot)
            return CollectedRoots(emptyList(), true)
        }
        return CollectedRoots(listOf(WindowRoot(activeRoot, activeRoot.windowId, activePkg)), false)
    }

    private fun currentForegroundWindow(): WindowIdentity? {
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        if (allWindows.isNotEmpty()) {
            return when (val choice = selectForegroundWindow(allWindows)) {
                is ForegroundWindowChoice.App -> {
                    val id = choice.window.id
                    val root = runCatching { choice.window.root }.getOrNull()
                    for (window in allWindows) safeRecycle(window)
                    if (root == null) return null
                    val pkg = root.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    safeRecycle(root)
                    pkg?.let { WindowIdentity(id, it) }
                }
                ForegroundWindowChoice.BlockedSystem,
                ForegroundWindowChoice.None,
                -> {
                    for (window in allWindows) safeRecycle(window)
                    null
                }
            }
        }

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val activePkg = activeRoot.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val activeId = activeRoot.windowId
        safeRecycle(activeRoot)
        return activePkg?.let { WindowIdentity(activeId, it) }
    }

    private fun buildNodeJson(
        id: String,
        node: AccessibilityNodeInfo,
        text: String,
        desc: String,
        hint: String,
        stateDesc: String,
        nodePkg: String,
        primaryPkg: String,
    ): JSONObject {
        val obj = JSONObject().put("id", id)
        shortRole(node.className)?.let { obj.put("role", it) }
        if (text.isNotEmpty()) obj.put("text", text.take(MAX_TEXT_CHARS))
        if (desc.isNotEmpty() && desc != text) obj.put("desc", desc.take(MAX_TEXT_CHARS))
        if (hint.isNotEmpty() && text.isEmpty()) obj.put("hint", hint.take(MAX_HINT_CHARS))
        when {
            stateDesc.isNotEmpty() -> obj.put("state", stateDesc.take(MAX_HINT_CHARS))
            node.isCheckable -> {
                @Suppress("DEPRECATION")
                val checked = node.isChecked
                obj.put("state", if (checked) "checked" else "unchecked")
            }
        }
        val actions = JSONArray()
        if (node.isClickable) actions.put("click")
        if (node.isLongClickable) actions.put("long_click")
        if (node.isEditable) actions.put("set_text")
        if (node.isScrollable) {
            actions.put("scroll_forward")
            actions.put("scroll_backward")
        }
        if (actions.length() > 0) obj.put("actions", actions)
        if (nodePkg != primaryPkg) obj.put("pkg", nodePkg)
        return obj
    }

    private fun collectDescendantLabel(
        node: AccessibilityNodeInfo,
        parentPkg: String,
        depth: Int,
        policy: ScreenAppPolicy,
    ): String {
        if (depth >= MAX_LABEL_DESCENDANT_DEPTH) return ""
        val parts = mutableListOf<String>()
        val count = node.childCount
        for (i in 0 until count) {
            if (parts.sumOf { it.length } >= MAX_TEXT_CHARS) break
            val child = node.getChild(i) ?: continue
            try {
                if (!child.isVisibleToUser || child.isPassword || child.isSensitiveData()) continue
                val childPkg = child.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: parentPkg
                if (ScreenSafety.isBlockedPackage(childPkg, policy)) continue
                val childText = child.text?.toString()?.trim().orEmpty()
                val childDesc = child.contentDescription?.toString()?.trim().orEmpty()
                if (childText.isNotEmpty()) {
                    parts.add(childText)
                } else if (childDesc.isNotEmpty()) {
                    parts.add(childDesc)
                } else {
                    val nested = collectDescendantLabel(child, childPkg, depth + 1, policy)
                    if (nested.isNotEmpty()) parts.add(nested)
                }
            } finally {
                safeRecycle(child)
            }
        }
        return parts.joinToString(" ").take(MAX_TEXT_CHARS)
    }

    private fun effectiveNodeLabel(
        node: AccessibilityNodeInfo,
        nodePkg: String,
        policy: ScreenAppPolicy,
    ): String {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()
        val nested = if (text.isEmpty() && desc.isEmpty()) collectDescendantLabel(node, nodePkg, 0, policy) else ""
        return combineLabelParts(text, desc, hint, nested)
    }

    private fun combineLabelParts(vararg parts: String): String =
        parts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" ")

    private fun shortRole(className: CharSequence?): String? {
        val raw = className?.toString()?.substringAfterLast('.')?.trim().orEmpty()
        if (raw.isEmpty() || raw in GENERIC_CONTAINER_ROLES) return null
        return raw
    }

    private fun clearSnapshot() {
        val previous = synchronized(snapshotLock) {
            val old = currentSnapshot
            currentSnapshot = null
            old
        }
        recycleSnapshot(previous)
    }

    private fun recycleSnapshot(snapshot: SnapshotState?) {
        snapshot?.nodes?.values?.forEach { safeRecycle(it.node) }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        runCatching { node?.recycle() }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(window: AccessibilityWindowInfo?) {
        runCatching { window?.recycle() }
    }

    private fun AccessibilityNodeInfo.isSensitiveData(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && isAccessibilityDataSensitive

    private fun actionOk(action: String, nodeId: String, pkg: String): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("nodeId", nodeId)
            .put("package", pkg)

    private fun error(message: String): JSONObject =
        JSONObject().put("isError", true).put("message", message)

    private fun currentAppPolicy(): ScreenAppPolicy? {
        appPolicy?.let { return it }
        return runCatching { SettingsStore(applicationContext).read().screenAppPolicy() }.getOrNull()
    }

    companion object {
        @Volatile
        var instance: AssistantAccessibilityService? = null
            private set

        @Volatile
        private var appPolicy: ScreenAppPolicy? = null

        fun updateAppPolicy(policy: ScreenAppPolicy) {
            appPolicy = policy
        }

        val isRunning: Boolean
            get() = instance != null

        private const val MAX_TREE_DEPTH = 40
        private const val MAX_LABEL_DESCENDANT_DEPTH = 4
        private const val MAX_TEXT_CHARS = 120
        private const val MAX_HINT_CHARS = 80
        private const val TRUNCATION_RESERVE_BYTES = 24

        private val SUPPORTED_ACTIONS = setOf(
            "click",
            "long_click",
            "set_text",
            "scroll_forward",
            "scroll_backward",
            "focus",
        )

        private val GENERIC_CONTAINER_ROLES = setOf(
            "View",
            "ViewGroup",
            "FrameLayout",
            "LinearLayout",
            "RelativeLayout",
            "ConstraintLayout",
        )
    }
}
