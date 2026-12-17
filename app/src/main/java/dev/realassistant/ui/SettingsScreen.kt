package dev.realassistant.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalFocusManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.realassistant.BuildConfig
import dev.realassistant.device.ScreenAppOverride
import dev.realassistant.device.ScreenPackageDecision
import dev.realassistant.device.ScreenSafety
import dev.realassistant.mcp.RemoteThreads
import dev.realassistant.runtime.T3Host
import dev.realassistant.runtime.ThemeMode
import dev.realassistant.runtime.VoiceBackend
import dev.realassistant.runtime.VoiceGender
import dev.realassistant.voice.GeminiLive
import dev.realassistant.voice.ModelCatalog
import dev.realassistant.voice.VoiceOption
import dev.realassistant.voice.VoicePreviewState

@Composable
internal fun SettingsScreen(
    draft: PreferencesDraft,
    saving: Boolean,
    save: () -> Unit,
    onBack: () -> Unit,
    isAssistant: Boolean,
    chooseAssistant: () -> Unit,
    screenControlEnabled: Boolean,
    openAccessibilitySettings: () -> Unit,
    openBrowser: (String) -> Unit,
    historyCount: Int,
    onClearHistory: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    val foldable = rememberFoldableState()
    val isTwoPane = foldable.posture == Posture.TWO_PANE
    var containerLeftPx by remember { mutableFloatStateOf(0f) }
    var containerWidthPx by remember { mutableFloatStateOf(0f) }

    Surface(color = ink.paper, modifier = Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .onGloballyPositioned { coords ->
                    containerLeftPx = coords.positionInWindow().x
                    containerWidthPx = coords.size.width.toFloat()
                },
            contentAlignment = Alignment.TopCenter,
        ) {
            val containerMod = if (isTwoPane) {
                Modifier.fillMaxSize().padding(horizontal = 10.dp)
            } else {
                Modifier.assistantContent().fillMaxSize()
            }
            Column(containerMod) {
                // Floating Ink marbled header strip (the one banner allowed to span across the hinge!)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 6.dp)
                        .height(if (isTwoPane) 104.dp else 92.dp)
                        .clip(RoundedCornerShape(24.dp)),
                ) {
                    FloatingInkBath(
                        seed = 1.62f,
                        items = emptyList(),
                        wet = false,
                        interactive = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Surface(
                        onClick = onBack,
                        shape = CircleShape,
                        color = ink.labelBg.copy(alpha = 0.94f),
                        border = BorderStroke(1.dp, ink.line),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 12.dp)
                            .size(42.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("←", color = ink.ink, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = ink.labelBg.copy(alpha = 0.95f),
                        border = BorderStroke(1.5.dp, ink.labelBorder),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 66.dp),
                    ) {
                        Text(
                            text = "Settings",
                            color = ink.ink,
                            fontSize = if (isTwoPane) 27.sp else 22.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.44).sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                        )
                    }
                    if (draft.saved != null && draft.current != draft.saved) {
                        Button(
                            onClick = save,
                            enabled = !saving,
                            shape = RoundedCornerShape(999.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ink.ink, contentColor = ink.onInk),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 12.dp),
                        ) {
                            Text(if (saving) "Saving…" else "Save", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                draft.error?.let {
                    Text(it, Modifier.padding(vertical = 8.dp), color = ink.fail, fontSize = 13.5.sp)
                }
                if (draft.saved == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (draft.error == null) CircularProgressIndicator(color = ink.ink)
                        else PillButton("Retry", onClick = draft::load)
                    }
                    return@Column
                }

                if (isTwoPane) {
                    val leftFrac = foldable.horizontalSplitFraction(containerLeftPx, containerWidthPx)
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        Column(
                            Modifier
                                .weight(leftFrac)
                                .verticalScroll(rememberScrollState())
                                .padding(start = 6.dp, end = HINGE_HALF_CLEARANCE_DP + 6.dp, bottom = 28.dp),
                        ) {
                            VoiceConfigPanel(draft = draft, openBrowser = openBrowser)
                            HostPanel(draft = draft, openBrowser = openBrowser)
                        }
                        Column(
                            Modifier
                                .weight((1f - leftFrac).coerceAtLeast(0.32f))
                                .verticalScroll(rememberScrollState())
                                .padding(start = HINGE_HALF_CLEARANCE_DP + 6.dp, end = 6.dp, bottom = 28.dp),
                        ) {
                            DisplayThemePanel(draft = draft)
                            DefaultAssistantPanel(
                                isAssistant = isAssistant,
                                chooseAssistant = chooseAssistant,
                            )
                            AndroidControlPanel(
                                draft = draft,
                                screenControlEnabled = screenControlEnabled,
                                openAccessibilitySettings = openAccessibilitySettings,
                            )
                            HistorySettingsPanel(
                                draft = draft,
                                historyCount = historyCount,
                                onClearHistory = onClearHistory,
                            )
                        }
                    }
                } else {
                    val scroll = rememberScrollState()
                    LaunchedEffect(draft.addingHost) {
                        if (draft.addingHost) scroll.animateScrollTo(scroll.maxValue)
                    }
                    Column(
                        Modifier
                            .weight(1f)
                            .verticalScroll(scroll)
                            .padding(horizontal = 4.dp),
                    ) {
                        VoiceConfigPanel(draft = draft, openBrowser = openBrowser)
                        HostPanel(draft = draft, openBrowser = openBrowser)
                        DisplayThemePanel(draft = draft)
                        DefaultAssistantPanel(
                            isAssistant = isAssistant,
                            chooseAssistant = chooseAssistant,
                        )
                        AndroidControlPanel(
                            draft = draft,
                            screenControlEnabled = screenControlEnabled,
                            openAccessibilitySettings = openAccessibilitySettings,
                        )
                        HistorySettingsPanel(
                            draft = draft,
                            historyCount = historyCount,
                            onClearHistory = onClearHistory,
                        )
                        Spacer(Modifier.height(28.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SectionHeading(text: String) {
    val ink = LocalFloatingInk.current
    Text(
        text = text,
        fontSize = 21.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.42).sp,
        color = ink.ink,
        modifier = Modifier.padding(top = 24.dp, bottom = 4.dp),
    )
}

@Composable
internal fun SettingsRow(
    title: String,
    subtitle: String? = null,
    value: String? = null,
    valueColor: Color? = null,
    valueMono: Boolean = false,
    lampColor: Color? = null,
    showChevron: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val ink = LocalFloatingInk.current
    val mod = if (onClick != null && enabled) {
        Modifier.fillMaxWidth().clickable(onClick = onClick)
    } else {
        Modifier.fillMaxWidth()
    }
    Row(
        modifier = mod.heightIn(min = 56.dp).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 16.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (enabled) ink.ink else ink.soft,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 14.sp,
                    lineHeight = 19.5.sp,
                    color = ink.soft,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (trailing != null) {
            trailing()
        } else if (value != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (lampColor != null) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(lampColor),
                    )
                }
                Text(
                    text = value,
                    fontSize = if (valueMono) 13.sp else 16.sp,
                    fontFamily = if (valueMono) FloatingInkCode else FloatingInkSans,
                    color = valueColor ?: ink.soft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showChevron) {
                    Text("⌄", color = ink.soft, fontSize = 15.sp)
                }
            }
        }
    }
}

@Composable
internal fun VoiceConfigPanel(
    draft: PreferencesDraft,
    openBrowser: (String) -> Unit,
    compactHeader: Boolean = false,
) {
    val ink = LocalFloatingInk.current
    val cfg = draft.current
    val hasBakedGoogleClientId = BuildConfig.GOOGLE_OAUTH_CLIENT_ID.isNotBlank()
    var providerMenu by remember { mutableStateOf(false) }
    var modelMenu by remember(cfg.voiceBackend) { mutableStateOf(false) }
    var authMenu by remember(cfg.voiceBackend) { mutableStateOf(false) }
    var editingKey by remember(cfg.voiceBackend) { mutableStateOf(false) }
    var showGoogleOAuth by remember(cfg.voiceBackend) {
        mutableStateOf(cfg.googleOAuth == null && cfg.geminiKey.isBlank() && hasBakedGoogleClientId)
    }
    var showManualModel by remember(cfg.voiceBackend) { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) draft.stopVoicePreview()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            draft.stopVoicePreview()
        }
    }
    LaunchedEffect(LiveSessionManager.isActive) {
        if (LiveSessionManager.isActive) draft.stopVoicePreview()
    }

    val providerName = when (cfg.voiceBackend) {
        VoiceBackend.GEMINI -> "Gemini"
        VoiceBackend.OPENAI -> "OpenAI"
        VoiceBackend.XAI -> "xAI Grok"
        VoiceBackend.CUSTOM -> "Custom"
    }

    if (!compactHeader) SectionHeading("Voice")

    Box {
        SettingsRow(
            title = "Provider",
            value = providerName,
            showChevron = true,
            onClick = { providerMenu = true },
        )
        DropdownMenu(expanded = providerMenu, onDismissRequest = { providerMenu = false }) {
            listOf(
                VoiceBackend.GEMINI to "Gemini",
                VoiceBackend.OPENAI to "OpenAI",
                VoiceBackend.XAI to "xAI Grok",
                VoiceBackend.CUSTOM to "Custom",
            ).forEach { (backend, label) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            label,
                            fontWeight = if (cfg.voiceBackend == backend) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (cfg.voiceBackend == backend) ink.assistant else ink.ink,
                        )
                    },
                    onClick = {
                        providerMenu = false
                        editingKey = false
                        showManualModel = false
                        draft.selectBackend(backend)
                    },
                )
            }
        }
    }

    if (draft.voiceWaitingForBrowser) {
        HorizontalDivider(color = ink.line)
        Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.2.dp, color = ink.ink)
                Column(Modifier.weight(1f)) {
                    Text("Waiting for browser sign-in…", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = ink.ink)
                    Hint("Finish signing in, then return here.")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                draft.voiceApprovalUrl?.let { url ->
                    OutlinedButton(onClick = { openBrowser(url) }, shape = RoundedCornerShape(999.dp)) {
                        Text("Open sign-in page")
                    }
                }
                TextButton(onClick = draft::cancelVoiceAuth) { Text("Cancel") }
            }
        }
        return
    }

    HorizontalDivider(color = ink.line)
    when (cfg.voiceBackend) {
        VoiceBackend.GEMINI -> {
            val googleTokens = cfg.googleOAuth
            if (googleTokens != null && !editingKey) {
                Box {
                    SettingsRow(
                        title = "Google account",
                        subtitle = googleTokens.accountLabel.ifBlank { "Encrypted on this phone" },
                        value = "Signed in",
                        valueColor = ink.read,
                        lampColor = ink.lamp,
                        showChevron = true,
                        onClick = { authMenu = true },
                    )
                    DropdownMenu(expanded = authMenu, onDismissRequest = { authMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("Use an API key instead") },
                            onClick = {
                                authMenu = false
                                showGoogleOAuth = false
                                editingKey = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Sign out", color = ink.fail) },
                            onClick = {
                                authMenu = false
                                draft.signOutGoogle()
                            },
                        )
                    }
                }
            } else if (hasBakedGoogleClientId && showGoogleOAuth && !editingKey) {
                Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton(
                        label = if (draft.voiceBusy) "Connecting…" else "Sign in with Google",
                        enabled = !draft.voiceBusy,
                        onClick = { draft.signInGoogle(openBrowser) },
                    )
                    TextButton(onClick = {
                        showGoogleOAuth = false
                        editingKey = true
                        draft.voiceWarning = null
                    }) { Text("Use an API key instead", color = ink.assistant) }
                }
            } else {
                val isPersisted = draft.saved?.geminiKey == cfg.geminiKey && cfg.geminiKey.isNotBlank()
                if (cfg.geminiKey.isNotBlank() && !editingKey) {
                    Box {
                        SettingsRow(
                            title = "Gemini API key",
                            subtitle = if (isPersisted) "Encrypted on this phone" else "Unsaved changes",
                            value = if (isPersisted) "Saved" else "Unsaved",
                            valueColor = if (isPersisted) ink.read else ink.soft,
                            lampColor = if (isPersisted) ink.lamp else null,
                            showChevron = true,
                            onClick = { authMenu = true },
                        )
                        DropdownMenu(expanded = authMenu, onDismissRequest = { authMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Replace API key") },
                                onClick = {
                                    authMenu = false
                                    editingKey = true
                                },
                            )
                            if (hasBakedGoogleClientId) {
                                DropdownMenuItem(
                                    text = { Text("Sign in with Google instead") },
                                    onClick = {
                                        authMenu = false
                                        showGoogleOAuth = true
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Remove key", color = ink.fail) },
                                onClick = {
                                    authMenu = false
                                    draft.removeApiKey(VoiceBackend.GEMINI)
                                },
                            )
                        }
                    }
                } else {
                    Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Field("Gemini API key", cfg.geminiKey, secret = true) {
                            editingKey = true
                            draft.current = cfg.copy(geminiKey = it.trim())
                            draft.voiceWarning = null
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (hasBakedGoogleClientId) {
                                TextButton(onClick = {
                                    showGoogleOAuth = true
                                    editingKey = false
                                    draft.voiceWarning = null
                                }) { Text("Sign in with Google instead", color = ink.assistant) }
                            } else {
                                TextButton(onClick = {
                                    openBrowser("https://aistudio.google.com/apikey")
                                }) { Text("Get a Gemini API key", color = ink.assistant) }
                            }
                            if (cfg.geminiKey.isNotBlank()) {
                                TextButton(onClick = {
                                    editingKey = false
                                    draft.saveApiKey(VoiceBackend.GEMINI, cfg.geminiKey)
                                }) { Text("Done", color = ink.assistant) }
                            }
                        }
                    }
                }
            }
        }

        VoiceBackend.OPENAI -> {
            val isPersisted = draft.saved?.openAiKey == cfg.openAiKey && cfg.openAiKey.isNotBlank()
            ApiKeyRow(
                label = "OpenAI API key",
                keyValue = cfg.openAiKey,
                isPersisted = isPersisted,
                editing = editingKey || cfg.openAiKey.isBlank(),
                onStartEdit = { editingKey = true },
                onDoneEdit = {
                    editingKey = false
                    draft.saveApiKey(VoiceBackend.OPENAI, cfg.openAiKey)
                },
                onRemove = {
                    draft.removeApiKey(VoiceBackend.OPENAI)
                    editingKey = true
                },
                onChange = {
                    editingKey = true
                    draft.current = cfg.copy(openAiKey = it.trim())
                    draft.voiceWarning = null
                },
            )
        }

        VoiceBackend.XAI -> {
            val isPersisted = draft.saved?.xAiKey == cfg.xAiKey && cfg.xAiKey.isNotBlank()
            ApiKeyRow(
                label = "xAI API key",
                keyValue = cfg.xAiKey,
                isPersisted = isPersisted,
                editing = editingKey || cfg.xAiKey.isBlank(),
                onStartEdit = { editingKey = true },
                onDoneEdit = {
                    editingKey = false
                    draft.saveApiKey(VoiceBackend.XAI, cfg.xAiKey)
                },
                onRemove = {
                    draft.removeApiKey(VoiceBackend.XAI)
                    editingKey = true
                },
                onChange = {
                    editingKey = true
                    draft.current = cfg.copy(xAiKey = it.trim())
                    draft.voiceWarning = null
                },
            )
        }

        VoiceBackend.CUSTOM -> {
            Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Field("WebSocket URL (wss://)", cfg.endpoint, type = KeyboardType.Uri) {
                    draft.current = cfg.copy(endpoint = it.trim())
                }
                Field("Model ID", cfg.model) {
                    draft.current = cfg.copy(model = it.trim())
                }
                Field("API key (optional)", cfg.customKey, secret = true) {
                    draft.current = cfg.copy(customKey = it.trim())
                }
            }
        }
    }

    draft.voiceWarning?.let {
        Text(it, color = ink.fail, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp))
    }

    // Model row appears only once authenticated (matching Floating Ink & real app)
    if (cfg.voiceBackend != VoiceBackend.CUSTOM && cfg.isVoiceReady()) {
        val activeModel = when (cfg.voiceBackend) {
            VoiceBackend.OPENAI -> cfg.openAiModel
            VoiceBackend.XAI -> cfg.xAiModel
            VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> cfg.model
        }
        val selectedLabel = draft.discoveredModels.firstOrNull { it.id == activeModel }?.displayName ?: activeModel

        HorizontalDivider(color = ink.line)
        if (showManualModel) {
            Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("Custom model ID", activeModel) {
                    draft.current = when (cfg.voiceBackend) {
                        VoiceBackend.OPENAI -> cfg.copy(openAiModel = it.trim())
                        VoiceBackend.XAI -> cfg.copy(xAiModel = it.trim())
                        VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> cfg.copy(model = it.trim())
                    }
                }
                TextButton(onClick = { showManualModel = false }) { Text("Choose from list", color = ink.assistant) }
            }
        } else {
            Box {
                SettingsRow(
                    title = "Model",
                    subtitle = if (selectedLabel != activeModel) activeModel else null,
                    value = if (draft.modelsLoading && draft.discoveredModels.isEmpty()) "Loading…" else selectedLabel,
                    valueMono = selectedLabel == activeModel,
                    showChevron = true,
                    onClick = {
                        modelMenu = true
                        if (draft.discoveredModels.isEmpty() && !draft.modelsLoading) draft.refreshModels()
                    },
                )
                DropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }) {
                    if (draft.modelsLoading) {
                        DropdownMenuItem(text = { Text("Loading available models…") }, enabled = false, onClick = {})
                    } else if (draft.discoveredModels.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text(draft.modelsError ?: "No models found") },
                            enabled = false,
                            onClick = {},
                        )
                    } else {
                        draft.discoveredModels.forEach { model ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            model.displayName,
                                            fontWeight = if (model.id == activeModel) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (model.id == activeModel) ink.assistant else ink.ink,
                                        )
                                        if (model.displayName != model.id) {
                                            Text(model.id, fontFamily = FloatingInkCode, fontSize = 12.sp, color = ink.soft)
                                        }
                                    }
                                },
                                onClick = {
                                    draft.selectModel(model.id)
                                    modelMenu = false
                                },
                            )
                        }
                    }
                    HorizontalDivider(color = ink.line)
                    DropdownMenuItem(
                        text = { Text("Refresh list") },
                        onClick = {
                            draft.refreshModels()
                            modelMenu = false
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Custom model ID…") },
                        onClick = {
                            modelMenu = false
                            showManualModel = true
                        },
                    )
                }
            }
        }
    }

    // Provider-specific voice output controls (exposed once configured)
    if (cfg.isVoiceReady()) {
        VoiceOutputOptions(draft = draft)
    }
}

