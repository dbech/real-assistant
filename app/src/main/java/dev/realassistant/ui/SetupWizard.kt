package dev.realassistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.realassistant.BuildConfig

@Composable
internal fun SetupWizard(
    draft: PreferencesDraft,
    saving: Boolean,
    hasMic: Boolean,
    isAssistant: Boolean,
    saveVoice: (onSaved: () -> Unit) -> Unit,
    requestMic: () -> Unit,
    chooseAssistant: () -> Unit,
    openBrowser: (String) -> Unit,
    startTalking: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val step = draft.onboardingStep.coerceIn(0, 2)
    Surface(color = colors.background, modifier = Modifier.fillMaxSize()) {
        Box(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(Modifier.assistantContent().fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Real Assistant",
                            fontSize = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.6).sp,
                        )
                        Hint("Step ${step + 1} of 3")
                    }
                    TextButton(onClick = { draft.finishOnboarding() }) { Text("Skip setup") }
                }
                LinearProgressIndicator(
                    progress = { (step + 1) / 3f },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                )
                draft.error?.let { Text(it, Modifier.padding(bottom = 10.dp), color = colors.error) }

                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    when (step) {
                        0 -> {
                            Heading("Choose your voice assistant")
                            Hint(
                                if (BuildConfig.GOOGLE_OAUTH_CLIENT_ID.isNotBlank()) {
                                    "Sign in with Google, or enter a Gemini, OpenAI, or xAI API key. Available voice models are discovered automatically."
                                } else {
                                    "Enter a Gemini, OpenAI, or xAI API key. Available voice models are discovered automatically."
                                },
                            )
                            VoiceConfigPanel(draft = draft, openBrowser = openBrowser, compactHeader = true)
                        }
                        1 -> {
                            Heading("Connect T3 Code (optional)")
                            Hint("Connect T3 Code to check projects and control threads hands-free. You can skip this and add it later.")
                            HostPanel(draft = draft, openBrowser = openBrowser)
                        }
                        else -> {
                            Heading("Ready to talk")
                            Panel {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Microphone", style = MaterialTheme.typography.titleMedium)
                                        Hint(if (hasMic) "Allowed while using the app." else "Needed for voice conversations.")
                                    }
                                    if (hasMic) {
                                        Text("Ready", color = colors.primary, style = MaterialTheme.typography.labelLarge)
                                    } else {
                                        Button(onClick = requestMic) { Text("Allow") }
                                    }
                                }
                            }
                            DefaultAssistantPanel(
                                isAssistant = isAssistant,
                                chooseAssistant = chooseAssistant,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (step > 0) {
                        OutlinedButton(
                            onClick = { draft.onboardingStep = step - 1 },
                            modifier = Modifier.heightIn(min = 50.dp),
                        ) { Text("Back") }
                    }
                    when (step) {
                        0 -> {
                            Button(
                                onClick = {
                                    saveVoice { draft.onboardingStep = 1 }
                                },
                                enabled = !saving && !draft.voiceBusy && draft.current.isVoiceReady(),
                                modifier = Modifier.weight(1f).heightIn(min = 50.dp),
                            ) { Text(if (saving) "Saving…" else "Continue") }
                        }
                        1 -> {
                            Button(
                                onClick = { draft.onboardingStep = 2 },
                                enabled = !draft.hostBusy,
                                modifier = Modifier.weight(1f).heightIn(min = 50.dp),
                            ) { Text(if (draft.current.hosts.isEmpty()) "Skip for now" else "Continue") }
                        }
                        else -> {
                            Button(
                                onClick = startTalking,
                                enabled = !saving && draft.current.isVoiceReady(),
                                modifier = Modifier.weight(1f).heightIn(min = 50.dp),
                            ) { Text("Start talking") }
                        }
                    }
                }
            }
        }
    }
}
