package dev.realassistant.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.realassistant.runtime.TimelineItem
import dev.realassistant.runtime.ToolCallStatus
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun TimelineItemRow(
    item: TimelineItem,
    highlighted: Boolean = false,
    expanded: Boolean = false,
    inlineDetails: Boolean = true,
    showRawJson: Boolean = false,
    onToggleExpand: (() -> Unit)? = null,
    onSetRawJson: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val ink = LocalFloatingInk.current
    when (item) {
        is TimelineItem.UserSpeech -> {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (highlighted) ink.cutBg else androidx.compose.ui.graphics.Color.Transparent,
                    border = if (highlighted) BorderStroke(1.5.dp, ink.you.copy(alpha = 0.7f)) else null,
                    modifier = Modifier.fillMaxWidth(if (highlighted) 0.88f else 0.84f),
                ) {
                    Text(
                        text = item.text.trim(),
                        color = ink.you,
                        fontSize = 19.5.sp,
                        lineHeight = 27.sp,
                        letterSpacing = (-0.15).sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.End,
                        modifier = if (highlighted) Modifier.padding(horizontal = 12.dp, vertical = 8.dp) else Modifier,
                    )
                }
            }
        }
        is TimelineItem.AssistantSpeech -> {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (highlighted) ink.wash else androidx.compose.ui.graphics.Color.Transparent,
                border = if (highlighted) BorderStroke(1.5.dp, ink.ink.copy(alpha = 0.65f)) else null,
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
            ) {
                Text(
                    text = item.text.trim() + if (item.interrupted) " —" else "",
                    color = ink.ink,
                    fontSize = 19.5.sp,
                    lineHeight = 27.sp,
                    letterSpacing = (-0.15).sp,
                    fontWeight = FontWeight.Normal,
                    modifier = if (highlighted) Modifier.padding(horizontal = 12.dp, vertical = 8.dp) else Modifier,
                )
            }
        }
        is TimelineItem.Interruption -> {
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HorizontalDivider(Modifier.weight(1f), color = ink.you.copy(alpha = 0.28f))
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = ink.cutBg,
                    border = if (highlighted) BorderStroke(1.5.dp, ink.you) else null,
                ) {
                    Text(
                        text = "You cut in · ${formatDuration(item.elapsedSec)}",
                        color = ink.you,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                }
                HorizontalDivider(Modifier.weight(1f), color = ink.you.copy(alpha = 0.28f))
            }
        }
        is TimelineItem.ToolExecution -> {
            ToolExecutionCard(
                tool = item,
                highlighted = highlighted,
                expanded = expanded,
                inlineDetails = inlineDetails,
                showRawJson = showRawJson,
                onToggleExpand = onToggleExpand,
                onSetRawJson = onSetRawJson,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun ToolExecutionCard(
    tool: TimelineItem.ToolExecution,
    highlighted: Boolean,
    expanded: Boolean,
    inlineDetails: Boolean,
    showRawJson: Boolean,
    onToggleExpand: (() -> Unit)?,
    onSetRawJson: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val ink = LocalFloatingInk.current
    var localExpanded by remember(tool.id) { mutableStateOf(tool.status == ToolCallStatus.FAILED) }
    var localRawJson by remember(tool.id) { mutableStateOf(false) }
    val isExpanded = if (onToggleExpand != null) expanded else localExpanded
    val isRaw = if (onSetRawJson != null) showRawJson else localRawJson

    val failed = tool.status == ToolCallStatus.FAILED || tool.status == ToolCallStatus.CANCELLED
    val running = tool.status == ToolCallStatus.RUNNING
    val isWriteCard = tool.isWrite && !failed

    val bgColor = when {
        failed -> ink.failSheet
        isWriteCard -> ink.writeWash
        isExpanded && !inlineDetails -> ink.wash
        else -> ink.paper
    }
    val borderStroke = when {
        highlighted || (isExpanded && !inlineDetails) -> BorderStroke(1.5.dp, ink.ink)
        failed -> BorderStroke(1.dp, ink.failBorder)
        isWriteCard -> BorderStroke(1.dp, ink.writeBorder)
        else -> null
    }
    val blotColor = when {
        failed -> ink.blotFail
        isWriteCard -> ink.blotWrite
        else -> ink.blotRead
    }
    val titleColor = when {
        failed -> ink.fail
        isWriteCard -> ink.write
        else -> ink.ink
    }
    val metaColor = if (isWriteCard) ink.writeSoft else ink.soft
    val shape = RoundedCornerShape(if (isWriteCard || failed || (isExpanded && !inlineDetails)) 16.dp else 12.dp)

    Column(modifier = modifier.fillMaxWidth()) {
        Surface(
            shape = shape,
            color = bgColor,
            border = borderStroke,
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .clickable {
                    if (onToggleExpand != null) onToggleExpand() else localExpanded = !localExpanded
                },
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (isWriteCard || failed || (isExpanded && !inlineDetails)) 14.dp else 4.dp,
                            vertical = if (isWriteCard || failed) 12.dp else 10.dp,
                        ),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(26.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (running) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.2.dp,
                                color = if (tool.isWrite) ink.write else ink.read,
                            )
                        } else {
                            InkBlot(
                                color = blotColor,
                                hollow = failed,
                                seed = (tool.id.hashCode() and 0xFF) / 255f + 0.3f,
                                size = 26.dp,
                            )
                        }
                    }

                    Column(Modifier.weight(1f)) {
                        Text(
                            text = tool.title,
                            color = titleColor,
                            fontSize = if (isWriteCard) 17.5.sp else 16.sp,
                            fontWeight = if (isWriteCard) FontWeight.Bold else FontWeight.SemiBold,
                            letterSpacing = (-0.16).sp,
                            lineHeight = if (isWriteCard) 22.sp else 20.5.sp,
                        )
                        val quote = tool.sentMessage
                        if (isWriteCard && !quote.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = ink.inset,
                                border = BorderStroke(1.dp, ink.writeBorder.copy(alpha = 0.55f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 7.dp),
                            ) {
                                Text(
                                    text = "“$quote”",
                                    color = ink.ink,
                                    fontSize = 17.sp,
                                    lineHeight = 23.5.sp,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                )
                            }
                        }
                        if (failed && !tool.errorMessage.isNullOrBlank()) {
                            Text(
                                text = tool.errorMessage,
                                color = ink.fail,
                                fontSize = 14.5.sp,
                                lineHeight = 20.sp,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = tool.name,
                                fontFamily = FloatingInkCode,
                                fontSize = 12.5.sp,
                                color = metaColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text("·", color = metaColor, fontSize = 13.sp)
                            Text(
                                text = when {
                                    running -> "running…"
                                    tool.durationMs < 1000L -> "${tool.durationMs} ms"
                                    else -> "%.1f s".format(tool.durationMs / 1000.0)
                                },
                                fontSize = 14.sp,
                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                color = metaColor,
                            )
                        }
                    }

                    Text(
                        text = when {
                            !inlineDetails && isExpanded -> "←"
                            isExpanded -> "⌃"
                            else -> "⌄"
                        },
                        color = metaColor,
                        fontSize = 16.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }

                if (inlineDetails) {
                    AnimatedVisibility(
                        visible = isExpanded,
                        enter = expandVertically(),
                        exit = shrinkVertically(),
                    ) {
                        ToolDetailsDrawer(
                            tool = tool,
                            isWriteCard = isWriteCard,
                            showRawJson = isRaw,
                            onSetRawJson = { next ->
                                if (onSetRawJson != null) onSetRawJson(next) else localRawJson = next
                            },
                        )
                    }
                }
            }
        }
        if (!isWriteCard && !failed) {
            HorizontalDivider(color = ink.line, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
internal fun ToolDetailsDrawer(
    tool: TimelineItem.ToolExecution,
    isWriteCard: Boolean,
    showRawJson: Boolean,
    onSetRawJson: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ink = LocalFloatingInk.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember(tool.id) { mutableStateOf(false) }
    val running = tool.status == ToolCallStatus.RUNNING

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(if (isWriteCard) ink.inset.copy(alpha = 0.7f) else ink.wash)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val appAdded = remember(tool.appAddedArgsJson) {
            runCatching { JSONObject(tool.appAddedArgsJson) }.getOrElse { JSONObject() }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Arguments",
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = ink.ink,
            )
            Text(
                text = if (copied) "Copied" else "Copy JSON",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = ink.key,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable {
                        val bundle = JSONObject()
                            .put("name", tool.name)
                            .put("arguments", runCatching { JSONObject(tool.modelArgsJson) }.getOrElse { tool.modelArgsJson })
                            .put("addedByApp", appAdded)
                            .put("result", tool.resultJson?.let { runCatching { JSONObject(it) }.getOrElse { it } } ?: JSONObject.NULL)
                        clipboard.setText(AnnotatedString(bundle.toString(2)))
                        copied = true
                    }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        JsonBlock(prettyJson(tool.modelArgsJson))
        if (appAdded.length() > 0) {
            Text(
                "Added by Real Assistant (idempotency / routing):",
                fontSize = 11.sp,
                color = ink.appAdded,
            )
            JsonBlock(appAdded.toString(2))
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Result",
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = ink.ink,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                MiniToggle("Readable", !showRawJson) { onSetRawJson(false) }
                MiniToggle("JSON", showRawJson) { onSetRawJson(true) }
            }
        }

        val rawRes = tool.resultJson
        if (rawRes.isNullOrBlank()) {
            Text(
                if (running) "Waiting for response…" else "No response body.",
                fontSize = 12.5.sp,
                color = ink.soft,
            )
        } else if (showRawJson) {
            JsonBlock(prettyJson(rawRes))
        } else {
            ReadableJsonResult(rawRes)
        }
    }
}

@Composable
private fun MiniToggle(label: String, selected: Boolean, onClick: () -> Unit) {
    val ink = LocalFloatingInk.current
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (selected) ink.ink else ink.paper,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) ink.onInk else ink.soft,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun JsonBlock(text: String) {
    val ink = LocalFloatingInk.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = ink.paper,
        border = BorderStroke(1.dp, ink.line),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            fontFamily = FloatingInkCode,
            fontSize = 12.5.sp,
            lineHeight = 20.sp,
            color = ink.ink,
            modifier = Modifier.padding(10.dp),
        )
    }
}