@Composable
private fun VoiceOutputOptions(draft: PreferencesDraft) {
    val ink = LocalFloatingInk.current
    val cfg = draft.current
    var genderMenu by remember(cfg.voiceBackend) { mutableStateOf(false) }
    var voiceMenu by remember(cfg.voiceBackend) { mutableStateOf(false) }
    var langMenu by remember(cfg.voiceBackend) { mutableStateOf(false) }
    var speedMenu by remember(cfg.voiceBackend) { mutableStateOf(false) }

    val genderLabel = when (cfg.voiceGender) {
        VoiceGender.ALL -> "All"
        VoiceGender.FEMALE -> "Female"
        VoiceGender.MALE -> "Male"
    }
    HorizontalDivider(color = ink.line)
    Box {
        SettingsRow(
            title = "Gender",
            value = genderLabel,
            showChevron = true,
            onClick = { genderMenu = true },
        )
        DropdownMenu(expanded = genderMenu, onDismissRequest = { genderMenu = false }) {
            listOf(
                VoiceGender.ALL to "All",
                VoiceGender.FEMALE to "Female",
                VoiceGender.MALE to "Male",
            ).forEach { (gender, label) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            label,
                            fontWeight = if (cfg.voiceGender == gender) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (cfg.voiceGender == gender) ink.assistant else ink.ink,
                        )
                    },
                    onClick = {
                        draft.selectVoiceGender(gender)
                        genderMenu = false
                    },
                )
            }
        }
    }

    when (cfg.voiceBackend) {
        VoiceBackend.GEMINI, VoiceBackend.CUSTOM -> {
            val allVoices = if (cfg.voiceBackend == VoiceBackend.GEMINI) {
                draft.discoveredGeminiVoices.ifEmpty { ModelCatalog.GEMINI_DEFAULT_VOICES }
            } else {
                ModelCatalog.GEMINI_DEFAULT_VOICES
            }
            val voices = ModelCatalog.filterVoices(allVoices, cfg.voiceGender)
            val selectedVoice = allVoices.firstOrNull { it.id.equals(cfg.geminiVoice, ignoreCase = true) }
            val voiceDisplay = when {
                cfg.geminiVoice.isBlank() -> "Default"
                selectedVoice != null -> selectedVoice.label
                else -> cfg.geminiVoice
            }
            HorizontalDivider(color = ink.line)
            Box {
                VoicePickerRow(
                    subtitle = selectedVoice?.detail?.takeIf { it.isNotBlank() },
                    value = if (draft.voicesLoading && cfg.geminiVoice.isBlank()) "Loading…" else voiceDisplay,
                    previewState = draft.voicePreviewState,
                    previewEnabled = !LiveSessionManager.isActive,
                    onOpenPicker = { voiceMenu = true },
                    onTogglePreview = { draft.toggleVoicePreview(voiceDisplay) },
                )
                DropdownMenu(
                    expanded = voiceMenu,
                    onDismissRequest = { voiceMenu = false },
                    modifier = Modifier.heightIn(max = 360.dp),
                ) {
                    if (cfg.voiceGender == VoiceGender.ALL) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Default",
                                    fontWeight = if (cfg.geminiVoice.isBlank()) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (cfg.geminiVoice.isBlank()) ink.assistant else ink.ink,
                                )
                            },
                            onClick = {
                                draft.selectGeminiVoice("")
                                voiceMenu = false
                            },
                        )
                    }
                    voices.forEach { option ->
                        val active = cfg.geminiVoice.equals(option.id, ignoreCase = true)
                        DropdownMenuItem(
                            text = {
                                VoiceOptionMenuLabel(option = option, selected = active)
                            },
                            onClick = {
                                draft.selectGeminiVoice(option.id)
                                voiceMenu = false
                            },
                        )
                    }
                    if (cfg.voiceBackend == VoiceBackend.GEMINI) {
                        HorizontalDivider(color = ink.line)
                        DropdownMenuItem(
                            text = { Text("Refresh list") },
                            onClick = {
                                draft.refreshGeminiVoices()
                                voiceMenu = false
                            },
                        )
                    }
                }
            }

            if (GeminiLive.supportsLanguageCode(cfg.model)) {
                val selectedLang = ModelCatalog.GEMINI_LANGUAGES.firstOrNull {
                    it.code.equals(cfg.geminiLanguageCode, ignoreCase = true)
                }
                HorizontalDivider(color = ink.line)
                Box {
                    SettingsRow(
                        title = "Language / accent",
                        value = selectedLang?.label ?: cfg.geminiLanguageCode.ifBlank { "Auto" },
                        showChevron = true,
                        onClick = { langMenu = true },
                    )
                    DropdownMenu(
                        expanded = langMenu,
                        onDismissRequest = { langMenu = false },
                        modifier = Modifier.heightIn(max = 360.dp),
                    ) {
                        ModelCatalog.GEMINI_LANGUAGES.forEach { lang ->
                            val active = cfg.geminiLanguageCode.equals(lang.code, ignoreCase = true)
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            lang.label,
                                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (active) ink.assistant else ink.ink,
                                        )
                                        if (lang.code.isNotBlank()) {
                                            Text(lang.code, fontFamily = FloatingInkCode, fontSize = 12.sp, color = ink.soft)
                                        }
                                    }
                                },
                                onClick = {
                                    draft.selectGeminiLanguage(lang.code)
                                    langMenu = false
                                },
                            )
                        }
                    }
                }
            }

            if (GeminiLive.supportsAffectiveDialog(cfg.model)) {
                HorizontalDivider(color = ink.line)
                SettingsRow(
                    title = "Affective dialog",
                    subtitle = "Adapt tone and emotion on Gemini 2.5 Live",
                    trailing = {
                        Switch(
                            checked = cfg.geminiAffectiveDialog,
                            onCheckedChange = draft::setGeminiAffectiveDialog,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = ink.onInk,
                                checkedTrackColor = ink.ink,
                            ),
                        )
                    },
                )
            }
        }

        VoiceBackend.OPENAI -> {
            val voices = ModelCatalog.filterVoices(ModelCatalog.OPENAI_VOICES, cfg.voiceGender)
            val selectedVoice = ModelCatalog.OPENAI_VOICES.firstOrNull {
                it.id.equals(cfg.openAiVoice, ignoreCase = true)
            }
            HorizontalDivider(color = ink.line)
            Box {
                val openAiDisplay = selectedVoice?.label ?: cfg.openAiVoice
                VoicePickerRow(
                    subtitle = selectedVoice?.detail?.takeIf { it.isNotBlank() },
                    value = openAiDisplay,
                    previewState = draft.voicePreviewState,
                    previewEnabled = !LiveSessionManager.isActive,
                    onOpenPicker = { voiceMenu = true },
                    onTogglePreview = { draft.toggleVoicePreview(openAiDisplay) },
                )
                DropdownMenu(
                    expanded = voiceMenu,
                    onDismissRequest = { voiceMenu = false },
                    modifier = Modifier.heightIn(max = 360.dp),
                ) {
                    voices.forEach { option ->
                        val active = cfg.openAiVoice.equals(option.id, ignoreCase = true)
                        DropdownMenuItem(
                            text = { VoiceOptionMenuLabel(option = option, selected = active) },
                            onClick = {
                                draft.selectOpenAiVoice(option.id)
                                voiceMenu = false
                            },
                        )
                    }
                }
            }

            val speedLabel = ModelCatalog.OPENAI_SPEEDS.firstOrNull {
                kotlin.math.abs(it.first - cfg.openAiSpeed) < 0.02f
            }?.second ?: "%.2f×".format(cfg.openAiSpeed)
            HorizontalDivider(color = ink.line)
            Box {
                SettingsRow(
                    title = "Speech speed",
                    value = speedLabel,
                    showChevron = true,
                    onClick = { speedMenu = true },
                )
                DropdownMenu(
                    expanded = speedMenu,
                    onDismissRequest = { speedMenu = false },
                ) {
                    ModelCatalog.OPENAI_SPEEDS.forEach { (value, label) ->
                        val active = kotlin.math.abs(value - cfg.openAiSpeed) < 0.02f
                        DropdownMenuItem(
                            text = {
                                Text(
                                    label,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) ink.assistant else ink.ink,
                                )
                            },
                            onClick = {
                                draft.selectOpenAiSpeed(value)
                                speedMenu = false
                            },
                        )
                    }
                }
            }
        }

        VoiceBackend.XAI -> {
            val voices = ModelCatalog.filterVoices(ModelCatalog.XAI_VOICES, cfg.voiceGender)
            val selectedVoice = ModelCatalog.XAI_VOICES.firstOrNull {
                it.id.equals(cfg.xAiVoice, ignoreCase = true)
            }
            HorizontalDivider(color = ink.line)
            Box {
                val xaiDisplay = selectedVoice?.label ?: cfg.xAiVoice
                VoicePickerRow(
                    subtitle = selectedVoice?.detail?.takeIf { it.isNotBlank() },
                    value = xaiDisplay,
                    previewState = draft.voicePreviewState,
                    previewEnabled = !LiveSessionManager.isActive,
                    onOpenPicker = { voiceMenu = true },
                    onTogglePreview = { draft.toggleVoicePreview(xaiDisplay) },
                )
                DropdownMenu(
                    expanded = voiceMenu,
                    onDismissRequest = { voiceMenu = false },
                ) {
                    voices.forEach { option ->
                        val active = cfg.xAiVoice.equals(option.id, ignoreCase = true)
                        DropdownMenuItem(
                            text = { VoiceOptionMenuLabel(option = option, selected = active) },
                            onClick = {
                                draft.selectXaiVoice(option.id)
                                voiceMenu = false
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoicePickerRow(
    subtitle: String?,
    value: String,
    previewState: VoicePreviewState?,
    previewEnabled: Boolean,
    onOpenPicker: () -> Unit,
    onTogglePreview: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    val isPreviewing = previewState != null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onOpenPicker)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Voice",
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = ink.ink,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 14.sp,
                        lineHeight = 19.5.sp,
                        color = ink.soft,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = value,
                fontSize = 16.sp,
                color = ink.soft,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("⌄", color = ink.soft, fontSize = 15.sp)
        }
        Surface(
            onClick = onTogglePreview,
            enabled = previewEnabled || isPreviewing,
            shape = RoundedCornerShape(999.dp),
            color = if (isPreviewing) ink.ink else ink.wash,
            border = BorderStroke(1.dp, if (isPreviewing) ink.ink else ink.line),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (previewState == VoicePreviewState.CONNECTING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(13.dp),
                        strokeWidth = 2.dp,
                        color = ink.onInk,
                    )
                }
                Text(
                    text = when (previewState) {
                        VoicePreviewState.CONNECTING -> "Stop"
                        VoicePreviewState.PLAYING -> "■ Stop"
                        null -> "▶ Preview"
                    },
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = when {
                        isPreviewing -> ink.onInk
                        previewEnabled -> ink.ink
                        else -> ink.soft
                    },
                )
            }
        }
    }
}

@Composable
private fun VoiceOptionMenuLabel(option: VoiceOption, selected: Boolean) {
    val ink = LocalFloatingInk.current
    Column {
        Text(
            option.label,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) ink.assistant else ink.ink,
        )
        if (option.detail.isNotBlank()) {
            Text(option.detail, fontSize = 12.sp, color = ink.soft)
        }
    }
}

