package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.ai.AUTO_MODEL_ID
import com.example.ai.GeminiModelInfo
import com.example.ai.OpenRouterModelInfo
import com.example.resources.DeviceResourceSnapshot
import com.example.security.NetworkEvent
import com.example.security.PermissionLevel
import com.example.security.SecureKeyStore
import com.example.security.SecureKeyStore.SecretSlot
import com.example.storage.AiProviderType
import com.example.storage.AppSettings
import com.example.storage.PowerProfile
import com.example.storage.ProviderUsageEntity
import com.example.ui.components.GlassOsCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusBadge
import com.example.ui.components.TelemetryMeter
import com.example.ui.components.formatBytes
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CoralAlert
import com.example.ui.theme.EmeraldPulse
import com.example.ui.theme.NeuralCyan
import com.example.ui.theme.ThemeMode
import kotlin.math.roundToInt

@Composable
fun AiModelSettingsScreen(
    settings: AppSettings,
    geminiModels: List<GeminiModelInfo>,
    openRouterModels: List<OpenRouterModelInfo>,
    lastResolvedModel: String?,
    isFetchingModels: Boolean,
    usageHistory: List<ProviderUsageEntity>,
    getMaskedSecret: (SecretSlot) -> String,
    openRouterKeyMasked: String,
    youtubeTokenMasked: String,
    onSaveSecret: (SecretSlot, String) -> Unit,
    onDeleteSecret: (SecretSlot) -> Unit,
    onFetchGeminiModels: () -> Unit,
    onFetchOpenRouterModels: () -> Unit,
    onSaveProviderConfig: (AiProviderType, String, String, Boolean, Boolean, Boolean, Boolean) -> Unit,
    onChangeTheme: (ThemeMode) -> Unit,
    miniAiStats: com.example.ai.MiniAiBrainStats = com.example.ai.MiniAiBrainStats(),
    miniAiSamples: List<com.example.ai.MiniAiSample> = emptyList(),
    onUpdateMiniAiPrefs: (Boolean?, Float?) -> Unit = { _, _ -> },
    onTeachMiniAi: (String, String) -> Unit = { _, _ -> },
    onDeleteMiniAiSample: (String) -> Unit = {},
    onResetMiniAi: () -> Unit = {}
) {
    var openRouterKeyInput by remember { mutableStateOf("") }
    var ytTokenInput by remember { mutableStateOf("") }

    var provider by remember(settings.preferredProvider) { mutableStateOf(settings.preferredProvider) }
    var selectedGemini by remember(settings.geminiModel) { mutableStateOf(settings.geminiModel.ifBlank { AUTO_MODEL_ID }) }
    var selectedOpenRouter by remember(settings.openRouterModel) { mutableStateOf(settings.openRouterModel.ifBlank { AUTO_MODEL_ID }) }
    var streaming by remember(settings.streamingEnabled) { mutableStateOf(settings.streamingEnabled) }
    var autoFallback by remember(settings.autoFallbackEnabled) { mutableStateOf(settings.autoFallbackEnabled) }
    var preferFree by remember(settings.preferFreeModelsOnSimpleTasks) { mutableStateOf(settings.preferFreeModelsOnSimpleTasks) }
    var fullAutonomous by remember(settings.fullAutonomousMode) { mutableStateOf(settings.fullAutonomousMode) }
    var onlyFreeFilter by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("ai_model_settings_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            SectionHeader(
                title = "AI Brain Gateway & API Keys",
                subtitle = "Direct HTTPS from Android to provider. Encrypted in Android Keystore.",
                icon = Icons.Filled.Key
            )
        }

        // 5 Rotating Gemini Key Cards (#1 - #5)
        item {
            val configuredCount = SecureKeyStore.geminiSlots.count { getMaskedSecret(it) != "Not configured" }
            GlassOsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Gemini API Key Pool (1–5 Auto-Rotate)", style = MaterialTheme.typography.titleSmall)
                    StatusBadge(
                        label = "$configuredCount/5 Active",
                        color = if (configuredCount == 0) AmberWarning else EmeraldPulse
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "৫টি আলাদা জিমেইলের Gemini Key যোগ করলে একটির লিমিট/429 এলে সাথে সাথে পরের Key (#1→#2→#3→#4→#5) রোটেট করবে এবং ৫টিই শেষ হলে অটো OpenRouter-এ সুইচ হবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                SecureKeyStore.geminiSlots.forEachIndexed { idx, slot ->
                    val slotNum = idx + 1
                    val masked = getMaskedSecret(slot)
                    var slotInput by remember(slot) { mutableStateOf("") }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Key #$slotNum", style = MaterialTheme.typography.labelLarge)
                        StatusBadge(
                            label = masked,
                            color = if (masked == "Not configured") AmberWarning else EmeraldPulse
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = slotInput,
                        onValueChange = { slotInput = it },
                        placeholder = { Text("Paste AIza... Gemini Key #$slotNum") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(if (slotNum == 1) "gemini_key_input" else "gemini_key_input_$slotNum")
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onSaveSecret(slot, slotInput); slotInput = "" },
                            modifier = Modifier.testTag(if (slotNum == 1) "save_gemini_key_button" else "save_gemini_key_button_$slotNum")
                        ) { Text("Save #$slotNum") }
                        OutlinedButton(onClick = { onDeleteSecret(slot) }) { Text("Delete") }
                    }
                    if (slotNum < 5) Spacer(Modifier.height(12.dp))
                }
            }
        }

        // OpenRouter Key Card (Auto-Fallback after 5 Gemini Keys)
        item {
            GlassOsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("OpenRouter API Key (Auto Fallback)", style = MaterialTheme.typography.titleSmall)
                    StatusBadge(label = openRouterKeyMasked, color = if (openRouterKeyMasked == "Not configured") AmberWarning else EmeraldPulse)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "৫টি Gemini Key-র টোকেন/লিমিট শেষ হলে বা ব্যর্থ হলে স্বয়ংক্রিয়ভাবে OpenRouter যুক্ত হয়ে কাজ চালাবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = openRouterKeyInput,
                    onValueChange = { openRouterKeyInput = it },
                    placeholder = { Text("Paste sk-or-... OpenRouter key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("openrouter_key_input")
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onSaveSecret(SecretSlot.OPENROUTER_API_KEY, openRouterKeyInput); openRouterKeyInput = "" },
                        modifier = Modifier.testTag("save_openrouter_key_button")
                    ) { Text("Encrypt & Save") }
                    OutlinedButton(onClick = { onDeleteSecret(SecretSlot.OPENROUTER_API_KEY) }) { Text("Delete") }
                }
            }
        }

        // Model Router Settings
        item {
            GlassOsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("AI Model Router & Auto Selection", style = MaterialTheme.typography.titleMedium)
                    if (!lastResolvedModel.isNullOrBlank()) {
                        StatusBadge(label = "Live: $lastResolvedModel", color = NeuralCyan)
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Auto মোড থাকলে আপনার Gemini এবং OpenRouter API Key অনুযায়ী লাইভ সার্ভার থেকে সেরা উপযুক্ত মডেল অটোমেটিক সিলেক্ট হয়।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(AiProviderType.entries) { p ->
                        FilterChip(
                            selected = provider == p,
                            onClick = { provider = p },
                            label = { Text(p.displayName) }
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Gemini Model (API Driven)", style = MaterialTheme.typography.labelLarge)
                    OutlinedButton(onClick = onFetchGeminiModels, enabled = !isFetchingModels) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isFetchingModels) "Checking..." else "Discover")
                    }
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FilterChip(
                            selected = selectedGemini == AUTO_MODEL_ID,
                            onClick = { selectedGemini = AUTO_MODEL_ID },
                            label = { Text("Auto (API অনুযায়ী সিলেক্ট)") }
                        )
                    }
                    items(geminiModels.distinctBy { it.id }, key = { it.id }) { m ->
                        FilterChip(
                            selected = selectedGemini == m.id,
                            onClick = { selectedGemini = m.id },
                            label = { Text(m.id) }
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("OpenRouter Model (API Driven)", style = MaterialTheme.typography.labelLarge)
                    Row {
                        FilterChip(
                            selected = onlyFreeFilter,
                            onClick = { onlyFreeFilter = !onlyFreeFilter },
                            label = { Text("Free Only") }
                        )
                        Spacer(Modifier.width(6.dp))
                        OutlinedButton(onClick = onFetchOpenRouterModels, enabled = !isFetchingModels) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isFetchingModels) "Loading..." else "Discover")
                        }
                    }
                }
                val visibleOrModels = openRouterModels.filter { !onlyFreeFilter || it.isFree }.take(25)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FilterChip(
                            selected = selectedOpenRouter == AUTO_MODEL_ID,
                            onClick = { selectedOpenRouter = AUTO_MODEL_ID },
                            label = { Text("Auto (API অনুযায়ী সিলেক্ট)") }
                        )
                    }
                    items(visibleOrModels.distinctBy { it.id }, key = { it.id }) { m ->
                        FilterChip(
                            selected = selectedOpenRouter == m.id,
                            onClick = { selectedOpenRouter = m.id },
                            label = { Text(if (m.isFree) "${m.name} [FREE]" else m.name) }
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                SwitchRow("Full Autonomous Mode (অটো-কাজ)", fullAutonomous) { fullAutonomous = it }
                SwitchRow("Response Streaming (SSE)", streaming) { streaming = it }
                SwitchRow("Automatic Provider Fallback (Gemini -> OR)", autoFallback) { autoFallback = it }
                SwitchRow("Prioritize Fast Models (Flash)", preferFree) { preferFree = it }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        onSaveProviderConfig(provider, selectedGemini, selectedOpenRouter, streaming, autoFallback, preferFree, fullAutonomous)
                    },
                    modifier = Modifier.fillMaxWidth().testTag("save_router_config_button")
                ) {
                    Text("Save Router Settings")
                }
            }
        }

        // On-Device Self-Learning Mini AI Brain (Zero-Token Saver)
        item {
            var teachInput by remember { mutableStateOf("") }
            var teachReply by remember { mutableStateOf("") }
            var miniEnabled by remember(settings.miniAiEnabled) { mutableStateOf(settings.miniAiEnabled) }
            var miniConf by remember(settings.miniAiTokenSaverConfidence) {
                mutableFloatStateOf(settings.miniAiTokenSaverConfidence)
            }
            GlassOsCard(borderColor = EmeraldPulse.copy(alpha = 0.45f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("On-Device Mini AI Brain (Bangla • Token Saver)", style = MaterialTheme.typography.titleSmall)
                    StatusBadge(
                        label = "${miniAiStats.estimatedTokensSaved} Tokens Saved",
                        color = EmeraldPulse
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "সতর্কতা: ১ বিলিয়ন (1B) ওয়েটের আসল ট্রান্সফরমার মডেল ~১-২ GB হওয়ায় স্ট্যান্ডার্ড APK-তে রাখা যায় না। এই ডিভাইস-ভিত্তিক Mini AI (লাইটওয়েট বাংলা/Banglish/English সেম্যান্টিক লার্নার) প্রতিটি Cloud রিপ্লাই ও আপনার শেখানো প্রশ্ন-উত্তর থেকে শিখে সাধারণ চ্যাট ও পুনরাবৃত্তি প্রশ্নগুলো ইন্টারনেট/টোকেন ছাড়াই (০ টোকেনে) উত্তর দেয়; জটিল কাজ সরাসরি Cloud Gemini/OpenRouter-এ চলে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusBadge(label = "Learned: ${miniAiStats.learnedSamples}", color = NeuralCyan)
                    StatusBadge(label = "Local Hits: ${miniAiStats.localRepliesServed}", color = EmeraldPulse)
                }
                Spacer(Modifier.height(8.dp))
                SwitchRow("Mini AI Token Saver চালু রাখুন (0 Tokens)", miniEnabled) {
                    miniEnabled = it
                    onUpdateMiniAiPrefs(it, null)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Confidence Threshold: ${(miniConf * 100).roundToInt()}% (উচ্চ মান দিলে কেবল নিশ্চিত উত্তর লোকালি যাবে)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = miniConf,
                    onValueChange = { miniConf = it },
                    onValueChangeFinished = { onUpdateMiniAiPrefs(null, miniConf) },
                    valueRange = 0.65f..0.94f
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = teachInput,
                    onValueChange = { teachInput = it },
                    label = { Text("Mini AI-কে শেখান: প্রশ্ন / মেসেজ") },
                    placeholder = { Text("যেমন: দোকানের ঠিকানা কি? / price koto") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("mini_ai_teach_input")
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = teachReply,
                    onValueChange = { teachReply = it },
                    label = { Text("যে উত্তর দেবে (০ টোকেন রিপ্লাই)") },
                    placeholder = { Text("যেমন: আমাদের শোরুম ঢাকায় অবস্থিত।") },
                    modifier = Modifier.fillMaxWidth().testTag("mini_ai_teach_reply")
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onTeachMiniAi(teachInput, teachReply)
                            if (teachInput.isNotBlank() && teachReply.isNotBlank()) {
                                teachInput = ""
                                teachReply = ""
                            }
                        },
                        modifier = Modifier.testTag("mini_ai_teach_button")
                    ) { Text("Teach Mini AI") }
                    OutlinedButton(
                        onClick = onResetMiniAi,
                        modifier = Modifier.testTag("mini_ai_reset_button")
                    ) { Text("Reset Learned") }
                }
                if (miniAiSamples.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text("শেখানো স্যাম্পল (${miniAiSamples.size})", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.height(4.dp))
                    miniAiSamples.take(6).forEach { sample ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "• ${sample.inputText.take(48)}",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                Text(
                                    "  -> ${sample.replyText.take(60)} (${sample.hits}x)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { onDeleteMiniAiSample(sample.id) }) {
                                Text("Remove")
                            }
                        }
                    }
                }
            }
        }

        // YouTube OAuth Token (Optional) & Theme Mode
        item {
            GlassOsCard {
                Text("Optional YouTube Data API OAuth Token", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Token status: $youtubeTokenMasked. Used only when you confirm a Level 2 YouTube upload.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = ytTokenInput,
                    onValueChange = { ytTokenInput = it },
                    placeholder = { Text("Optional Bearer OAuth token") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onSaveSecret(SecretSlot.YOUTUBE_OAUTH_TOKEN, ytTokenInput); ytTokenInput = "" }) {
                        Text("Save Token")
                    }
                    TextButton(onClick = { onDeleteSecret(SecretSlot.YOUTUBE_OAUTH_TOKEN) }) { Text("Clear") }
                }
            }
        }

        item {
            GlassOsCard {
                Text("Appearance Theme", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.themeMode == mode,
                            onClick = { onChangeTheme(mode) },
                            label = { Text(mode.name) }
                        )
                    }
                }
            }
        }

        if (usageHistory.isNotEmpty()) {
            item {
                val totalTokens = usageHistory.sumOf { it.promptTokens + it.completionTokens }
                GlassOsCard {
                    Text("Local Token Usage Log ($totalTokens tokens across ${usageHistory.size} calls)", style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

@Composable
fun ResourceManagerScreen(
    settings: AppSettings,
    resources: DeviceResourceSnapshot,
    presetsMb: List<Int>,
    storagePresetsMb: List<Int>,
    onRefresh: () -> Unit,
    onSaveResourceConfig: (Int, Int, Boolean, Boolean, PowerProfile, Int, Boolean) -> Unit,
    onClearDir: (String) -> Unit
) {
    var budgetMb by remember(settings.ramBudgetMb) { mutableIntStateOf(settings.ramBudgetMb) }
    var customBudgetInput by remember(settings.ramBudgetMb) { mutableStateOf(settings.ramBudgetMb.toString()) }
    var storageQuotaMb by remember(settings.storageQuotaMb) { mutableIntStateOf(settings.storageQuotaMb) }
    var customStorageInput by remember(settings.storageQuotaMb) { mutableStateOf(settings.storageQuotaMb.toString()) }
    var adaptiveScaling by remember(settings.adaptiveDeviceScaling) { mutableStateOf(settings.adaptiveDeviceScaling) }
    var lowResource by remember(settings.lowResourceMode) { mutableStateOf(settings.lowResourceMode) }
    var powerProfile by remember(settings.powerProfile) { mutableStateOf(settings.powerProfile) }
    var concurrency by remember(settings.maxConcurrency) { mutableFloatStateOf(settings.maxConcurrency.toFloat()) }
    var confirmClearTarget by remember { mutableStateOf<String?>(null) }
    var showRestartConfirm by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("resource_manager_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionHeader(
                title = "RAM & ROM Engine Manager",
                subtitle = "যেকোনো Android ফোনের ক্ষমতা অনুযায়ী কাস্টম RAM/ROM সেটআপ ও সেভ-রিস্টার্ট করুন।",
                icon = Icons.Filled.Memory,
                trailing = {
                    OutlinedButton(onClick = onRefresh) { Text("Refresh") }
                }
            )
        }

        resources.warningMessage?.let { warn ->
            item {
                GlassOsCard(borderColor = AmberWarning) {
                    Text(warn, style = MaterialTheme.typography.bodySmall, color = AmberWarning)
                }
            }
        }

        item {
            GlassOsCard(borderColor = NeuralCyan.copy(alpha = 0.6f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Detected Hardware Tier", style = MaterialTheme.typography.titleSmall)
                    StatusBadge(label = resources.deviceTierLabel, color = EmeraldPulse)
                }
                Spacer(Modifier.height(8.dp))
                TelemetryMeter(
                    label = "Device Physical RAM (${resources.availableRamMb} MB free / ${resources.totalPhysicalRamMb} MB total)",
                    valueText = resources.memoryPressureLabel,
                    progress = resources.usedRamPercent,
                    accentColor = NeuralCyan
                )
                Spacer(Modifier.height(8.dp))
                val romProgress = if (resources.storageQuotaMb > 0) {
                    (resources.virtualEnvUsedMb.toFloat() / resources.storageQuotaMb.toFloat()).coerceIn(0f, 1f)
                } else 0f
                TelemetryMeter(
                    label = "Workspace ROM Used (${"%.1f".format(resources.virtualEnvUsedMb)} MB / ${resources.storageQuotaMb} MB Quota)",
                    valueText = "${"%.1f".format(resources.storageFreeGb)} GB Device Free",
                    progress = romProgress,
                    accentColor = EmeraldPulse
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Heap: ${resources.appHeapUsedMb}/${resources.appHeapMaxMb} MB • CPU: ${resources.cpuCores} cores (${resources.primaryAbi}) • Adaptive Max Steps: ${resources.recommendedMaxAgentSteps}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            GlassOsCard {
                Text("Custom RAM Budget (MB)", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(presetsMb) { mb ->
                        val label = if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"
                        FilterChip(
                            selected = budgetMb == mb,
                            onClick = {
                                budgetMb = mb
                                customBudgetInput = mb.toString()
                            },
                            label = { Text(label) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = customBudgetInput,
                    onValueChange = {
                        customBudgetInput = it.filter { c -> c.isDigit() }
                        customBudgetInput.toIntOrNull()?.let { v -> budgetMb = v }
                    },
                    label = { Text("Custom RAM Budget (MB)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("custom_ram_budget_input")
                )

                Spacer(Modifier.height(12.dp))
                Text("Custom ROM / Workspace Storage Quota (MB)", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(storagePresetsMb) { mb ->
                        val label = if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"
                        FilterChip(
                            selected = storageQuotaMb == mb,
                            onClick = {
                                storageQuotaMb = mb
                                customStorageInput = mb.toString()
                            },
                            label = { Text(label) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = customStorageInput,
                    onValueChange = {
                        customStorageInput = it.filter { c -> c.isDigit() }
                        customStorageInput.toIntOrNull()?.let { v -> storageQuotaMb = v }
                    },
                    label = { Text("Custom ROM Quota (MB)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("custom_rom_quota_input")
                )

                Spacer(Modifier.height(10.dp))
                Text("CPU & Power Mode", style = MaterialTheme.typography.titleSmall)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(PowerProfile.entries) { p ->
                        FilterChip(
                            selected = powerProfile == p,
                            onClick = { powerProfile = p },
                            label = { Text(p.label) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                SwitchRow("Hardware-Adaptive Auto-Scaling (যেকোনো মোবাইলে অটো অপ্টিমাইজ)", adaptiveScaling) {
                    adaptiveScaling = it
                }
                SwitchRow("Low Resource Mode (reduces steps & concurrency)", lowResource) { lowResource = it }
                Text(
                    "Execution Concurrency Limit: ${concurrency.roundToInt()} (Effective: ${resources.effectiveConcurrency} • Max AI Steps: ${resources.recommendedMaxAgentSteps})",
                    style = MaterialTheme.typography.bodySmall
                )
                Slider(
                    value = concurrency,
                    onValueChange = { concurrency = it },
                    valueRange = 1f..4f,
                    steps = 2
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "সুরক্ষা গ্যারান্টি: রিস্টার্ট করলে আপনার API Key (#1-#5 + OpenRouter), স্কিল, কোড, CAD ডিজাইন ও চ্যাট মেমোরি ১০০% অক্ষত থাকবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = EmeraldPulse
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            onSaveResourceConfig(
                                budgetMb,
                                storageQuotaMb,
                                adaptiveScaling,
                                lowResource,
                                powerProfile,
                                concurrency.roundToInt(),
                                false
                            )
                        },
                        modifier = Modifier.weight(1f).testTag("save_resource_budget_button")
                    ) {
                        Text("Apply Live")
                    }
                    Button(
                        onClick = { showRestartConfirm = true },
                        modifier = Modifier.weight(1.25f).testTag("save_and_restart_resource_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Save & Restart")
                    }
                }
            }
        }

        item {
            Text("Storage Directories", style = MaterialTheme.typography.titleSmall)
        }
        items(resources.directoryStats) { stat ->
            GlassOsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stat.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${stat.fileCount} files • ${formatBytes(stat.bytesUsed)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (stat.clearable) {
                        OutlinedButton(onClick = { confirmClearTarget = stat.name }) {
                            Text("Clean")
                        }
                    } else {
                        StatusBadge(label = "Protected", color = EmeraldPulse)
                    }
                }
            }
        }
    }

    if (showRestartConfirm) {
        AlertDialog(
            onDismissRequest = { showRestartConfirm = false },
            title = { Text("সেভ করে রিস্টার্ট করবেন?") },
            text = {
                Text("নতুন RAM ($budgetMb MB) ও ROM ($storageQuotaMb MB) বাজেট কার্যকর করতে অ্যাপটি নিরাপদভাবে রিস্টার্ট হবে। আপনার কোনো API Key, কোড, CAD ফাইল বা মেমোরি মুছবে না।")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRestartConfirm = false
                        onSaveResourceConfig(
                            budgetMb,
                            storageQuotaMb,
                            adaptiveScaling,
                            lowResource,
                            powerProfile,
                            concurrency.roundToInt(),
                            true
                        )
                    },
                    modifier = Modifier.testTag("confirm_safe_restart_button")
                ) { Text("হ্যাঁ, রিস্টার্ট করুন") }
            },
            dismissButton = {
                TextButton(onClick = { showRestartConfirm = false }) { Text("বাতিল") }
            }
        )
    }

    confirmClearTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmClearTarget = null },
            title = { Text("Clean $target?") },
            text = { Text("All files inside $target will be permanently deleted.") },
            confirmButton = {
                Button(onClick = { onClearDir(target); confirmClearTarget = null }) { Text("Clean") }
            },
            dismissButton = { TextButton(onClick = { confirmClearTarget = null }) { Text("Cancel") } }
        )
    }
}

@Composable
fun PermissionsAndSecurityScreen(
    accessibilityConnected: Boolean,
    accessibilityHealth: com.example.accessibility.AccessibilityHealthState =
        if (accessibilityConnected) com.example.accessibility.AccessibilityHealthState.CONNECTED
        else com.example.accessibility.AccessibilityHealthState.DISABLED,
    virtualHandsEnabled: Boolean = false,
    waNotificationReplyEnabled: Boolean = false,
    backgroundKeepAliveEnabled: Boolean = true,
    daemonRunning: Boolean = false,
    batteryUnrestricted: Boolean = false,
    waNotificationBound: Boolean = false,
    networkEvents: List<NetworkEvent>,
    onToggleVirtualHands: (Boolean) -> Unit = {},
    onToggleWaNotificationReply: (Boolean) -> Unit = {},
    onOpenAccessibilitySettings: () -> Unit,
    onToggleBackgroundKeepAlive: (Boolean) -> Unit = {},
    onOpenBatterySettings: () -> Unit = {},
    onOpenAppInfoSettings: () -> Unit = {},
    onOpenNotificationSettings: () -> Unit = {},
    onClearAllData: () -> Unit
) {
    val context = LocalContext.current
    var showWipeConfirm by remember { mutableStateOf(false) }

    val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    } else true

    val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("permissions_security_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionHeader(
                title = "Permissions, Privacy & Security",
                subtitle = "Zero hidden servers. Local-first data & Android Keystore encryption.",
                icon = Icons.Filled.Security
            )
        }

        item {
            GlassOsCard(borderColor = if (daemonRunning && batteryUnrestricted) EmeraldPulse.copy(alpha = 0.55f) else AmberWarning.copy(alpha = 0.65f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("24/7 Background Engine & OEM Shield", style = MaterialTheme.typography.titleSmall)
                    StatusBadge(
                        label = if (daemonRunning) "DAEMON ACTIVE" else "IDLE",
                        color = if (daemonRunning) EmeraldPulse else AmberWarning
                    )
                }
                Spacer(Modifier.height(6.dp))
                SwitchRow("Always-On Background Keep-Alive", backgroundKeepAliveEnabled, onToggleBackgroundKeepAlive)
                Spacer(Modifier.height(6.dp))
                PermissionActionRow(
                    title = "Battery Optimization (Unrestricted)",
                    status = if (batteryUnrestricted) "Unrestricted (Safe from Killing)" else "Optimized (Phone may kill in background)",
                    isOk = batteryUnrestricted,
                    actionLabel = "Battery",
                    onAction = onOpenBatterySettings
                )
                Spacer(Modifier.height(8.dp))
                PermissionActionRow(
                    title = "Android 13–15 Restricted Settings Unlock",
                    status = "যদি Accessibility বা Notification সুইচ গ্রে/লক থাকে, App Info → উপরের ডানে ⋮ → Allow restricted settings দিন",
                    isOk = accessibilityConnected && waNotificationBound,
                    actionLabel = "App Info",
                    onAction = onOpenAppInfoSettings
                )
            }
        }

        item {
            GlassOsCard {
                Text("System Permissions & Independent Toggles", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                SwitchRow("Virtual Hands সক্রিয় (আলাদা সুইচ)", virtualHandsEnabled, onToggleVirtualHands)
                SwitchRow("WhatsApp Notification Quick-Reply (আলাদা সুইচ)", waNotificationReplyEnabled, onToggleWaNotificationReply)
                Spacer(Modifier.height(6.dp))
                PermissionActionRow(
                    title = "Accessibility Virtual Hands",
                    status = when (accessibilityHealth) {
                        com.example.accessibility.AccessibilityHealthState.CONNECTED -> "Connected & Live"
                        com.example.accessibility.AccessibilityHealthState.ENABLED_BUT_UNBOUND -> "Enabled in Settings but Unbound — toggle OFF then ON"
                        com.example.accessibility.AccessibilityHealthState.DISABLED -> "Disabled"
                    },
                    isOk = accessibilityConnected,
                    actionLabel = "Settings",
                    onAction = onOpenAccessibilitySettings
                )
                Spacer(Modifier.height(8.dp))
                PermissionActionRow(
                    title = "WhatsApp Notification Listener",
                    status = if (waNotificationBound) "Bound & Listening" else "Unbound / Disabled",
                    isOk = waNotificationBound,
                    actionLabel = "Open",
                    onAction = onOpenNotificationSettings
                )
                Spacer(Modifier.height(8.dp))
                PermissionActionRow(
                    title = "Notifications (Scheduled Tasks)",
                    status = if (notifGranted) "Granted" else "Optional",
                    isOk = notifGranted,
                    actionLabel = "Grant",
                    onAction = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                )
                Spacer(Modifier.height(8.dp))
                PermissionActionRow(
                    title = "Microphone (Voice Input)",
                    status = if (micGranted) "Granted" else "On Demand",
                    isOk = micGranted,
                    actionLabel = "Grant",
                    onAction = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                )
            }
        }

        item {
            GlassOsCard {
                Text("3-Tier Permission Policy", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                PermissionLevel.entries.forEach { lvl ->
                    Text("${lvl.title}: ${lvl.description}", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                }
            }
        }

        item {
            GlassOsCard(borderColor = CoralAlert.copy(alpha = 0.6f)) {
                Text("Data Control & Secure Wipe", style = MaterialTheme.typography.titleSmall, color = CoralAlert)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Erase all task history, agent memory, audit logs, and encrypted API keys from this device.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { showWipeConfirm = true },
                    colors = ButtonDefaults.buttonColors(containerColor = CoralAlert)
                ) {
                    Icon(Icons.Filled.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Wipe Local Vault & History")
                }
            }
        }

        item {
            Text("Outbound Network Visibility (${networkEvents.size})", style = MaterialTheme.typography.titleSmall)
        }
        if (networkEvents.isEmpty()) {
            item {
                GlassOsCard {
                    Text(
                        "No outbound network requests recorded in this session.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(networkEvents.take(20), key = { it.id }) { ev ->
                GlassOsCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(ev.destination, style = MaterialTheme.typography.titleSmall)
                        StatusBadge(label = ev.status, color = NeuralCyan)
                    }
                    Text("${ev.purpose} • ${formatBytes(ev.bytesTransferred)}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    if (showWipeConfirm) {
        AlertDialog(
            onDismissRequest = { showWipeConfirm = false },
            title = { Text("Wipe All Local Data?") },
            text = { Text("This deletes all encrypted API keys, agent memory, and task logs immediately.") },
            confirmButton = {
                Button(onClick = { onClearAllData(); showWipeConfirm = false }) { Text("Confirm Wipe") }
            },
            dismissButton = { TextButton(onClick = { showWipeConfirm = false }) { Text("Cancel") } }
        )
    }
}

@Composable
fun AboutApplicationScreen(
    installedIdentity: com.example.runtime.InstalledAppIdentity? = null,
    availableUpdate: com.example.runtime.AppUpdateInfo? = null,
    isCheckingUpdate: Boolean = false,
    updateRepoSlug: String = com.example.runtime.AppUpdateChecker.DEFAULT_REPO_SLUG,
    autoCheckUpdatesEnabled: Boolean = true,
    githubPatMasked: String = "Not configured",
    latestBuildRun: com.example.runtime.GithubBuildRunInfo? = null,
    isTriggeringBuild: Boolean = false,
    isPollingBuild: Boolean = false,
    onCheckForUpdate: () -> Unit = {},
    onDownloadInPlaceUpdate: (String) -> Unit = {},
    onSaveRepoConfig: (String, Boolean) -> Unit = { _, _ -> },
    onSaveGithubPat: (String) -> Unit = {},
    onDeleteGithubPat: () -> Unit = {},
    onRefreshBuildStatus: () -> Unit = {},
    onTriggerCloudBuild: (String) -> Unit = {},
    lastCrashReport: String? = null,
    onClearCrashReport: () -> Unit = {}
) {
    val versionLabel = installedIdentity?.versionName ?: "1.0"
    var repoInput by remember(updateRepoSlug) { mutableStateOf(updateRepoSlug) }
    var autoCheck by remember(autoCheckUpdatesEnabled) { mutableStateOf(autoCheckUpdatesEnabled) }
    var branchInput by remember { mutableStateOf("main") }
    var patInput by remember { mutableStateOf("") }
    var showAdvancedCloudBuild by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("about_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionHeader(
                title = "Personal AI Computer v$versionLabel",
                subtitle = "Local-First Autonomous Mobile Agent • GitHub Repo Auto-Sync & In-Place Update",
                icon = Icons.Filled.Info
            )
        }
        item {
            GlassOsCard(borderColor = NeuralCyan.copy(alpha = 0.55f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("GitHub Repo Auto-Sync", style = MaterialTheme.typography.titleSmall)
                    val runLabel = when {
                        isTriggeringBuild -> "TRIGGERING"
                        isPollingBuild -> "BUILDING..."
                        latestBuildRun != null -> (latestBuildRun.conclusion.ifBlank { latestBuildRun.status }).uppercase()
                        else -> "AUTO SYNC"
                    }
                    val runColor = when {
                        isTriggeringBuild || isPollingBuild -> AmberWarning
                        latestBuildRun?.conclusion == "success" -> EmeraldPulse
                        latestBuildRun?.conclusion == "failure" -> CoralAlert
                        else -> NeuralCyan
                    }
                    StatusBadge(label = runLabel, color = runColor)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "শুধু আপনার GitHub Repo URL (বা username/repo) বসিয়ে Save করুন — Google AI Studio থেকে কোড GitHub-এ পুশ হয়ে Actions বিল্ড শেষ হলেই অ্যাপ অটোমেটিক সিঙ্ক করে নোটিফিকেশন পাঠাবে। নোটিফিকেশন বা Update বাটনে ট্যাপ করলে APK ডাউনলোড হয়ে Android ইনস্টল পপআপে Update দেখাবে (Android নিরাপত্তার কারণে সিস্টেম কনফার্মেশনে ১টি ট্যাপ প্রয়োজন হয়)।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = repoInput,
                    onValueChange = { repoInput = it },
                    label = { Text("GitHub Repo URL বা owner/repo") },
                    placeholder = { Text("https://github.com/ifxnoteedge81-spec/mobile-pc-vps") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("github_repo_slug_input")
                )
                Spacer(Modifier.height(6.dp))
                SwitchRow("অটো আপডেট চেক ও নোটিফিকেশন পাঠান (Auto-Sync)", autoCheck) {
                    autoCheck = it
                    onSaveRepoConfig(repoInput, it)
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onSaveRepoConfig(repoInput, autoCheck) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("save_github_repo_button")
                    ) {
                        Text("Save Repo & Sync")
                    }
                    OutlinedButton(
                        onClick = onRefreshBuildStatus,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("refresh_build_status_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Build Status")
                    }
                }
                if (latestBuildRun != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Build #${latestBuildRun.runNumber} (${latestBuildRun.branch}): ${latestBuildRun.workflowName} • " +
                            "${latestBuildRun.status}/${latestBuildRun.conclusion.ifBlank { "running" }}\n" +
                            latestBuildRun.commitTitle.take(120),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (latestBuildRun.conclusion == "success") EmeraldPulse else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = { showAdvancedCloudBuild = !showAdvancedCloudBuild },
                    modifier = Modifier.testTag("toggle_advanced_cloud_build")
                ) {
                    Text(
                        if (showAdvancedCloudBuild) "Hide Optional PAT / Manual Build ▲"
                        else "Optional: Manual Cloud Build Trigger (PAT) ▼"
                    )
                }
                if (showAdvancedCloudBuild) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("GitHub Token (শুধু প্রাইভেট রিপো বা ম্যানুয়াল রান-এর জন্য)", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                        StatusBadge(
                            label = githubPatMasked,
                            color = if (githubPatMasked == "Not configured") AmberWarning else EmeraldPulse
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = patInput,
                        onValueChange = { patInput = it },
                        label = { Text("GitHub PAT (ঐচ্ছিক)") },
                        placeholder = { Text("ghp_... বা github_pat_...") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("github_pat_input")
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { onSaveGithubPat(patInput); patInput = "" },
                            modifier = Modifier.testTag("save_github_pat_button")
                        ) {
                            Text("Save Token")
                        }
                        TextButton(onClick = onDeleteGithubPat) {
                            Text("Clear")
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = branchInput,
                            onValueChange = { branchInput = it },
                            label = { Text("Branch") },
                            singleLine = true,
                            modifier = Modifier.weight(0.42f)
                        )
                        Button(
                            onClick = { onTriggerCloudBuild(branchInput) },
                            enabled = !isTriggeringBuild && !isPollingBuild,
                            modifier = Modifier
                                .weight(0.58f)
                                .testTag("trigger_cloud_build_button")
                        ) {
                            Icon(
                                if (isPollingBuild) Icons.Filled.Build else Icons.Filled.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                when {
                                    isTriggeringBuild -> "Starting..."
                                    isPollingBuild -> "Building APK..."
                                    else -> "Cloud Build Now"
                                }
                            )
                        }
                    }
                }
            }
        }
        item {
            GlassOsCard(borderColor = if (availableUpdate?.isUpdateAvailable == true) EmeraldPulse else NeuralCyan.copy(alpha = 0.45f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Seamless In-Place Updates", style = MaterialTheme.typography.titleSmall)
                    StatusBadge(
                        label = if (availableUpdate?.isUpdateAvailable == true) "Update Ready" else "Up-to-date Safe",
                        color = EmeraldPulse
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Active Source: $updateRepoSlug\n" +
                        "একই সাইনিং কী দিয়ে তৈরি প্রতিটি নতুন ভার্সন আগের অ্যাপের ওপর আনইনস্টল ছাড়াই ১০০% ইন-প্লেস আপডেট হবে — সব API Key, মেমরি, স্কিল ও ফাইল অক্ষত থাকবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (installedIdentity != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Package: ${installedIdentity.applicationId}\n" +
                            "Version: ${installedIdentity.versionName} (Code ${installedIdentity.versionCode})\n" +
                            "Signing Key SHA-256: ${installedIdentity.signingSha256.take(29)}...",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onCheckForUpdate,
                        enabled = !isCheckingUpdate,
                        modifier = Modifier.testTag("check_app_update_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isCheckingUpdate) "Checking..." else "Check for Updates")
                    }
                    if (availableUpdate?.isUpdateAvailable == true) {
                        Button(
                            onClick = { onDownloadInPlaceUpdate(availableUpdate.downloadUrl) },
                            modifier = Modifier.testTag("install_in_place_update_button")
                        ) {
                            Text("Update (${availableUpdate.latestVersion})")
                        }
                    }
                }
                if (availableUpdate?.isUpdateAvailable == true && availableUpdate.changelog.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        availableUpdate.changelog.joinToString("\n") { "• $it" },
                        style = MaterialTheme.typography.bodySmall,
                        color = EmeraldPulse
                    )
                }
            }
        }
        item {
            GlassOsCard(
                borderColor = if (lastCrashReport.isNullOrBlank()) EmeraldPulse.copy(alpha = 0.45f) else CoralAlert
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Crash Shield & Stability Diagnostic", style = MaterialTheme.typography.titleSmall)
                    StatusBadge(
                        label = if (lastCrashReport.isNullOrBlank()) "Healthy" else "Crash Captured",
                        color = if (lastCrashReport.isNullOrBlank()) EmeraldPulse else CoralAlert
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (lastCrashReport.isNullOrBlank()) {
                        "ব্যাকগ্রাউন্ড Accessibility স্ক্যানার (Facebook Reels সহ হেভি স্ক্রল অ্যাপ), সার্ভিস এবং WebView এখন সম্পূর্ণ সেফটি গার্ডে সুরক্ষিত। কোনো সাম্প্রতিক ক্র্যাশ পাওয়া যায়নি।"
                    } else {
                        lastCrashReport.take(900)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!lastCrashReport.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onClearCrashReport) {
                        Text("Clear Crash Report")
                    }
                }
            }
        }
        item {
            GlassOsCard {
                Text("Architecture & Honest Technical Boundaries", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                Text(
                    "• AI Brain: Direct HTTPS to Google Gemini API & OpenRouter API using Android Keystore AES-256-GCM key storage. No proxy server or mandatory cloud backend.\n" +
                        "• Local Virtual Linux Environment: Runs POSIX /system/bin/sh inside sandboxed virtual_env/, native or PyLite on-device Python 3 engine, Android V8 WebView JavaScript/TypeScript engine, and a localhost:8080 HTTP dev server. Stock unrooted Android cannot run a full KVM VM or bundle desktop Playwright Chromium binaries.\n" +
                        "• Browser + Virtual Hands: Multi-tab Chromium WebView DOM automation adapter plus explicit Android AccessibilityService gesture & node inspection with strict banking/OTP/password safeguards.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PermissionActionRow(
    title: String,
    status: String,
    isOk: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(status, style = MaterialTheme.typography.labelSmall, color = if (isOk) EmeraldPulse else AmberWarning)
        }
        OutlinedButton(onClick = onAction) { Text(actionLabel) }
    }
}