@Composable
private fun ReadableJsonResult(rawJson: String) {
    val ink = LocalFloatingInk.current
    val parsed = remember(rawJson) { runCatching { JSONObject(rawJson) }.getOrNull() }
    if (parsed == null) {
        JsonBlock(rawJson)
        return
    }
    if (parsed.optBoolean("isError")) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = ink.failSheet,
            border = BorderStroke(1.dp, ink.failBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = parsed.optString("message").ifBlank { rawJson },
                color = ink.fail,
                fontSize = 12.5.sp,
                modifier = Modifier.padding(10.dp),
            )
        }
        return
    }
    val listPair = remember(parsed) {
        var found: Pair<String, JSONArray>? = null
        val keys = parsed.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val arr = parsed.optJSONArray(k)
            if (arr != null) {
                found = k to arr
                break
            }
        }
        found
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (listPair != null) {
            val (_, arr) = listPair
            if (arr.length() == 0) {
                Text("Empty list.", fontSize = 12.5.sp, color = ink.soft)
            } else {
                val count = arr.length().coerceAtMost(20)
                for (i in 0 until count) {
                    val item = arr.optJSONObject(i)
                    if (item != null) {
                        val heading = item.optString("title")
                            .ifBlank { item.optString("label") }
                            .ifBlank { item.optString("name") }
                            .ifBlank { item.optString("environmentLabel") }
                            .ifBlank { item.optString("id") }
                            .ifBlank { "Item ${i + 1}" }
                        val details = listOfNotNull(
                            item.optString("environmentLabel").takeIf { it.isNotBlank() && it != heading },
                            item.optString("project").takeIf { it.isNotBlank() },
                            item.optString("status").takeIf { it.isNotBlank() },
                            if (item.optBoolean("waitingForInput")) "waiting for input" else null,
                            item.optString("threadId").takeIf { it.isNotBlank() }?.take(12),
                        ).joinToString(" · ")
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = ink.paper,
                            border = BorderStroke(1.dp, ink.line),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                Text(heading, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = ink.ink)
                                if (details.isNotBlank()) {
                                    Text(details, fontSize = 11.5.sp, color = ink.soft)
                                }
                            }
                        }
                    } else {
                        Text(arr.opt(i)?.toString().orEmpty(), fontSize = 12.sp, color = ink.ink)
                    }
                }
                if (arr.length() > count) {
                    Text("+${arr.length() - count} more (switch to JSON for full payload)", fontSize = 11.5.sp, color = ink.soft)
                }
            }
        } else {
            val keys = parsed.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = parsed.opt(k)?.toString().orEmpty()
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = ink.paper,
                    border = BorderStroke(1.dp, ink.line),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                        Text(k, fontSize = 12.5.sp, fontFamily = FloatingInkCode, color = ink.key)
                        Text(v, fontSize = 12.5.sp, color = ink.ink)
                    }
                }
            }
        }
    }
}

private fun prettyJson(raw: String): String =
    runCatching { JSONObject(raw).toString(2) }.getOrElse { raw }

internal fun formatDuration(totalSec: Int): String {
    val s = totalSec.coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}