@Composable
private fun ApiKeyRow(
    label: String,
    keyValue: String,
    isPersisted: Boolean,
    editing: Boolean,
    onStartEdit: () -> Unit,
    onDoneEdit: () -> Unit,
    onRemove: () -> Unit,
    onChange: (String) -> Unit,
) {
    val ink = LocalFloatingInk.current
    var menu by remember { mutableStateOf(false) }
    if (!editing && keyValue.isNotBlank()) {
        Box {
            SettingsRow(
                title = label,
                subtitle = if (isPersisted) "Encrypted on this phone" else "Unsaved changes",
                value = if (isPersisted) "Saved" else "Unsaved",
                valueColor = if (isPersisted) ink.read else ink.soft,
                lampColor = if (isPersisted) ink.lamp else null,
                showChevron = true,
                onClick = { menu = true },
            )
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Replace API key") }, onClick = { menu = false; onStartEdit() })
                DropdownMenuItem(text = { Text("Remove key", color = ink.fail) }, onClick = { menu = false; onRemove() })
            }
        }
    } else {
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Field(label, keyValue, secret = true, edit = onChange)
            if (keyValue.isNotBlank()) {
                TextButton(onClick = onDoneEdit) { Text("Done", color = ink.assistant) }
            }
        }
    }
}

