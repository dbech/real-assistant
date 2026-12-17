package dev.realassistant.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.realassistant.device.ScreenConfirmationRequest
import dev.realassistant.runtime.ConversationRecord
import dev.realassistant.runtime.HistoryCodec
import dev.realassistant.runtime.TimelineItem
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun HomeHistoryScreen(
    records: List<ConversationRecord>,
    voiceReady: Boolean,
    modelLabel: String,
    liveActive: Boolean,
    onStartOrResumeLive: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleThemeQuick: () -> Unit,
    onOpenReplay: (ConversationRecord) -> Unit,
    onDeleteRecord: (ConversationRecord) -> Unit,
    onRestoreRecord: (ConversationRecord) -> Unit,
    selectedReplay: ConversationRecord? = null,
    pendingUndoRecord: ConversationRecord? = null,
    onConsumePendingUndo: () -> Unit = {},
) {
    val ink = LocalFloatingInk.current
    val foldable = rememberFoldableState()
    var query by remember { mutableStateOf("") }
    val filtered = remember(records, query) { HistoryCodec.search(records, query) }
    val grouped = remember(filtered) { groupByDay(filtered) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val latestOnRestoreRecord by rememberUpdatedState(onRestoreRecord)
    val latestOnConsumePendingUndo by rememberUpdatedState(onConsumePendingUndo)
    var containerLeftPx by remember { mutableFloatStateOf(0f) }
    var containerTopPx by remember { mutableFloatStateOf(0f) }
    var containerWidthPx by remember { mutableFloatStateOf(0f) }
    var containerHeightPx by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(pendingUndoRecord) {
        val deleted = pendingUndoRecord ?: return@LaunchedEffect
        latestOnConsumePendingUndo()
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val res = snackbar.showSnackbar(
                message = "Conversation deleted",
                actionLabel = "Undo",
                duration = SnackbarDuration.Short,
            )
            if (res == SnackbarResult.ActionPerformed) latestOnRestoreRecord(deleted)
        }
    }

    val activeDetail = selectedReplay ?: filtered.firstOrNull()

    Scaffold(
        containerColor = ink.paper,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .onGloballyPositioned { coords ->
                    val pos = coords.positionInWindow()
                    containerLeftPx = pos.x
                    containerTopPx = pos.y
                    containerWidthPx = coords.size.width.toFloat()
                    containerHeightPx = coords.size.height.toFloat()
                },
        ) {
            when (foldable.posture) {
                Posture.TABLETOP -> {
                    val topFrac = foldable.verticalSplitFraction(containerTopPx, containerHeightPx)
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        // Top half (above horizontal hinge): ambient Floating Ink print of live or selected session
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(topFrac)
                                .padding(bottom = HINGE_HALF_CLEARANCE_DP)
                                .clip(RoundedCornerShape(24.dp)),
                        ) {
                            FloatingInkBath(
                                seed = if (liveActive) LiveSessionManager.seed else (activeDetail?.seed ?: 0.72f),
                                items = if (liveActive) LiveSessionManager.items else (activeDetail?.items ?: emptyList()),
                                wet = liveActive,
                                audioEnergy = if (liveActive) LiveSessionManager.audioEnergy else 0f,
                                interactive = false,
                                cameraPosture = Posture.TABLETOP,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = ink.labelBg.copy(alpha = 0.94f),
                                border = BorderStroke(1.5.dp, ink.labelBorder),
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(14.dp),
                            ) {
                                Text(
                                    text = if (liveActive) LiveSessionManager.status else (activeDetail?.title ?: "Real Assistant"),
                                    color = ink.ink,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            }
                        }
                        // Bottom half (below horizontal hinge): 50/50 History list + conversation detail
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight((1f - topFrac).coerceAtLeast(0.32f))
                                .padding(top = HINGE_HALF_CLEARANCE_DP),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            HistoryListPane(
                                modifier = Modifier.weight(0.5f).fillMaxHeight(),
                                query = query,
                                onQueryChange = { query = it },
                                grouped = grouped,
                                voiceReady = voiceReady,
                                modelLabel = modelLabel,
                                liveActive = liveActive,
                                selectedId = activeDetail?.id,
                                onStartOrResumeLive = onStartOrResumeLive,
                                onOpenSettings = onOpenSettings,
                                onToggleThemeQuick = onToggleThemeQuick,
                                onOpenReplay = onOpenReplay,
                                showEmptyCard = false,
                            )
                            Surface(
                                modifier = Modifier.weight(0.5f).fillMaxHeight(),
                                shape = RoundedCornerShape(22.dp),
                                color = ink.wash,
                                border = BorderStroke(1.dp, ink.line),
                            ) {
                                if (activeDetail != null) {
                                    ReplayContentPane(
                                        record = activeDetail,
                                        showBack = false,
                                        showBath = false,
                                        onBack = {},
                                        onDelete = {
                                            onDeleteRecord(activeDetail)
                                            scope.launch {
                                                val res = snackbar.showSnackbar(
                                                    message = "Conversation deleted",
                                                    actionLabel = "Undo",
                                                    duration = SnackbarDuration.Short,
                                                )
                                                if (res == SnackbarResult.ActionPerformed) onRestoreRecord(activeDetail)
                                            }
                                        },
                                    )
                                } else {
                                    EmptyFloatingInkCard(
                                        modifier = Modifier.fillMaxSize(),
                                        voiceReady = voiceReady,
                                        searching = query.isNotBlank(),
                                        onTalk = onStartOrResumeLive,
                                    )
                                }
                            }
                        }
                    }
                }
                Posture.TWO_PANE -> {
                    val leftFrac = foldable.horizontalSplitFraction(containerLeftPx, containerWidthPx)
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        HistoryListPane(
                            modifier = Modifier
                                .weight(leftFrac)
                                .fillMaxHeight()
                                .padding(end = HINGE_HALF_CLEARANCE_DP),
                            query = query,
                            onQueryChange = { query = it },
                            grouped = grouped,
                            voiceReady = voiceReady,
                            modelLabel = modelLabel,
                            liveActive = liveActive,
                            selectedId = activeDetail?.id,
                            onStartOrResumeLive = onStartOrResumeLive,
                            onOpenSettings = onOpenSettings,
                            onToggleThemeQuick = onToggleThemeQuick,
                            onOpenReplay = onOpenReplay,
                            showEmptyCard = false,
                        )
                        Surface(
                            modifier = Modifier
                                .weight((1f - leftFrac).coerceAtLeast(0.32f))
                                .fillMaxHeight()
                                .padding(start = HINGE_HALF_CLEARANCE_DP, top = 4.dp, bottom = 4.dp),
                            shape = RoundedCornerShape(24.dp),
                            color = ink.paper,
                            border = BorderStroke(1.dp, ink.line),
                        ) {
                            if (activeDetail != null) {
                                ReplayContentPane(
                                    record = activeDetail,
                                    showBack = false,
                                    showBath = true,
                                    bathHeight = 250.dp,
                                    onBack = {},
                                    onDelete = {
                                        onDeleteRecord(activeDetail)
                                        scope.launch {
                                            val res = snackbar.showSnackbar(
                                                message = "Conversation deleted",
                                                actionLabel = "Undo",
                                                duration = SnackbarDuration.Short,
                                            )
                                            if (res == SnackbarResult.ActionPerformed) onRestoreRecord(activeDetail)
                                        }
                                    },
                                )
                            } else {
                                EmptyFloatingInkCard(
                                    modifier = Modifier.fillMaxSize(),
                                    voiceReady = voiceReady,
                                    searching = query.isNotBlank(),
                                    onTalk = onStartOrResumeLive,
                                )
                            }
                        }
                    }
                }
                Posture.ONE_PANE -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        HistoryListPane(
                            modifier = Modifier
                                .assistantContent()
                                .fillMaxHeight(),
                            query = query,
                            onQueryChange = { query = it },
                            grouped = grouped,
                            voiceReady = voiceReady,
                            modelLabel = modelLabel,
                            liveActive = liveActive,
                            selectedId = null,
                            onStartOrResumeLive = onStartOrResumeLive,
                            onOpenSettings = onOpenSettings,
                            onToggleThemeQuick = onToggleThemeQuick,
                            onOpenReplay = onOpenReplay,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryListPane(
    modifier: Modifier,
    query: String,
    onQueryChange: (String) -> Unit,
    grouped: List<Pair<String, List<ConversationRecord>>>,
    voiceReady: Boolean,
    modelLabel: String,
    liveActive: Boolean,
    selectedId: String?,
    onStartOrResumeLive: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleThemeQuick: () -> Unit,
    onOpenReplay: (ConversationRecord) -> Unit,
    showEmptyCard: Boolean = true,
) {
    val ink = LocalFloatingInk.current
    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Real Assistant",
                    fontSize = 32.sp,
                    lineHeight = 35.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.95).sp,
                    color = ink.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (voiceReady && modelLabel.isNotBlank() && !liveActive) {
                    Text(
                        text = modelLabel,
                        fontFamily = FloatingInkCode,
                        fontSize = 12.sp,
                        color = ink.soft,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!liveActive) {
                Button(
                    onClick = onStartOrResumeLive,
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ink.ink,
                        contentColor = ink.onInk,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    modifier = Modifier.heightIn(min = 40.dp),
                ) {
                    Text(
                        text = if (voiceReady) "+ New" else "Set up",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            RoundIconChip(
                label = if (ink.isDark) "☀" else "☾",
                onClick = onToggleThemeQuick,
            )
            RoundIconChip(
                label = "⚙",
                onClick = onOpenSettings,
            )
        }

        if (liveActive) {
            Surface(
                onClick = onStartOrResumeLive,
                shape = RoundedCornerShape(18.dp),
                color = ink.cutBg,
                border = BorderStroke(1.dp, ink.you.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
            ) {
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(ink.you),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Active call",
                            color = ink.you,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "${LiveSessionManager.status} · ${formatDuration(LiveSessionManager.elapsedSec)}",
                            color = ink.ink,
                            fontSize = 13.5.sp,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                    Text("Return →", color = ink.you, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            placeholder = { Text("Search transcripts or tools…", color = ink.soft, fontSize = 14.sp) },
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = ink.wash,
                unfocusedContainerColor = ink.wash,
                focusedBorderColor = ink.ink,
                unfocusedBorderColor = ink.line,
                focusedTextColor = ink.ink,
                unfocusedTextColor = ink.ink,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
        )

        if (grouped.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = if (showEmptyCard) Alignment.Center else Alignment.TopStart,
            ) {
                if (showEmptyCard) {
                    EmptyFloatingInkCard(
                        modifier = Modifier.fillMaxWidth(),
                        voiceReady = voiceReady,
                        searching = query.isNotBlank(),
                        onTalk = onStartOrResumeLive,
                    )
                } else {
                    Text(
                        text = if (query.isNotBlank()) {
                            "No matching conversations."
                        } else {
                            "No saved conversations yet."
                        },
                        color = ink.soft,
                        fontSize = 14.5.sp,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 14.dp),
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                grouped.forEach { (dayLabel, list) ->
                    item(key = "hdr-$dayLabel") {
                        Text(
                            text = dayLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ink.soft,
                            modifier = Modifier.padding(top = 12.dp, bottom = 2.dp, start = 4.dp),
                        )
                    }
                    itemsIndexed(list, key = { _, r -> r.id }) { _, rec ->
                        HistorySessionCard(
                            record = rec,
                            selected = rec.id == selectedId,
                            onClick = { onOpenReplay(rec) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HistorySessionCard(
    record: ConversationRecord,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    val timeText = remember(record.startedAtMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(record.startedAtMs))
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = if (selected) ink.wash else ink.paper,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) ink.ink else ink.line),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val thumbShape = RoundedCornerShape(topStart = 7.dp, topEnd = 14.dp, bottomEnd = 14.dp, bottomStart = 7.dp)
            Box(
                modifier = Modifier
                    .size(width = 74.dp, height = 92.dp)
                    .clip(thumbShape),
            ) {
                FloatingInkBath(
                    seed = record.seed,
                    items = record.items,
                    wet = false,
                    interactive = false,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxHeight()
                        .width(10.dp)
                        .background(if (ink.isDark) Color(0xFF2B3350) else ink.ink),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = record.title,
                        fontSize = 17.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.2).sp,
                        color = ink.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "$timeText · ${formatDuration(record.durationSec)}",
                        fontSize = 13.5.sp,
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        color = ink.soft,
                    )
                }
                Text(
                    text = record.snippet(),
                    fontSize = 14.sp,
                    lineHeight = 19.5.sp,
                    color = ink.soft,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    if (record.readCount == 0 && record.writeCount == 0 && record.errorCount == 0) {
                        Text("Talk only", fontSize = 11.sp, color = ink.soft)
                    } else {
                        if (record.readCount > 0) {
                            TinyBadge("${record.readCount} read", ink.read, ink.wash)
                        }
                        if (record.writeCount > 0) {
                            TinyBadge("${record.writeCount} sent", ink.write, ink.writeWash)
                        }
                        if (record.errorCount > 0) {
                            TinyBadge("${record.errorCount} failed", ink.fail, ink.failSheet)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TinyBadge(text: String, fg: Color, bg: Color) {
    Surface(shape = RoundedCornerShape(6.dp), color = bg) {
        Text(
            text = text,
            fontFamily = FloatingInkCode,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun EmptyFloatingInkCard(
    modifier: Modifier,
    voiceReady: Boolean,
    searching: Boolean = false,
    onTalk: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        FloatingInkBath(
            seed = 0.72f,
            items = emptyList(),
            wet = false,
            interactive = false,
            modifier = Modifier
                .size(width = 160.dp, height = 110.dp)
                .clip(RoundedCornerShape(22.dp)),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = when {
                searching -> "No matching conversations"
                voiceReady -> "Every conversation leaves its own print"
                else -> "Connect a voice model to begin"
            },
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = ink.ink,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                searching -> "Try searching by thread title, tool name, or what was said."
                else -> "Transcripts and every T3 tool call stay encrypted on this phone — never audio."
            },
            fontSize = 13.5.sp,
            color = ink.soft,
        )
        if (!searching && !voiceReady) {
            Spacer(Modifier.height(14.dp))
            OutlinedButton(onClick = onTalk) { Text("Set up voice") }
        }
    }
}

@Immutable
private data class LiveBathUiState(
    val seed: Float,
    val items: List<TimelineItem>,
    val active: Boolean,
    val phase: LivePhase,
    val status: String,
    val statusSubtitle: String,
    val audioEnergy: Float,
    val speaking: Boolean,
    val wipeProgress: Float,
    val elapsedSec: Int,
    val latestSpokenLine: String,
    val camPosture: Posture,
    val focusIdx: Int,
    val showControlsOverlay: Boolean,
)

@Immutable
private data class TranscriptUiState(
    val items: List<TimelineItem>,
    val highlightedIdx: Int,
    val expandedToolId: String?,
    val rawJsonToolIds: Set<String>,
)

@Composable
internal fun LiveSessionScreen(
    phase: LivePhase,
    status: String,
    statusSubtitle: String,
    muted: Boolean,
    speaking: Boolean,
    audioEnergy: Float,
    elapsedSec: Int,
    modelLabel: String,
    seed: Float,
    items: List<TimelineItem>,
    pendingConfirmation: ScreenConfirmationRequest? = null,
    onRespondConfirmation: (ScreenConfirmationRequest, Boolean) -> Unit = { _, _ -> },
    micPermanentlyDenied: Boolean = false,
    onBack: () -> Unit,
    onToggleMute: () -> Unit,
    onEnd: () -> Unit,
    onRetry: () -> Unit,
    onRequestMic: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    val foldable = rememberFoldableState()
    val active = phase == LivePhase.ACTIVE
    val listState = rememberLazyListState()
    var highlightedIdx by remember { mutableIntStateOf(-1) }
    var expandedToolId by remember { mutableStateOf<String?>(null) }
    var rawJsonToolIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var containerLeftPx by remember { mutableFloatStateOf(0f) }
    var containerTopPx by remember { mutableFloatStateOf(0f) }
    var containerWidthPx by remember { mutableFloatStateOf(0f) }
    var containerHeightPx by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()

    val wipeTarget = if (phase == LivePhase.ENDED && items.isNotEmpty()) 1f else 0f
    val wipeProgress by animateFloatAsState(wipeTarget, tween(850), label = "paperLiftWipe")

    val selectedToolIdx = remember(items.toList(), expandedToolId) {
        if (expandedToolId == null) -1
        else items.indexOfFirst { it is TimelineItem.ToolExecution && it.id == expandedToolId }
    }
    val selectedTool = remember(items.toList(), selectedToolIdx) {
        items.getOrNull(selectedToolIdx) as? TimelineItem.ToolExecution
    }
    val latestSpokenLine = remember(items.toList()) {
        items.lastOrNull {
            (it is TimelineItem.AssistantSpeech && it.text.isNotBlank()) ||
                (it is TimelineItem.UserSpeech && it.text.isNotBlank())
        }?.let {
            when (it) {
                is TimelineItem.AssistantSpeech -> it.text.trim()
                is TimelineItem.UserSpeech -> it.text.trim()
                else -> ""
            }
        }.orEmpty()
    }

    // Keep one stable state holder across in-place retries (seed changes) so unkeyed movableContentOf
    // and listState collectors never retain stale holders from a previous session.
    var followBottom by remember { mutableStateOf(true) }
    var userDragging by remember { mutableStateOf(false) }
    var sawUserDrag by remember { mutableStateOf(false) }
    var nextJumpToken by remember { mutableIntStateOf(0) }
    var activeJumpToken by remember { mutableIntStateOf(0) }
    var jumpJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(seed) {
        jumpJob?.cancel()
        jumpJob = null
        followBottom = true
        userDragging = false
        sawUserDrag = false
        activeJumpToken = 0
        highlightedIdx = -1
        expandedToolId = null
        rawJsonToolIds = emptySet()
    }

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    userDragging = true
                    sawUserDrag = true
                    jumpJob?.cancel()
                    jumpJob = null
                    activeJumpToken = 0
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> userDragging = false
            }
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { Triple(userDragging, listState.isScrollInProgress, listState.canScrollForward) }
            .collect { (dragging, scrolling, canForward) ->
                if (dragging && canForward) {
                    followBottom = false
                } else if (!dragging && !scrolling) {
                    // Consume sawUserDrag when the user's scroll settles so an earlier drag above
                    // the bottom cannot later re-arm followBottom on a layout or fold change.
                    if (!canForward && sawUserDrag && activeJumpToken == 0) {
                        followBottom = true
                    }
                    sawUserDrag = false
                }
            }
    }

    val lastItem = items.lastOrNull()
    val lastContentKey = when (lastItem) {
        is TimelineItem.AssistantSpeech -> lastItem.text.length to lastItem.interrupted
        is TimelineItem.UserSpeech -> lastItem.text.length to false
        is TimelineItem.ToolExecution -> lastItem.status.ordinal to (lastItem.resultJson?.length ?: 0)
        is TimelineItem.Interruption -> lastItem.elapsedSec to true
        null -> 0 to false
    }
    LaunchedEffect(
        items.size,
        lastItem?.id,
        lastContentKey,
        pendingConfirmation != null,
        followBottom,
        userDragging,
        activeJumpToken,
        foldable.posture,
    ) {
        if (followBottom && !userDragging && activeJumpToken == 0 && !listState.isScrollInProgress && items.isNotEmpty()) {
            // Pin the very bottom of the growing last item so streaming responses never run off-screen.
            listState.scrollToItem(items.lastIndex, 1_000_000)
        }
    }

    val latestOnBack by rememberUpdatedState(onBack)
    val itemsSnapshot = items.toList()
    fun bathStateFor(camPosture: Posture, focusIdx: Int, showControlsOverlay: Boolean) = LiveBathUiState(
        seed = seed,
        items = itemsSnapshot,
        active = active,
        phase = phase,
        status = status,
        statusSubtitle = statusSubtitle,
        audioEnergy = audioEnergy,
        speaking = speaking,
        wipeProgress = wipeProgress,
        elapsedSec = elapsedSec,
        latestSpokenLine = latestSpokenLine,
        camPosture = camPosture,
        focusIdx = focusIdx,
        showControlsOverlay = showControlsOverlay,
    )
    val transcriptState = TranscriptUiState(
        items = itemsSnapshot,
        highlightedIdx = highlightedIdx,
        expandedToolId = expandedToolId,
        rawJsonToolIds = rawJsonToolIds,
    )

    val liveBath = remember {
        movableContentOf<Modifier, LiveBathUiState> { bathMod, state ->
            val bathInk = LocalFloatingInk.current
            Box(modifier = bathMod.clip(RoundedCornerShape(26.dp))) {
                FloatingInkBath(
                    seed = state.seed,
                    items = state.items,
                    wet = state.active,
                    audioEnergy = state.audioEnergy,
                    speaking = state.speaking,
                    wipeProgress = state.wipeProgress,
                    interactive = state.showControlsOverlay,
                    focusItemIndex = state.focusIdx,
                    cameraPosture = state.camPosture,
                    onTapItem = { idx ->
                        val targetIdx = idx.coerceIn(0, (state.items.lastIndex).coerceAtLeast(0))
                        val isLast = targetIdx == state.items.lastIndex
                        highlightedIdx = targetIdx
                        followBottom = isLast
                        sawUserDrag = false
                        val tapped = state.items.getOrNull(targetIdx)
                        if (tapped is TimelineItem.ToolExecution) {
                            expandedToolId = if (expandedToolId == tapped.id) null else tapped.id
                        }
                        jumpJob?.cancel()
                        val myToken = ++nextJumpToken
                        activeJumpToken = myToken
                        jumpJob = scope.launch {
                            try {
                                listState.animateScrollToItem(targetIdx, if (isLast) 1_000_000 else 0)
                            } finally {
                                if (activeJumpToken == myToken) activeJumpToken = 0
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                if (state.showControlsOverlay) {
                    Surface(
                        onClick = { latestOnBack() },
                        shape = CircleShape,
                        color = bathInk.labelBg.copy(alpha = 0.92f),
                        border = BorderStroke(1.dp, bathInk.line),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(12.dp)
                            .size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                if (state.camPosture == Posture.TWO_PANE) "←" else "⌄",
                                color = bathInk.ink,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = bathInk.labelBg.copy(alpha = 0.92f),
                    border = BorderStroke(1.dp, bathInk.line),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp),
                ) {
                    Text(
                        text = formatDuration(state.elapsedSec),
                        fontSize = if (state.camPosture == Posture.TABLETOP) 27.sp else 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        color = bathInk.ink,
                        modifier = Modifier.padding(
                            horizontal = if (state.camPosture == Posture.TABLETOP) 20.dp else 14.dp,
                            vertical = if (state.camPosture == Posture.TABLETOP) 12.dp else 9.dp,
                        ),
                    )
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = bathInk.labelBg.copy(alpha = 0.95f),
                    border = BorderStroke(1.5.dp, bathInk.labelBorder),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(12.dp),
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 11.dp)) {
                        Text(
                            text = state.status,
                            fontSize = when {
                                state.phase == LivePhase.ERROR -> 16.sp
                                state.camPosture == Posture.TWO_PANE -> 27.sp
                                state.camPosture == Posture.TABLETOP -> 21.sp
                                else -> 20.sp
                            },
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.4).sp,
                            color = if (state.phase == LivePhase.ERROR) bathInk.fail else bathInk.ink,
                            maxLines = if (state.phase == LivePhase.ERROR) 3 else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (state.statusSubtitle.isNotBlank()) {
                            Text(
                                text = state.statusSubtitle,
                                fontSize = if (state.camPosture == Posture.TABLETOP) 18.sp else 14.sp,
                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                color = bathInk.soft,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                // Tabletop: pure glanceable top half with large 39sp latest spoken line!
                if (state.camPosture == Posture.TABLETOP && state.latestSpokenLine.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = bathInk.labelBg.copy(alpha = 0.90f),
                        border = BorderStroke(1.dp, bathInk.line),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 24.dp),
                    ) {
                        Text(
                            text = state.latestSpokenLine,
                            color = bathInk.ink,
                            fontSize = 39.sp,
                            lineHeight = 45.sp,
                            letterSpacing = (-1.0).sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                        )
                    }
                }
            }
        }
    }

    val transcriptList = remember {
        movableContentOf<Modifier, Boolean, TranscriptUiState> { mod, inlineTools, ui ->
            LazyColumn(
                state = listState,
                modifier = mod,
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(ui.items, key = { _, it -> it.id }) { idx, item ->
                    val toolId = (item as? TimelineItem.ToolExecution)?.id
                    TimelineItemRow(
                        item = item,
                        highlighted = idx == ui.highlightedIdx,
                        expanded = toolId != null && toolId == ui.expandedToolId,
                        inlineDetails = inlineTools,
                        showRawJson = toolId != null && toolId in ui.rawJsonToolIds,
                        onToggleExpand = toolId?.let { id ->
                            { expandedToolId = if (expandedToolId == id) null else id }
                        },
                        onSetRawJson = toolId?.let { id ->
                            { raw -> rawJsonToolIds = if (raw) rawJsonToolIds + id else rawJsonToolIds - id }
                        },
                    )
                }
            }
        }
    }

    val confirmationBanner: @Composable () -> Unit = {
        if (pendingConfirmation != null) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = ink.writeWash,
                border = BorderStroke(1.5.dp, ink.writeBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
            ) {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Approve screen action?",
                        color = ink.write,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Allow Real Assistant to ${pendingConfirmation.action.replace('_', ' ')} “${pendingConfirmation.label}” in ${pendingConfirmation.packageName}?",
                        color = ink.ink,
                        fontSize = 13.5.sp,
                        lineHeight = 19.sp,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onRespondConfirmation(pendingConfirmation, false) },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.weight(1f),
                        ) { Text("Deny") }
                        Button(
                            onClick = { onRespondConfirmation(pendingConfirmation, true) },
                            shape = RoundedCornerShape(999.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ink.ink,
                                contentColor = ink.onInk,
                            ),
                            modifier = Modifier.weight(1f),
                        ) { Text("Allow") }
                    }
                }
            }
        }
    }

    val controlsBar: @Composable (Boolean) -> Unit = { stacked ->
        when (phase) {
            LivePhase.ACTIVE -> {
                if (stacked) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedButton(
                            onClick = onBack,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text("History") }
                        Surface(
                            onClick = onToggleMute,
                            shape = RoundedCornerShape(999.dp),
                            color = if (muted) ink.ink else ink.wash,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = if (muted) "Muted" else "Mute",
                                    color = if (muted) ink.onInk else ink.ink,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Button(
                            onClick = onEnd,
                            shape = RoundedCornerShape(999.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ink.ink, contentColor = ink.onInk),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) { Text("End", fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold) }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            onClick = onToggleMute,
                            shape = RoundedCornerShape(28.dp),
                            color = if (muted) ink.ink else ink.wash,
                            modifier = Modifier.heightIn(min = 56.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 24.dp)) {
                                Text(
                                    text = if (muted) "Muted" else "Mute",
                                    color = if (muted) ink.onInk else ink.ink,
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Button(
                            onClick = onEnd,
                            shape = RoundedCornerShape(28.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ink.ink, contentColor = ink.onInk),
                            contentPadding = PaddingValues(horizontal = 30.dp, vertical = 15.dp),
                            modifier = Modifier.heightIn(min = 56.dp),
                        ) { Text("End", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
            LivePhase.NEEDS_SETUP -> {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onOpenSettings, shape = RoundedCornerShape(999.dp), modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                        Text("Set up voice")
                    }
                    TextButton(onClick = onBack) { Text("Close") }
                }
            }
            LivePhase.NEEDS_MIC -> {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onRequestMic, shape = RoundedCornerShape(999.dp), modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                        Text(if (micPermanentlyDenied) "Open app permissions" else "Allow microphone")
                    }
                    TextButton(onClick = onBack) { Text("Close") }
                }
            }
            LivePhase.LOCKED -> {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onRetry, shape = RoundedCornerShape(999.dp), modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                        Text("Try again")
                    }
                    TextButton(onClick = onBack) { Text("Close") }
                }
            }
            LivePhase.ENDED, LivePhase.ERROR, LivePhase.IDLE -> {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onRetry,
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = ink.ink, contentColor = ink.onInk),
                        modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                    ) {
                        Text(
                            text = if (phase == LivePhase.ERROR) "Try again" else "New conversation",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    TextButton(onClick = onBack) { Text("History") }
                    TextButton(onClick = onOpenSettings) { Text("Settings") }
                }
            }
        }
    }

    Surface(color = ink.paper, modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .onGloballyPositioned { coords ->
                    val pos = coords.positionInWindow()
                    containerLeftPx = pos.x
                    containerTopPx = pos.y
                    containerWidthPx = coords.size.width.toFloat()
                    containerHeightPx = coords.size.height.toFloat()
                },
        ) {
            when (foldable.posture) {
                Posture.TABLETOP -> {
                    val topFrac = foldable.verticalSplitFraction(containerTopPx, containerHeightPx)
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        // Top half: glanceable ink + status + 39sp latest line (no buttons crossing hinge!)
                        liveBath(
                            Modifier
                                .fillMaxWidth()
                                .weight(topFrac)
                                .padding(bottom = HINGE_HALF_CLEARANCE_DP),
                            bathStateFor(Posture.TABLETOP, -1, false),
                        )
                        // Bottom half: transcript on left (~74%), controls stacked cleanly on right (~26%)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight((1f - topFrac).coerceAtLeast(0.32f))
                                .padding(top = HINGE_HALF_CLEARANCE_DP),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Column(Modifier.weight(0.72f).fillMaxHeight()) {
                                confirmationBanner()
                                transcriptList(Modifier.weight(1f).fillMaxWidth(), true, transcriptState)
                            }
                            Column(
                                modifier = Modifier.weight(0.28f).fillMaxHeight(),
                                verticalArrangement = Arrangement.Bottom,
                            ) {
                                controlsBar(true)
                            }
                        }
                    }
                }
                Posture.TWO_PANE -> {
                    val leftFrac = foldable.horizontalSplitFraction(containerLeftPx, containerWidthPx)
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        // Left pane: full-height Floating Ink (springs smoothly to 300dp + action inspector when a tool is open!)
                        BoxWithConstraints(
                            modifier = Modifier
                                .weight(leftFrac)
                                .fillMaxHeight()
                                .padding(end = HINGE_HALF_CLEARANCE_DP),
                        ) {
                            val totalH = maxHeight
                            val targetInkH = if (selectedTool != null) minOf(300.dp, totalH * 0.44f) else totalH
                            val animatedInkH by animateDpAsState(
                                targetValue = targetInkH,
                                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 200f),
                                label = "unfoldedInkHeight",
                            )
                            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                liveBath(
                                    Modifier.fillMaxWidth().height(animatedInkH),
                                    bathStateFor(Posture.TWO_PANE, selectedToolIdx, true),
                                )
                                if (selectedTool != null) {
                                    Surface(
                                        shape = RoundedCornerShape(22.dp),
                                        color = ink.wash,
                                        border = BorderStroke(1.dp, ink.line),
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                    ) {
                                        Column(Modifier.fillMaxSize()) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(
                                                        selectedTool.title,
                                                        fontSize = 15.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = ink.ink,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        selectedTool.name,
                                                        fontFamily = FloatingInkCode,
                                                        fontSize = 12.5.sp,
                                                        color = ink.soft,
                                                    )
                                                }
                                                RoundIconChip(label = "✕", onClick = { expandedToolId = null })
                                            }
                                            HorizontalDivider(color = ink.line)
                                            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                                                ToolDetailsDrawer(
                                                    tool = selectedTool,
                                                    isWriteCard = selectedTool.isWrite && selectedTool.status != dev.realassistant.runtime.ToolCallStatus.FAILED,
                                                    showRawJson = selectedTool.id in rawJsonToolIds,
                                                    onSetRawJson = { raw ->
                                                        rawJsonToolIds = if (raw) rawJsonToolIds + selectedTool.id else rawJsonToolIds - selectedTool.id
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Right pane: transcript + approval banner + controls
                        Column(
                            modifier = Modifier
                                .weight((1f - leftFrac).coerceAtLeast(0.32f))
                                .fillMaxHeight()
                                .padding(start = HINGE_HALF_CLEARANCE_DP),
                        ) {
                            if (modelLabel.isNotBlank()) {
                                Text(
                                    text = "Connected to $modelLabel",
                                    fontSize = 12.sp,
                                    color = ink.soft,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                                )
                            }
                            transcriptList(Modifier.weight(1f).fillMaxWidth(), false, transcriptState)
                            confirmationBanner()
                            HorizontalDivider(color = ink.line)
                            controlsBar(false)
                        }
                    }
                }
                Posture.ONE_PANE -> {
                    Column(
                        modifier = Modifier
                            .assistantContent()
                            .align(Alignment.TopCenter)
                            .fillMaxHeight()
                            .padding(top = 8.dp),
                    ) {
                        liveBath(Modifier.fillMaxWidth().height(226.dp), bathStateFor(Posture.ONE_PANE, -1, true))
                        if (modelLabel.isNotBlank()) {
                            Text(
                                text = "Connected to $modelLabel",
                                fontSize = 12.sp,
                                color = ink.soft,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                            )
                        }
                        transcriptList(Modifier.weight(1f).fillMaxWidth(), true, transcriptState)
                        confirmationBanner()
                        HorizontalDivider(color = ink.line)
                        controlsBar(false)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReplayScreen(
    record: ConversationRecord,
    onBack: () -> Unit,
    onDelete: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    Surface(color = ink.paper, modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter,
        ) {
            ReplayContentPane(
                record = record,
                showBack = true,
                onBack = onBack,
                onDelete = onDelete,
                modifier = Modifier.assistantContent().fillMaxHeight(),
            )
        }
    }
}

@Composable
internal fun ReplayContentPane(
    record: ConversationRecord,
    showBack: Boolean,
    onBack: () -> Unit,
    onDelete: () -> Unit,
    showBath: Boolean = true,
    bathHeight: androidx.compose.ui.unit.Dp = 160.dp,
    modifier: Modifier = Modifier,
) {
    val ink = LocalFloatingInk.current
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var highlightedIdx by remember(record.id) { mutableIntStateOf(-1) }
    var expandedToolId by remember(record.id) { mutableStateOf<String?>(null) }
    var rawJsonToolIds by remember(record.id) { mutableStateOf<Set<String>>(emptySet()) }
    var replayJumpJob by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(record.id) {
        replayJumpJob?.cancel()
        replayJumpJob = null
        listState.scrollToItem(0)
    }
    val stamp = remember(record.startedAtMs) {
        SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()).format(Date(record.startedAtMs))
    }

    Column(modifier = modifier.padding(horizontal = if (showBack) 0.dp else 16.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showBack) {
                RoundIconChip(label = "←", onClick = onBack)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = record.title,
                    fontSize = 21.sp,
                    lineHeight = 26.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.42).sp,
                    color = ink.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOfNotNull(
                        "Saved",
                        stamp,
                        formatDuration(record.durationSec),
                        record.modelLabel.takeIf { it.isNotBlank() },
                    ).joinToString(" · "),
                    fontSize = 14.sp,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                    color = ink.soft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = onDelete) {
                Text("Delete", color = ink.fail, fontWeight = FontWeight.SemiBold)
            }
        }

        if (showBath) {
            FloatingInkBath(
                seed = record.seed,
                items = record.items,
                wet = false,
                interactive = true,
                onTapItem = { idx ->
                    val targetIdx = idx.coerceIn(0, (record.items.lastIndex).coerceAtLeast(0))
                    highlightedIdx = targetIdx
                    val tapped = record.items.getOrNull(targetIdx)
                    if (tapped is TimelineItem.ToolExecution) {
                        expandedToolId = if (expandedToolId == tapped.id) null else tapped.id
                    }
                    replayJumpJob?.cancel()
                    replayJumpJob = scope.launch { listState.animateScrollToItem(targetIdx) }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(bathHeight)
                    .clip(RoundedCornerShape(20.dp)),
            )
            Spacer(Modifier.height(10.dp))
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(record.items, key = { _, it -> it.id }) { idx, item ->
                val toolId = (item as? TimelineItem.ToolExecution)?.id
                TimelineItemRow(
                    item = item,
                    highlighted = idx == highlightedIdx,
                    expanded = toolId != null && toolId == expandedToolId,
                    showRawJson = toolId != null && toolId in rawJsonToolIds,
                    onToggleExpand = toolId?.let { id ->
                        { expandedToolId = if (expandedToolId == id) null else id }
                    },
                    onSetRawJson = toolId?.let { id ->
                        { raw -> rawJsonToolIds = if (raw) rawJsonToolIds + id else rawJsonToolIds - id }
                    },
                )
            }
        }
    }
}

@Composable
internal fun RoundIconChip(
    label: String,
    onClick: () -> Unit,
) {
    val ink = LocalFloatingInk.current
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = ink.wash,
        border = BorderStroke(1.dp, ink.line),
        modifier = Modifier.size(40.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, color = ink.ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        }
    }
}

private fun groupByDay(records: List<ConversationRecord>): List<Pair<String, List<ConversationRecord>>> {
    if (records.isEmpty()) return emptyList()
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    val fmt = SimpleDateFormat("EEEE, MMM d", Locale.getDefault())
    fun labelFor(ms: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = ms }
        return when {
            cal.get(Calendar.YEAR) == today.get(Calendar.YEAR) &&
                cal.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR) -> "Today"
            cal.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
                cal.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR) -> "Yesterday"
            else -> fmt.format(Date(ms))
        }
    }
    val map = LinkedHashMap<String, MutableList<ConversationRecord>>()
    for (rec in records) {
        map.getOrPut(labelFor(rec.startedAtMs)) { mutableListOf() }.add(rec)
    }
    return map.entries.map { it.key to it.value }
}