@Composable
internal fun DisplayThemePanel(draft: PreferencesDraft) {
    val ink = LocalFloatingInk.current
    var menu by remember { mutableStateOf(false) }
    val currentMode = draft.current.themeMode
    val options = listOf(
        ThemeMode.SYSTEM to "Follow system",
        ThemeMode.LIGHT to "Light",
        ThemeMode.DARK to "Dark",
    )
    val label = options.first { it.first == currentMode }.second

    SectionHeading("Display")
    Box {
        SettingsRow(
            title = "Theme",
            subtitle = "White paper in Light, luminous ink on black water in Dark",
            value = label,
            showChevron = true,
            onClick = { menu = true },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            options.forEach { (mode, text) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text,
                            fontWeight = if (currentMode == mode) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (currentMode == mode) ink.assistant else ink.ink,
                        )
                    },
                    onClick = {
                        menu = false
                        draft.selectThemeMode(mode)
                    },
                )
            }
        }
    }
}

@Composable
internal fun DefaultAssistantPanel(
    isAssistant: Boolean,
    chooseAssistant: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    SectionHeading("Default assistant")
    if (isAssistant) {
        SettingsRow(
            title = "Digital assistant",
            subtitle = "Tap to open Android Default apps",
            value = "Active",
            valueColor = ink.read,
            lampColor = ink.lamp,
            onClick = chooseAssistant,
        )
    } else {
        Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Hint("Opens Android’s Default apps settings so you can choose Real Assistant.")
            PillButton("Set as default assistant", onClick = chooseAssistant)
        }
    }
}

@Composable
internal fun AndroidControlPanel(
    draft: PreferencesDraft,
    screenControlEnabled: Boolean,
    openAccessibilitySettings: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    val cfg = draft.current
    var showAppAccessDialog by remember { mutableStateOf(false) }

    val blockedCount = cfg.screenBlockedPackages.size
    val allowedCount = cfg.screenAllowedPackages.size
    val rulesSummary = when {
        blockedCount == 0 && allowedCount == 0 -> "Default"
        blockedCount > 0 && allowedCount > 0 -> "$blockedCount blocked, $allowedCount allowed"
        blockedCount > 0 -> "$blockedCount blocked"
        else -> "$allowedCount allowed"
    }

    SectionHeading("Android control")
    SettingsRow(
        title = "Screen interaction",
        subtitle = if (screenControlEnabled) {
            "Can launch apps, read visible controls, tap, scroll, and type"
        } else {
            "App launching, timers, and media work now. Enable Accessibility to interact inside apps."
        },
        value = if (screenControlEnabled) "Active" else "Enable",
        valueColor = if (screenControlEnabled) ink.read else ink.assistant,
        lampColor = if (screenControlEnabled) ink.lamp else null,
        onClick = openAccessibilitySettings,
    )
    if (!screenControlEnabled) {
        Hint("F-Droid / sideloaded install: if Android greys out the toggle, open App info → ⋮ → Allow restricted settings first.")
    }
    HorizontalDivider(color = ink.line)
    SettingsRow(
        title = "App access rules",
        subtitle = "Block extra apps or allow specific apps for Screen Control. System settings and credential managers stay protected.",
        value = rulesSummary,
        showChevron = true,
        onClick = {
            draft.loadInstalledApps()
            showAppAccessDialog = true
        },
    )

    if (showAppAccessDialog) {
        ScreenAppRulesDialog(
            draft = draft,
            onDismiss = { showAppAccessDialog = false },
        )
    }
}

@Composable
private fun ScreenAppRulesDialog(
    draft: PreferencesDraft,
    onDismiss: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    val cfg = draft.current
    val policy = cfg.screenAppPolicy()
    var query by remember { mutableStateOf("") }

    val mergedApps = remember(draft.installedApps, cfg.screenBlockedPackages, cfg.screenAllowedPackages) {
        val byPkg = LinkedHashMap<String, InstalledAppEntry>()
        for (app in draft.installedApps) byPkg[app.packageName] = app
        for (pkg in (cfg.screenBlockedPackages + cfg.screenAllowedPackages).sorted()) {
            if (pkg !in byPkg && !ScreenSafety.isAlwaysBlockedPackage(pkg)) {
                byPkg[pkg] = InstalledAppEntry(label = pkg, packageName = pkg)
            }
        }
        byPkg.values.sortedWith(
            compareBy<InstalledAppEntry> { entry ->
                when (ScreenSafety.evaluatePackage(entry.packageName, policy)) {
                    ScreenPackageDecision.BLOCKED_BY_USER -> 0
                    ScreenPackageDecision.ALLOWED_BY_USER -> 1
                    ScreenPackageDecision.BLOCKED_BY_DEFAULT -> 2
                    ScreenPackageDecision.ALLOWED_BY_DEFAULT -> 3
                    ScreenPackageDecision.ALWAYS_BLOCKED -> 4
                }
            }.thenBy { it.label.lowercase() }.thenBy { it.packageName },
        )
    }

    val trimmedQuery = query.trim().lowercase()
    val visibleApps = remember(mergedApps, trimmedQuery) {
        val filtered = if (trimmedQuery.isEmpty()) mergedApps
        else mergedApps.filter {
            it.label.lowercase().contains(trimmedQuery) || it.packageName.contains(trimmedQuery)
        }
        val canAddCustomPkg = trimmedQuery.isNotEmpty() &&
            ScreenSafety.isValidPackageName(trimmedQuery) &&
            !ScreenSafety.isAlwaysBlockedPackage(trimmedQuery) &&
            mergedApps.none { it.packageName == trimmedQuery }
        if (canAddCustomPkg) {
            listOf(InstalledAppEntry(label = "Custom package", packageName = trimmedQuery)) + filtered
        } else {
            filtered
        }
    }

    val hasOverrides = cfg.screenBlockedPackages.isNotEmpty() || cfg.screenAllowedPackages.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Screen Control app rules") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint("Tap any app to switch between Default, Blocked, or Allowed, or type an exact package name to add a non-launcher app. System settings, permission dialogs, and Real Assistant are always blocked.")
                Field("Filter apps or enter package name", query) { query = it }
                if (draft.installedAppsLoading && mergedApps.isEmpty()) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.4.dp, color = ink.ink)
                    }
                } else if (visibleApps.isEmpty()) {
                    Hint(if (trimmedQuery.isEmpty()) "No launchable user apps found." else "No matching apps.")
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    ) {
                        items(visibleApps, key = { it.packageName }) { app ->
                            val decision = ScreenSafety.evaluatePackage(app.packageName, policy)
                            var ruleMenu by remember(app.packageName) { mutableStateOf(false) }
                            val statusLabel = when (decision) {
                                ScreenPackageDecision.BLOCKED_BY_USER -> "Blocked"
                                ScreenPackageDecision.ALLOWED_BY_USER -> "Allowed"
                                ScreenPackageDecision.BLOCKED_BY_DEFAULT -> "Blocked (default)"
                                ScreenPackageDecision.ALLOWED_BY_DEFAULT -> "Default"
                                ScreenPackageDecision.ALWAYS_BLOCKED -> "Always blocked"
                            }
                            val statusColor = when (decision) {
                                ScreenPackageDecision.BLOCKED_BY_USER,
                                ScreenPackageDecision.ALWAYS_BLOCKED,
                                -> ink.fail
                                ScreenPackageDecision.ALLOWED_BY_USER -> ink.read
                                ScreenPackageDecision.BLOCKED_BY_DEFAULT -> ink.write
                                ScreenPackageDecision.ALLOWED_BY_DEFAULT -> ink.soft
                            }
                            Box {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { ruleMenu = true }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = ink.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = app.packageName,
                                            fontSize = 11.5.sp,
                                            fontFamily = FloatingInkCode,
                                            color = ink.soft,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = statusLabel,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = statusColor,
                                    )
                                }
                                DropdownMenu(expanded = ruleMenu, onDismissRequest = { ruleMenu = false }) {
                                    val defaultText = if (ScreenSafety.isDefaultSensitivePackage(app.packageName)) {
                                        "Default (blocked)"
                                    } else {
                                        "Default (allowed)"
                                    }
                                    DropdownMenuItem(
                                        text = { Text(defaultText) },
                                        onClick = {
                                            ruleMenu = false
                                            draft.setScreenAppOverride(app.packageName, ScreenAppOverride.DEFAULT)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Block Screen Control", color = ink.fail) },
                                        onClick = {
                                            ruleMenu = false
                                            draft.setScreenAppOverride(app.packageName, ScreenAppOverride.BLOCK)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Allow Screen Control", color = ink.read) },
                                        onClick = {
                                            ruleMenu = false
                                            draft.setScreenAppOverride(app.packageName, ScreenAppOverride.ALLOW)
                                        },
                                    )
                                }
                            }
                            HorizontalDivider(color = ink.line)
                        }
                    }
                }
            }
        },
        dismissButton = if (hasOverrides) {
            {
                TextButton(onClick = draft::clearScreenAppOverrides) {
                    Text("Reset all", color = ink.fail)
                }
            }
        } else null,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
internal fun HistorySettingsPanel(
    draft: PreferencesDraft,
    historyCount: Int,
    onClearHistory: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    val cfg = draft.current
    var retainMenu by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var pendingRetentionDays by remember { mutableStateOf<Int?>(null) }
    var confirmRetentionPrune by remember { mutableStateOf(false) }
    var pendingPruneCount by remember { mutableIntStateOf(0) }
    val retainOptions = listOf(
        7 to "7 days",
        30 to "30 days",
        90 to "90 days",
        null to "Until deleted",
    )
    val retainLabel = retainOptions.firstOrNull { it.first == cfg.historyRetentionDays }?.second
        ?: "${cfg.historyRetentionDays} days"

    SectionHeading("History")
    SettingsRow(
        title = "Save conversations on device",
        subtitle = "Encrypted transcripts and tool calls only — never audio",
        onClick = { draft.setSaveHistory(!cfg.saveHistory) },
        trailing = {
            Switch(
                checked = cfg.saveHistory,
                onCheckedChange = { draft.setSaveHistory(it) },
                colors = SwitchDefaults.colors(
                    checkedTrackColor = ink.assistant,
                    checkedThumbColor = ink.onInk,
                ),
            )
        },
    )
    if (cfg.saveHistory) {
        HorizontalDivider(color = ink.line)
        Box {
            SettingsRow(
                title = "Keep for",
                subtitle = "Up to 200 recent conversations kept on this phone",
                value = retainLabel,
                showChevron = true,
                onClick = { retainMenu = true },
            )
            DropdownMenu(expanded = retainMenu, onDismissRequest = { retainMenu = false }) {
                retainOptions.forEach { (days, label) ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                label,
                                fontWeight = if (cfg.historyRetentionDays == days) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (cfg.historyRetentionDays == days) ink.assistant else ink.ink,
                            )
                        },
                        onClick = {
                            retainMenu = false
                            val pruned = draft.countConversationsPrunedBy(days)
                            if (pruned > 0) {
                                pendingRetentionDays = days
                                pendingPruneCount = pruned
                                confirmRetentionPrune = true
                            } else {
                                draft.setHistoryRetention(days)
                            }
                        },
                    )
                }
            }
        }
    }
    HorizontalDivider(color = ink.line)
    SettingsRow(
        title = "Clear history",
        subtitle = if (historyCount == 0) "No saved conversations" else "$historyCount saved on this phone",
        value = if (historyCount > 0) "Delete all" else null,
        valueColor = ink.fail,
        enabled = historyCount > 0,
        onClick = { confirmClear = true },
    )

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear all history?") },
            text = { Text("Delete all $historyCount saved conversations and their marbling prints from this phone?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    onClearHistory()
                }) { Text("Delete all", color = ink.fail) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }

    if (confirmRetentionPrune) {
        val targetLabel = retainOptions.firstOrNull { it.first == pendingRetentionDays }?.second
            ?: "${pendingRetentionDays} days"
        val plural = if (pendingPruneCount == 1) "" else "s"
        AlertDialog(
            onDismissRequest = { confirmRetentionPrune = false },
            title = { Text("Delete $pendingPruneCount older conversation$plural?") },
            text = {
                Text(
                    "Changing Keep for to $targetLabel will permanently delete $pendingPruneCount older conversation$plural from this phone.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRetentionPrune = false
                    draft.setHistoryRetention(pendingRetentionDays)
                }) { Text("Delete & apply", color = ink.fail) }
            },
            dismissButton = { TextButton(onClick = { confirmRetentionPrune = false }) { Text("Cancel") } },
        )
    }
}

private fun friendlyHostSubtitle(host: T3Host): String {
    val domain = host.endpoint.host.lowercase()
    val via = if (domain.endsWith(".t3coderelay.com") || domain == "t3coderelay.com") "T3 Connect" else host.endpoint.host
    return "$via · linked environments included"
}

@Composable
internal fun HostPanel(draft: PreferencesDraft, openBrowser: (String) -> Unit) {
    val ink = LocalFloatingInk.current
    val hosts = draft.current.hosts
    var removing by remember { mutableStateOf<T3Host?>(null) }
    var renaming by remember { mutableStateOf<T3Host?>(null) }
    var renameText by remember { mutableStateOf("") }

    SectionHeading("T3 Code")
    if (hosts.isEmpty() && !draft.addingHost) {
        Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Hint("Connect T3 Code to check projects and control threads by voice.")
            PillButton("Connect T3 Code", onClick = draft::openPairForm)
        }
    }

    // Observe reactive T3 auth state version so a background 401 updates the host badge live.
    val authVersion = LiveSessionManager.t3AuthVersion
    hosts.forEachIndexed { idx, host ->
        var menuOpen by remember(host.endpoint) { mutableStateOf(false) }
        val needsReconnect = remember(host.endpoint, authVersion) {
            host.endpoint.toString() in RemoteThreads.authRequiredEndpoints
        }
        if (idx > 0) HorizontalDivider(color = ink.line)
        Box {
            SettingsRow(
                title = host.name,
                subtitle = friendlyHostSubtitle(host),
                value = if (needsReconnect) "Reconnect required" else "Paired",
                valueColor = if (needsReconnect) ink.fail else ink.read,
                lampColor = if (needsReconnect) null else ink.lamp,
                showChevron = true,
                enabled = !draft.hostBusy && !draft.addingHost,
                onClick = { menuOpen = true },
            )
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("Rename") },
                    onClick = {
                        menuOpen = false
                        renaming = host
                        renameText = host.name
                    },
                )
                DropdownMenuItem(
                    text = { Text("Reconnect") },
                    onClick = {
                        menuOpen = false
                        draft.reconnectHost(host, openBrowser)
                    },
                )
                DropdownMenuItem(
                    text = { Text("Remove", color = ink.fail) },
                    onClick = {
                        menuOpen = false
                        removing = host
                    },
                )
            }
        }
    }

    if (hosts.isNotEmpty() && !draft.addingHost && !draft.waitingForBrowser) {
        HorizontalDivider(color = ink.line)
        SettingsRow(
            title = "Add another connection",
            subtitle = "Pair another T3 Code host",
            value = "Add",
            valueColor = ink.assistant,
            enabled = !draft.hostBusy,
            onClick = draft::openPairForm,
        )
    }

    if (!draft.addingHost && draft.waitingForBrowser && draft.reconnectingHost != null) {
        HorizontalDivider(color = ink.line)
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.2.dp, color = ink.ink)
                Column(Modifier.weight(1f)) {
                    Text("Reconnecting ${draft.reconnectingHost?.name}…", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = ink.ink)
                    Hint("Approve access in your browser, then return here.")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                draft.hostApprovalUrl?.let { url ->
                    OutlinedButton(onClick = { openBrowser(url) }, shape = RoundedCornerShape(999.dp)) {
                        Text("Open approval page")
                    }
                }
                TextButton(onClick = draft::cancelAuth) { Text("Cancel") }
            }
        }
    }
    if (!draft.addingHost) {
        draft.hostWarning?.let { Text(it, color = ink.fail, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
    }
    if (draft.addingHost) {
        PairForm(draft, openBrowser)
    } else if (draft.hostBusy && draft.reconnectingHost == null) {
        Hint("Updating connection…")
    }

    removing?.let { host ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Disconnect ${host.name}?") },
            text = { Text("Remove this T3 Code connection from your phone and revoke its session?") },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    draft.disconnect(host)
                }) { Text("Remove", color = ink.fail) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }

    renaming?.let { host ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename connection") },
            text = { Field("Name", renameText) { renameText = it } },
            confirmButton = {
                TextButton(
                    onClick = {
                        draft.renameHost(host, renameText)
                        renaming = null
                    },
                    enabled = renameText.isNotBlank(),
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PairForm(draft: PreferencesDraft, openBrowser: (String) -> Unit) {
    val ink = LocalFloatingInk.current
    val url = draft.pairUrl
    var code by remember { mutableStateOf("") }
    val useCode = draft.pairUseCode
    val focus = LocalFocusManager.current
    val enabled = !draft.hostBusy
    val endpoint = remember(url) { runCatching { T3Host.parseEndpoint(url) }.getOrNull() }

    Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (draft.waitingForBrowser) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp, color = ink.ink)
                Column(Modifier.weight(1f)) {
                    Text("Waiting for approval", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = ink.ink)
                    Hint("Approve access in your browser, then return here.")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                draft.hostApprovalUrl?.let { approveUrl ->
                    OutlinedButton(onClick = { openBrowser(approveUrl) }, shape = RoundedCornerShape(999.dp)) {
                        Text("Open approval page")
                    }
                }
                TextButton(onClick = draft::cancelAuth) { Text("Cancel") }
            }
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (useCode) "Sign in with a code" else "Connect T3 Code",
                Modifier.weight(1f),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = ink.ink,
            )
            TextButton(onClick = {
                if (useCode) {
                    draft.pairUseCode = false
                    code = ""
                    draft.hostWarning = null
                } else draft.closePairForm()
            }, enabled = enabled) { Text(if (useCode) "Back" else "Cancel") }
        }
        Hint("Copy the link from T3 Code → Settings → Sharing & access.")
        Field(
            "T3 Connect link",
            url,
            type = KeyboardType.Uri,
            enabled = enabled,
            invalid = url.isNotEmpty() && endpoint == null,
        ) {
            draft.pairUrl = it.trim()
            code = ""
            draft.hostWarning = null
        }
        if (url.isNotEmpty() && endpoint == null) {
            Text("Enter an HTTPS address from T3 Code’s Sharing & access settings.", color = ink.fail, fontSize = 12.5.sp)
        }
        if (useCode) {
            Hint("Create a one-time pairing code in T3 Code → Settings → Sharing & access.")
            Field("Pairing code", code, secret = true, enabled = enabled) {
                code = it.trim()
                draft.hostWarning = null
            }
        }
        draft.hostWarning?.let { Text(it, color = ink.fail, fontSize = 13.sp) }
        PillButton(
            label = when {
                !enabled -> if (useCode) "Connecting…" else "Opening T3…"
                useCode -> "Connect with code"
                else -> "Sign in with T3"
            },
            enabled = enabled && endpoint != null && (!useCode || code.isNotBlank()),
            onClick = {
                focus.clearFocus()
                if (useCode) {
                    draft.pair(url, code)
                    if (draft.hostBusy) code = ""
                } else draft.signInWithBrowser(url, openBrowser)
            },
        )
        if (!useCode) {
            TextButton(
                onClick = {
                    draft.hostWarning = null
                    draft.pairUseCode = true
                },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Use a pairing code", color = ink.assistant) }
        }
    }
}

@Composable
internal fun PillButton(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(999.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = ink.ink,
            contentColor = ink.onInk,
            disabledContainerColor = ink.ink.copy(alpha = 0.32f),
            disabledContentColor = ink.onInk,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
    ) {
        Text(label, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun Field(
    label: String,
    value: String,
    secret: Boolean = false,
    type: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    invalid: Boolean = false,
    edit: (String) -> Unit,
) {
    val ink = LocalFloatingInk.current
    var revealed by remember(label, secret) { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = edit,
        isError = invalid,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = if (secret && !revealed) KeyboardType.Password else type,
        ),
        visualTransformation = if (secret && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (secret && value.isNotEmpty()) {
            {
                TextButton(onClick = { revealed = !revealed }) {
                    Text(if (revealed) "Hide" else "Show", color = ink.assistant)
                }
            }
        } else null,
        shape = RoundedCornerShape(24.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = ink.wash,
            unfocusedContainerColor = ink.wash,
            focusedBorderColor = ink.assistant,
            unfocusedBorderColor = Color.Transparent,
            errorBorderColor = ink.fail,
            focusedTextColor = ink.ink,
            unfocusedTextColor = ink.ink,
        ),
    )
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    val ink = LocalFloatingInk.current
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = ink.wash,
        border = BorderStroke(1.dp, ink.line),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
internal fun Heading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun Hint(text: String) {
    val ink = LocalFloatingInk.current
    Text(text, fontSize = 13.5.sp, lineHeight = 19.sp, color = ink.soft)
}
