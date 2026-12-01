package com.example.whatsapp

import android.app.ActivityManager
import android.content.Context
import com.example.ai.AiMessage
import com.example.ai.AiModelRouter
import com.example.ai.TaskComplexity
import com.example.storage.AgentRepository
import com.example.storage.AppSettings
import com.example.storage.SettingsDataStore
import com.example.storage.WhatsAppChatEntity
import com.example.storage.WhatsAppMessageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production WhatsApp AI Brain, Anti-Ban Engine, Group Clone, Story Responder & Self-Chat Copilot.
 * Keeps existing WhatsAppWebBridge (QR / Phone Link Code) & NotificationListenerService connection intact.
 */
class WhatsAppBotEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val repository: AgentRepository,
    private val settingsStore: SettingsDataStore,
    private val aiRouter: AiModelRouter,
    val webBridge: WhatsAppWebBridge,
    private val miniAiBrain: com.example.ai.LocalMiniAiBrain? = null,
    private val enableHumanTypingDelays: Boolean = true
) : WhatsAppWebBridge.BridgeListener {

    private val _state = MutableStateFlow(
        WaRuntimeState(
            notificationAccessGranted = WhatsAppNotificationService.isPermissionEnabled(context)
        )
    )
    val state: StateFlow<WaRuntimeState> = _state.asStateFlow()

    // Anti-Loop & Echo Guards
    private val botSentMessageIds: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    private val recentSelfBotTextCache = ConcurrentHashMap<String, Long>() // 25s self-chat echo guard
    private val processedSelfMsgIds = ConcurrentHashMap<String, Long>() // 10m self-chat ID guard
    private val recentInboundByChatAndBody = ConcurrentHashMap<String, Long>()
    private val recentInboundByBody = ConcurrentHashMap<String, Long>()
    private val recentBotOutgoingFingerprints = ConcurrentHashMap<String, Long>()
    private val lastUnreadScanByChat = ConcurrentHashMap<String, Long>()
    private val lastFilteredNoticeByChat = ConcurrentHashMap<String, Long>()

    // Anti-Ban Cooldowns & Daily Counters (reset by Asia/Dhaka date)
    private val lastDmReplyAtByChat = ConcurrentHashMap<String, Long>()
    private val lastGroupReplyAtByChat = ConcurrentHashMap<String, Long>()
    private val lastStoryReplyAtByPoster = ConcurrentHashMap<String, Long>()
    @Volatile
    private var activeDhakaDateKey: String = WaTimeContextHelper.nowDhaka().dateKey
    private val dailyReplyCounter = AtomicInteger(0)
    private val dailyBulkCounter = AtomicInteger(0)

    // Pending draft in Self-Chat Copilot
    @Volatile
    private var pendingSelfChatDraft: String = ""

    // Per-Chat Serial Queue & Dispatch Lock
    private val chatMutexes = ConcurrentHashMap<String, Mutex>()
    private val dispatchMutex = Mutex()
    private val bulkQueueMutex = Mutex()

    @Volatile
    private var ownerComputerTaskBridge: (suspend (String) -> String)? = null

    init {
        webBridge.setListener(this)
        refreshDhakaTelemetry()
    }

    fun attachComputerTaskBridge(bridge: suspend (String) -> String) {
        ownerComputerTaskBridge = bridge
    }

    fun refreshNotificationStatus() {
        val granted = WhatsAppNotificationService.isPermissionEnabled(context)
        _state.update { it.copy(notificationAccessGranted = granted) }
        refreshDhakaTelemetry()
        scope.launch(Dispatchers.IO) {
            runCatching {
                refreshRuntimeCounters(settingsStore.settings.first())
            }
        }
    }

    private fun refreshDhakaTelemetry() {
        val dhaka = WaTimeContextHelper.nowDhaka()
        _state.update {
            it.copy(
                dhakaClockLabel = "${dhaka.weekdayShort} ${dhaka.timeLabel}",
                dhakaPhaseLabel = dhaka.phase.label
            )
        }
    }

    private fun ensureDhakaDailyReset(nowMillis: Long = System.currentTimeMillis()): WaDhakaClockSnapshot {
        val dhaka = WaTimeContextHelper.nowDhaka(nowMillis)
        if (dhaka.dateKey != activeDhakaDateKey) {
            activeDhakaDateKey = dhaka.dateKey
            dailyReplyCounter.set(0)
            dailyBulkCounter.set(0)
        }
        _state.update {
            it.copy(
                dhakaClockLabel = "${dhaka.weekdayShort} ${dhaka.timeLabel}",
                dhakaPhaseLabel = dhaka.phase.label,
                dailyRepliesSent = dailyReplyCounter.get()
            )
        }
        return dhaka
    }

    override fun onOwnerPhoneDetected(phoneDigits: String) {
        _state.update { it.copy(detectedOwnerPhone = phoneDigits) }
        scope.launch(Dispatchers.IO) {
            runCatching {
                val current = settingsStore.settings.first()
                if (current.waOwnerPhone.isBlank() && phoneDigits.isNotBlank()) {
                    settingsStore.updateWhatsAppBotConfig(ownerPhone = "+$phoneDigits")
                }
            }
        }
    }

    override fun onStatusChanged(status: WaLinkStatus, detail: String) {
        _state.update {
            it.copy(
                linkStatus = status,
                pairingCode = webBridge.pairingCode.value,
                detectedOwnerPhone = webBridge.detectedOwnerPhone.value,
                statusDetail = detail,
                activeChatName = webBridge.activeChatName.value
            )
        }
    }

    override fun onChatsSynced(chats: List<WaSyncedChat>) {
        if (chats.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val settings = settingsStore.settings.first()
                if (!settings.waWebEnabled) return@runCatching
                chats.forEach { synced ->
                    val existing = repository.getWhatsAppChatByKey(synced.chatKey)
                    val updated = if (existing == null) {
                        val whitelistOnly = settings.waWhitelistOnlyMode
                        WhatsAppChatEntity(
                            chatKey = synced.chatKey,
                            displayName = synced.displayName,
                            isGroup = synced.isGroup,
                            autoReplyEnabled = if (whitelistOnly) false else if (synced.isGroup) settings.waDefaultAutoReplyGroup else settings.waDefaultAutoReplyDm,
                            antiLinkEnabled = if (whitelistOnly) false else synced.isGroup && settings.waGlobalAntiLink,
                            antiStickerEnabled = if (whitelistOnly) false else synced.isGroup && settings.waGlobalAntiSticker,
                            antiForwardEnabled = if (whitelistOnly) false else synced.isGroup && settings.waGlobalAntiForward,
                            commandsEnabled = !settings.waOwnerOnlyCommands,
                            lastMessagePreview = synced.lastPreview,
                            lastMessageAt = System.currentTimeMillis(),
                            unreadCount = synced.unreadCount,
                            groupAiMode = settings.waGroupAiMode
                        )
                    } else {
                        existing.copy(
                            displayName = synced.displayName,
                            lastMessagePreview = synced.lastPreview.ifBlank { existing.lastMessagePreview },
                            unreadCount = synced.unreadCount
                        )
                    }
                    repository.upsertWhatsAppChat(updated)
                }
            }
        }
    }

    override fun onUnreadChatDetected(chatName: String, isGroup: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val settings = settingsStore.settings.first()
                if (!settings.waWebEnabled) return@runCatching
                val chatKey = WaChatKeyHelper.normalize(chatName, isGroup)
                val chat = findMatchingChatRecord(chatName, isGroup)
                val isOwnerChat = !isGroup && (
                    WaAccessGuard.phoneMatches(
                        chatName,
                        settings.waOwnerPhone.ifBlank { webBridge.detectedOwnerPhone.value }
                    ) || chatName.equals("You", ignoreCase = true) ||
                        chatName.contains("Message Yourself", ignoreCase = true)
                    )
                val autoReplyAllowed = WaReplyPolicy.shouldAutoReply(
                    whitelistOnlyMode = settings.waWhitelistOnlyMode,
                    chatAutoReplyEnabled = chat?.autoReplyEnabled ?: false,
                    isGroup = isGroup,
                    defaultAutoReplyDm = settings.waDefaultAutoReplyDm,
                    defaultAutoReplyGroup = settings.waDefaultAutoReplyGroup
                )
                val moderationActive = (chat?.antiLinkEnabled ?: false) ||
                    (chat?.antiStickerEnabled ?: false) ||
                    (chat?.antiForwardEnabled ?: false) ||
                    (isGroup && (settings.waGlobalAntiLink || settings.waGlobalAntiSticker || settings.waGlobalAntiForward))
                if (!(isOwnerChat || autoReplyAllowed || moderationActive)) return@runCatching

                val now = System.currentTimeMillis()
                val prev = lastUnreadScanByChat[chatKey] ?: 0L
                if (now - prev < 4_000L) return@runCatching
                lastUnreadScanByChat[chatKey] = now

                if (!webBridge.activeChatName.value.equals(chatName, ignoreCase = true)) {
                    webBridge.openChatAndReadMessages(chatName, emitUnreadOnOpen = true)
                }
            }
        }
    }

    override fun onIncomingMessage(message: WaIncomingMessage) {
        scope.launch(Dispatchers.IO) {
            runCatching { processIncomingMessage(message) }
        }
    }

    fun onIncomingNotification(message: WaIncomingMessage) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val settings = settingsStore.settings.first()
                if (!settings.waNotificationReplyEnabled) return@runCatching
                processIncomingMessage(message)
            }
        }
    }

    suspend fun processIncomingMessage(message: WaIncomingMessage) {
        val jidLower = message.remoteJidHint.lowercase()
        if (jidLower.endsWith("@newsletter")) return
        if (jidLower.endsWith("@broadcast") && !message.isStory && !jidLower.contains("status@broadcast")) return

        val bodyClean = message.body.trim()
        if (bodyClean.isEmpty()) return

        if (message.domMessageId.isNotBlank() && botSentMessageIds.contains(message.domMessageId)) {
            return
        }

        val chatKey = if (message.isStory) {
            "story::${WaChatKeyHelper.normalize(message.posterJidOrName.ifBlank { message.senderName }, false)}"
        } else {
            WaChatKeyHelper.normalize(message.chatName, message.isGroup)
        }
        val mutex = chatMutexes.computeIfAbsent(chatKey) { Mutex() }

        mutex.withLock {
            val startedAt = System.currentTimeMillis()
            val dhaka = ensureDhakaDailyReset(startedAt)
            val normChat = WaAccessGuard.normalizeChatNameForDedup(message.chatName)
            val normBody = WaAccessGuard.normalizeTextForDedup(bodyClean)
            if (normBody.isEmpty()) return

            // 1. Anti-self-loop check against bot's own recent outgoing replies
            val outKeyExact = "$normChat::$normBody"
            val lastOutChatAt = recentBotOutgoingFingerprints[outKeyExact]
            val lastOutBodyAt = recentBotOutgoingFingerprints["body::$normBody"]
            if ((lastOutChatAt != null && startedAt - lastOutChatAt < 60_000L) ||
                (lastOutBodyAt != null && startedAt - lastOutBodyAt < 25_000L)
            ) {
                return
            }

            val settings = settingsStore.settings.first()
            if (!isSourceChannelEnabled(message.sourceChannel, settings)) {
                return
            }

            // 2. Story Handling (`status@broadcast`)
            if (message.isStory || jidLower.contains("status@broadcast")) {
                handleIncomingStory(message, startedAt)
                return
            }

            val effectiveOwnerPhone = settings.waOwnerPhone.ifBlank { webBridge.detectedOwnerPhone.value }
            val isOwner = WaAccessGuard.isOwnerMessage(
                message = message,
                configuredOwnerPhone = effectiveOwnerPhone,
                configuredOwnerName = settings.waOwnerName
            )
            val isSelfChat = !message.isGroup && (
                (effectiveOwnerPhone.isNotBlank() && WaAccessGuard.phoneMatches(message.chatName, effectiveOwnerPhone)) ||
                    message.chatName.equals("You", ignoreCase = true) ||
                    message.chatName.contains("Message Yourself", ignoreCase = true) ||
                    message.chatName.equals("Self", ignoreCase = true)
                )

            // 3. Self-Chat Echo & Anti-Loop Guards (25s text cache + 10m ID cache)
            if (isSelfChat && message.isFromMe) {
                val cachedAt = recentSelfBotTextCache[normBody]
                if (cachedAt != null && startedAt - cachedAt < 25_000L) return
                if (message.domMessageId.isNotBlank()) {
                    val prevIdAt = processedSelfMsgIds[message.domMessageId]
                    if (prevIdAt != null && startedAt - prevIdAt < 10 * 60_000L) return
                    processedSelfMsgIds[message.domMessageId] = startedAt
                }
            }

            // 4. Sliding cross-channel deduplication (WA_WEB DOM <-> Android NOTIFICATION)
            val chatBodyKey = "$normChat::$normBody"
            val lastSeenSameChat = recentInboundByChatAndBody[chatBodyKey]
            if (lastSeenSameChat != null && startedAt - lastSeenSameChat < 25_000L) return
            val lastSeenGlobalBody = recentInboundByBody[normBody]
            if (lastSeenGlobalBody != null && startedAt - lastSeenGlobalBody < 6_000L) return
            recentInboundByChatAndBody[chatBodyKey] = startedAt
            recentInboundByBody[normBody] = startedAt
            pruneOldFingerprints(startedAt)

            val parsedCmd = WaCommandParser.parse(bodyClean)

            // 5. Self-Chat Copilot (0 API Tokens remote control in Own Number / Message Yourself)
            if (isSelfChat && message.isFromMe && parsedCmd == null) {
                val isMediaSelf = message.mediaType != "NONE" && bodyClean.startsWith("[")
                val copilotCmd = WhatsAppSelfChatCopilotParser.parse(bodyClean, isMediaMessage = isMediaSelf)
                if (copilotCmd != null) {
                    handleSelfChatCommand(copilotCmd, message.chatName, bodyClean, settings, dhaka, startedAt)
                    return
                }
            }

            // 6. Owner Manual Takeover Pause (`takeoverPauseMs = 30 * 60 * 1000`) on External DM or Group
            if (message.isFromMe && !isSelfChat && parsedCmd == null) {
                val chat = ensureChatRecord(message.chatName, message.isGroup, bodyClean, settings)
                val pauseUntil = startedAt + settings.waTakeoverPauseMs
                repository.insertWhatsAppMessage(
                    WhatsAppMessageEntity(
                        chatKey = chat.chatKey,
                        chatName = chat.displayName,
                        senderName = "Owner (Manual)",
                        isFromMe = true,
                        isGroup = message.isGroup,
                        body = bodyClean,
                        messageType = "TEXT",
                        sourceChannel = message.sourceChannel,
                        timestamp = startedAt
                    )
                )
                repository.upsertWhatsAppChat(
                    chat.copy(
                        lastMessagePreview = "Owner: ${bodyClean.take(90)}",
                        lastMessageAt = startedAt,
                        takeoverPausedUntil = pauseUntil
                    )
                )
                appendEvent(
                    "TAKEOVER",
                    chat.displayName,
                    "Owner replied manually — AI paused 30 min until ${WaTimeContextHelper.nowDhaka(pauseUntil).timeLabel}",
                    1L
                )
                refreshRuntimeCounters(settings)
                return
            }

            val existingBeforeInsert = findMatchingChatRecord(message.chatName, message.isGroup)
            val prevTurnAt = existingBeforeInsert?.lastMessageAt ?: 0L
            val chat = ensureChatRecord(message.chatName, message.isGroup, bodyClean, settings)

            val msgType = when {
                parsedCmd != null -> "COMMAND"
                message.isSticker || message.mediaType == "STICKER" -> "STICKER"
                message.mediaType != "NONE" -> message.mediaType
                message.hasLink -> "LINK"
                else -> "TEXT"
            }
            repository.insertWhatsAppMessage(
                WhatsAppMessageEntity(
                    chatKey = chat.chatKey,
                    chatName = message.chatName,
                    senderName = if (isOwner && message.isFromMe) "Owner" else message.senderName,
                    isFromMe = message.isFromMe,
                    isGroup = message.isGroup,
                    body = bodyClean,
                    messageType = msgType,
                    sourceChannel = message.sourceChannel,
                    timestamp = startedAt
                )
            )

            seedContextLinesIfFresh(chat.chatKey, message, bodyClean, startedAt)

            // 7. Strict Owner-Only Dot Commands (`.ping`, `.ai`, `.gemini`, `.autoreply`, `.antilink`, `.groupai`, `.cmd`)
            if (parsedCmd != null) {
                val allowedToRunCmd = if (settings.waOwnerOnlyCommands) isOwner else (isOwner || chat.commandsEnabled)
                if (!allowedToRunCmd) {
                    _state.update { it.copy(blockedUnauthorizedCount = it.blockedUnauthorizedCount + 1) }
                    appendEvent(
                        "BLOCKED",
                        message.chatName,
                        "Unauthorized '${message.senderName}' tried '${bodyClean.take(40)}' — blocked.",
                        (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    )
                    return
                }
                handleInChatCommand(parsedCmd, chat, message, isSelfChat, settings, dhaka, startedAt)
                return
            }

            if (message.isFromMe) return

            // 8. Group Anti-Link / Anti-Sticker / Anti-Forward Moderation (works globally for groups even in Whitelist mode)
            val allowGroupGlobals = message.isGroup
            val antiLinkActive = chat.antiLinkEnabled || (allowGroupGlobals && settings.waGlobalAntiLink)
            val antiStickerActive = chat.antiStickerEnabled || (allowGroupGlobals && settings.waGlobalAntiSticker)
            val antiForwardActive = chat.antiForwardEnabled || (allowGroupGlobals && settings.waGlobalAntiForward)

            if (antiLinkActive && (message.hasLink || WaModerationDetector.containsLink(bodyClean))) {
                if (message.isGroup && message.senderIsAdmin) {
                    appendEvent("MODERATION", chat.displayName, "Group admin '${message.senderName}' link allowed.", 1L)
                } else {
                    val mentionTag = "@${message.senderName.ifBlank { "Member" }}"
                    executeModerationDelete(
                        chat = chat,
                        message = message,
                        reason = "🚫 $mentionTag গ্রুপে লিংক শেয়ার করা নিষেধ, তাই মেসেজটি ডিলিট করা হয়েছে।",
                        startedAt = startedAt
                    )
                    return
                }
            }

            if (antiStickerActive && (message.isSticker || WaModerationDetector.looksLikeStickerText(bodyClean))) {
                if (!message.isGroup || !message.senderIsAdmin) {
                    executeModerationDelete(
                        chat = chat,
                        message = message,
                        reason = "🚫 এই গ্রুপে স্টিকার বন্ধ আছে।",
                        startedAt = startedAt
                    )
                    return
                }
            }

            if (antiForwardActive && message.isForwarded) {
                executeModerationDelete(
                    chat = chat,
                    message = message,
                    reason = "🚫 ফরওয়ার্ডেড স্প্যাম মেসেজ সরানো হয়েছে।",
                    startedAt = startedAt
                )
                return
            }

            // 9. Contact Policy & Takeover Pause Gates
            val policy = WaContactPolicy.fromKey(chat.contactPolicy)
            if (policy == WaContactPolicy.MUTE_AI) {
                appendEvent("MUTED", chat.displayName, "Policy MUTE_AI active — saved to history only.", 1L)
                return
            }
            if (WaAntiBanCalculator.isTakeoverPaused(chat.takeoverPausedUntil, startedAt)) {
                appendEvent("PAUSED", chat.displayName, "Owner manual takeover active (30m) — AI paused.", 1L)
                return
            }

            // 10. Auto-Reply Policy Gate
            val matchedPhoneAutoReply = if (!chat.isGroup && !chat.autoReplyEnabled) {
                findMatchingChatRecord(message.chatName, isGroup = false)?.autoReplyEnabled ?: false
            } else false
            val shouldAutoReply = WaReplyPolicy.shouldAutoReply(
                whitelistOnlyMode = settings.waWhitelistOnlyMode,
                chatAutoReplyEnabled = chat.autoReplyEnabled,
                isGroup = message.isGroup,
                defaultAutoReplyDm = settings.waDefaultAutoReplyDm,
                defaultAutoReplyGroup = settings.waDefaultAutoReplyGroup,
                matchedPhoneAutoReplyEnabled = matchedPhoneAutoReply
            )
            if (!shouldAutoReply) {
                val lastFilterAt = lastFilteredNoticeByChat[chat.chatKey] ?: 0L
                if (startedAt - lastFilterAt > 30_000L) {
                    lastFilteredNoticeByChat[chat.chatKey] = startedAt
                    val reason = if (settings.waWhitelistOnlyMode) {
                        "Whitelist-Only ON — '${chat.displayName}'-এ Auto-Reply অন করুন অথবা Open Auto-Reply চালু করুন।"
                    } else {
                        "DM/Group Default Auto-Reply OFF — এই চ্যাটে বা Global Rules-এ Auto-Reply অন করুন।"
                    }
                    appendEvent("FILTERED", chat.displayName, reason, (System.currentTimeMillis() - startedAt).coerceAtLeast(1L))
                }
                return
            }

            // 11. Daily Safety Limit Check (Default 120 replies/day)
            if (dailyReplyCounter.get() >= settings.waDailyReplyLimit) {
                appendEvent(
                    "LIMIT",
                    chat.displayName,
                    "Daily limit (${settings.waDailyReplyLimit}) reached — saved message only.",
                    1L
                )
                return
            }

            // 12. Route Group vs DM (with Zero-Token Media & Cooldowns)
            if (message.isGroup) {
                handleGroupAiFlow(
                    chat = chat,
                    message = message,
                    bodyClean = bodyClean,
                    settings = settings,
                    dhaka = dhaka,
                    startedAt = startedAt
                )
            } else {
                handleDmAiFlow(
                    chat = chat,
                    message = message,
                    bodyClean = bodyClean,
                    policy = policy,
                    prevTurnAt = prevTurnAt,
                    settings = settings,
                    dhaka = dhaka,
                    startedAt = startedAt
                )
            }
        }
    }

    private suspend fun handleDmAiFlow(
        chat: WhatsAppChatEntity,
        message: WaIncomingMessage,
        bodyClean: String,
        policy: WaContactPolicy,
        prevTurnAt: Long,
        settings: AppSettings,
        dhaka: WaDhakaClockSnapshot,
        startedAt: Long
    ) {
        // Cooldown check per contact (3000..5000ms, or 2000ms for long_engage)
        val cooldown = WaAntiBanCalculator.effectiveDmCooldownMs(settings.waDmCooldownMs, policy)
        val lastAt = lastDmReplyAtByChat[chat.chatKey] ?: 0L
        if (startedAt - lastAt < cooldown) {
            appendEvent("COOLDOWN", chat.displayName, "DM cooldown active (${cooldown}ms) — skipped double reply.", 1L)
            return
        }

        // Zero-Token Media / Sticker handling in DM
        val isMediaOnly = message.mediaType != "NONE" && (bodyClean.startsWith("[") || message.isSticker)
        if (isMediaOnly) {
            val mediaRes = WaZeroTokenMediaAnalyzer.analyze(
                mediaType = message.mediaType,
                width = message.mediaWidth,
                height = message.mediaHeight,
                durationSec = message.mediaDurationSec,
                mimeType = message.mediaMime,
                caption = bodyClean.removeSurrounding("[", "]"),
                stickerExif = message.stickerEmojiOrExif,
                quotedText = message.quotedText,
                isStory = false
            )
            if (message.sourceChannel == "WA_WEB") {
                webBridge.sendReactionToMessage(chat.displayName, message.domMessageId, mediaRes.suggestedEmoji)
            }
            sendReplyWithHumanSimulation(
                chat = chat,
                replyText = mediaRes.suggestedHumanReply,
                sourceChannel = message.sourceChannel,
                domMessageId = message.domMessageId,
                isGroup = false,
                forceQuote = false,
                startedAt = startedAt,
                tag = "MEDIA_0TOK"
            )
            lastDmReplyAtByChat[chat.chatKey] = System.currentTimeMillis()
            return
        }

        val timeLapse = WaTimeContextHelper.classifyTimeLapse(prevTurnAt, startedAt)
        val tone = WaTone.fromKey(settings.waTone)

        // Policy: HOLD_WAIT uses 0 API tokens!
        if (policy == WaContactPolicy.HOLD_WAIT) {
            val holdReply = WaBrainPromptBuilder.buildOfflineEmotionalFallback(
                incomingBody = bodyClean,
                tone = tone,
                dhaka = dhaka,
                timeLapse = timeLapse,
                policy = policy,
                firstGreetingTemplate = settings.waFirstGreetingTemplate
            )
            sendReplyWithHumanSimulation(
                chat = chat,
                replyText = holdReply,
                sourceChannel = message.sourceChannel,
                domMessageId = message.domMessageId,
                isGroup = false,
                forceQuote = false,
                startedAt = startedAt,
                tag = "HOLD_0TOK"
            )
            lastDmReplyAtByChat[chat.chatKey] = System.currentTimeMillis()
            return
        }

        _state.update { it.copy(isGeneratingReply = true) }
        try {
            if (!settings.waAiBrainEnabled) {
                val offReply = WaBrainPromptBuilder.buildOfflineEmotionalFallback(
                    incomingBody = bodyClean,
                    tone = tone,
                    dhaka = dhaka,
                    timeLapse = timeLapse,
                    policy = policy,
                    firstGreetingTemplate = settings.waFirstGreetingTemplate
                )
                sendReplyWithHumanSimulation(
                    chat = chat,
                    replyText = offReply,
                    sourceChannel = message.sourceChannel,
                    domMessageId = message.domMessageId,
                    isGroup = false,
                    forceQuote = null,
                    startedAt = startedAt,
                    tag = "OFFLINE_FALLBACK"
                )
                lastDmReplyAtByChat[chat.chatKey] = System.currentTimeMillis()
                return
            }

            // Local Mini AI fast-path (only when normal policy, no custom topic, and not a fresh unknown contact)
            if (settings.miniAiEnabled && miniAiBrain != null &&
                chat.customTopicPrompt.isBlank() && policy == WaContactPolicy.NORMAL &&
                timeLapse != WaTimeLapseCategory.NEW_CONTACT
            ) {
                val miniHit = miniAiBrain.inferReply(
                    query = bodyClean,
                    minConfidence = (settings.miniAiTokenSaverConfidence + 0.04f).coerceAtMost(0.90f),
                    channel = "WHATSAPP"
                )
                if (miniHit != null) {
                    sendReplyWithHumanSimulation(
                        chat = chat,
                        replyText = miniHit.reply,
                        sourceChannel = message.sourceChannel,
                        domMessageId = message.domMessageId,
                        isGroup = false,
                        forceQuote = null,
                        startedAt = startedAt,
                        tag = "MINI_AI"
                    )
                    lastDmReplyAtByChat[chat.chatKey] = System.currentTimeMillis()
                    return
                }
            }

            val recentHistory = repository.getRecentWhatsAppMessages(chat.chatKey, limit = 18)
            val agentMemories = repository.getMemorySnapshot().take(5).map { "${it.memoryKey}: ${it.content}" }
            val dialect = WaDialectHelper.detectDistrictOrLanguage(bodyClean, chat.lastSummary)
            val systemPrompt = WaBrainPromptBuilder.buildDmSystemPrompt(
                basePersona = settings.waBotPersona,
                chatName = chat.displayName,
                tone = tone,
                policy = policy,
                dhaka = dhaka,
                timeLapse = timeLapse,
                detectedDialect = dialect,
                lastSummary = chat.lastSummary,
                firstGreetingTemplate = settings.waFirstGreetingTemplate,
                ownerBoundaries = settings.waOwnerBoundaries,
                customTopicPrompt = chat.customTopicPrompt,
                ownerMemoryLines = agentMemories
            )

            val conversation = mutableListOf<AiMessage>()
            recentHistory.dropLast(1).forEach { msg ->
                if (msg.messageType == "MODERATION" || msg.messageType == "COMMAND") return@forEach
                conversation.add(
                    AiMessage(
                        role = if (msg.isFromMe) "assistant" else "user",
                        content = msg.body
                    )
                )
            }
            conversation.add(AiMessage("user", bodyClean))

            val aiResult = aiRouter.complete(
                settings = settings,
                complexity = TaskComplexity.SIMPLE,
                systemPrompt = systemPrompt,
                messages = conversation,
                tools = emptyList(),
                fastMode = true
            )

            val raw = aiResult.getOrNull()?.text.orEmpty()
            val parsedJson = WaBrainPromptBuilder.parseDmAiJson(raw, fallbackDialect = dialect)
            val finalReply = parsedJson?.replyText?.takeIf { it.isNotBlank() }
                ?: WaBrainPromptBuilder.buildOfflineEmotionalFallback(
                    incomingBody = bodyClean,
                    tone = tone,
                    dhaka = dhaka,
                    timeLapse = timeLapse,
                    policy = policy,
                    firstGreetingTemplate = settings.waFirstGreetingTemplate
                )

            if (parsedJson != null && parsedJson.noteSummary.isNotBlank()) {
                saveOwnerNote(
                    chatName = chat.displayName,
                    summary = parsedJson.noteSummary,
                    urgency = parsedJson.noteUrgency,
                    settings = settings
                )
            }
            if (parsedJson != null && (parsedJson.detectedDistrict.isNotBlank() || parsedJson.noteSummary.isNotBlank())) {
                val updatedSummary = listOfNotNull(
                    parsedJson.detectedDistrict.takeIf { it.isNotBlank() }?.let { "Dialect: $it" },
                    parsedJson.noteSummary.takeIf { it.isNotBlank() } ?: chat.lastSummary.takeIf { it.isNotBlank() }
                ).joinToString(" | ").take(240)
                if (updatedSummary.isNotBlank()) {
                    repository.upsertWhatsAppChat(chat.copy(lastSummary = updatedSummary))
                }
            }

            if (settings.miniAiEnabled && raw.isNotBlank() && finalReply.isNotBlank()) {
                miniAiBrain?.learnFromCloudTurn(bodyClean, finalReply, channel = "WHATSAPP")
            }

            sendReplyWithHumanSimulation(
                chat = chat,
                replyText = finalReply,
                sourceChannel = message.sourceChannel,
                domMessageId = message.domMessageId,
                isGroup = false,
                forceQuote = null,
                startedAt = startedAt,
                tag = if (raw.isNotBlank()) "AI_REPLY" else "SMART_FALLBACK"
            )
            lastDmReplyAtByChat[chat.chatKey] = System.currentTimeMillis()
        } finally {
            _state.update { it.copy(isGeneratingReply = false) }
        }
    }

    private suspend fun handleGroupAiFlow(
        chat: WhatsAppChatEntity,
        message: WaIncomingMessage,
        bodyClean: String,
        settings: AppSettings,
        dhaka: WaDhakaClockSnapshot,
        startedAt: Long
    ) {
        if (!settings.waGroupAiEnabled || !settings.waAiBrainEnabled) return
        val groupMode = WaGroupAiMode.fromKey(chat.groupAiMode.ifBlank { settings.waGroupAiMode })
        val ownerMentionedByName = settings.waOwnerName.isNotBlank() &&
            bodyClean.contains(settings.waOwnerName, ignoreCase = true)
        val isMentionOrQuote = message.isMentioningMe || message.isQuotingMe || ownerMentionedByName

        if (groupMode == WaGroupAiMode.MENTION_ONLY && !isMentionOrQuote) {
            return
        }

        // Low-value 1-word pings in smart_blend stay silent
        val lowValueWords = setOf("ok", "okay", "hmm", "hm", "hlw", "hi", "k", "kk", "oh", "আচ্ছা", "হুম", "ওকে")
        val targetConfig = WaGroupTargetConfig.fromJson(chat.groupTargetConfigJson)
        val hasTargetMission = targetConfig != null && targetConfig.target.isNotBlank()
        val effectiveCooldown = WaAntiBanCalculator.effectiveGroupCooldownMs(settings.waGroupCooldownMs, hasTargetMission)
        val lastGroupAt = lastGroupReplyAtByChat[chat.chatKey] ?: 0L
        val onCooldown = (startedAt - lastGroupAt) < effectiveCooldown

        if (groupMode == WaGroupAiMode.SMART_BLEND && bodyClean.lowercase() in lowValueWords && !isMentionOrQuote) {
            return
        }

        // Handle media/sticker in Group with zero-token reaction (and optional short line if not on cooldown)
        val isMediaGroup = message.mediaType != "NONE" && (bodyClean.startsWith("[") || message.isSticker)
        if (isMediaGroup) {
            val mediaRes = WaZeroTokenMediaAnalyzer.analyze(
                mediaType = message.mediaType,
                width = message.mediaWidth,
                height = message.mediaHeight,
                durationSec = message.mediaDurationSec,
                mimeType = message.mediaMime,
                caption = bodyClean.removeSurrounding("[", "]"),
                stickerExif = message.stickerEmojiOrExif,
                quotedText = message.quotedText,
                isStory = false
            )
            if (message.sourceChannel == "WA_WEB") {
                webBridge.sendReactionToMessage(chat.displayName, message.domMessageId, mediaRes.suggestedEmoji)
                appendEvent("REACT", chat.displayName, "${message.senderName}: reacted ${mediaRes.suggestedEmoji}", 1L)
            }
            if (!onCooldown && (isMentionOrQuote || groupMode == WaGroupAiMode.ACTIVE_CHAT)) {
                sendReplyWithHumanSimulation(
                    chat = chat,
                    replyText = mediaRes.suggestedHumanReply,
                    sourceChannel = message.sourceChannel,
                    domMessageId = message.domMessageId,
                    isGroup = true,
                    forceQuote = true,
                    startedAt = startedAt,
                    tag = "GROUP_MEDIA"
                )
                lastGroupReplyAtByChat[chat.chatKey] = System.currentTimeMillis()
            }
            return
        }

        // During Group Cooldown -> never send text; react with tasteful emoji only if worthy
        if (onCooldown) {
            if (message.sourceChannel == "WA_WEB" && bodyClean.length >= 8) {
                val emoji = WaZeroTokenMediaAnalyzer.groupReactionPool.random()
                webBridge.sendReactionToMessage(chat.displayName, message.domMessageId, emoji)
                appendEvent("REACT", chat.displayName, "Cooldown emoji $emoji -> ${message.senderName}", 1L)
            }
            return
        }

        _state.update { it.copy(isGeneratingReply = true) }
        try {
            val dialect = WaDialectHelper.detectDistrictOrLanguage(bodyClean, chat.lastSummary)
            val tone = WaTone.fromKey(settings.waTone)
            val systemPrompt = WaBrainPromptBuilder.buildGroupSystemPrompt(
                groupName = chat.displayName,
                senderName = message.senderName,
                groupMode = groupMode,
                tone = tone,
                dhaka = dhaka,
                detectedDialect = dialect,
                customGroupPrompt = chat.customTopicPrompt,
                targetConfig = targetConfig,
                isMentionedOrQuoted = isMentionOrQuote
            )
            val history = repository.getRecentWhatsAppMessages(chat.chatKey, limit = 16)
            val convo = history.dropLast(1).map {
                AiMessage(if (it.isFromMe) "assistant" else "user", if (it.isFromMe) it.body else "${it.senderName}: ${it.body}")
            } + AiMessage("user", "${message.senderName}: $bodyClean")

            val aiRes = aiRouter.complete(
                settings = settings,
                complexity = TaskComplexity.SIMPLE,
                systemPrompt = systemPrompt,
                messages = convo,
                tools = emptyList(),
                fastMode = true
            )
            val raw = aiRes.getOrNull()?.text.orEmpty()
            val parsed = WaBrainPromptBuilder.parseGroupAiJson(raw)
                ?: if (isMentionOrQuote) {
                    WaGroupAiJsonResult(
                        action = "reply_and_react",
                        replyText = WaBrainPromptBuilder.buildOfflineEmotionalFallback(
                            incomingBody = bodyClean,
                            tone = tone,
                            dhaka = dhaka,
                            timeLapse = WaTimeLapseCategory.ACTIVE_CHAT,
                            policy = WaContactPolicy.NORMAL,
                            firstGreetingTemplate = settings.waFirstGreetingTemplate
                        ),
                        reactionEmoji = "👀",
                        shouldQuote = true
                    )
                } else {
                    WaGroupAiJsonResult(action = "silent")
                }

            if (parsed.action == "silent") return

            if ((parsed.action == "react" || parsed.action == "reply_and_react") &&
                parsed.reactionEmoji.isNotBlank() &&
                message.sourceChannel == "WA_WEB"
            ) {
                webBridge.sendReactionToMessage(chat.displayName, message.domMessageId, parsed.reactionEmoji)
                appendEvent("REACT", chat.displayName, "${parsed.reactionEmoji} -> ${message.senderName}", 1L)
            }

            if ((parsed.action == "reply" || parsed.action == "reply_and_react") && parsed.replyText.isNotBlank()) {
                sendReplyWithHumanSimulation(
                    chat = chat,
                    replyText = parsed.replyText,
                    sourceChannel = message.sourceChannel,
                    domMessageId = message.domMessageId,
                    isGroup = true,
                    forceQuote = parsed.shouldQuote || isMentionOrQuote,
                    startedAt = startedAt,
                    tag = "GROUP_AI"
                )
                lastGroupReplyAtByChat[chat.chatKey] = System.currentTimeMillis()
            }
        } finally {
            _state.update { it.copy(isGeneratingReply = false) }
        }
    }

    private suspend fun handleIncomingStory(message: WaIncomingMessage, startedAt: Long) {
        val settings = settingsStore.settings.first()
        if (!isSourceChannelEnabled(message.sourceChannel, settings)) return
        val poster = message.posterJidOrName.ifBlank { message.senderName }.trim()
        if (poster.isBlank()) return

        if (settings.waStoryWhitelistMode.equals("selected_only", ignoreCase = true)) {
            val allowedList = settings.waStoryWhitelistContacts.split(',', '\n')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
            val posterDigits = WaAccessGuard.extractPhoneDigits(poster)
            val matched = allowedList.any { entry ->
                poster.lowercase().contains(entry) ||
                    (posterDigits.length >= 8 && WaAccessGuard.phoneMatches(posterDigits, entry))
            }
            if (!matched) return
        }

        val lastStoryAt = lastStoryReplyAtByPoster[poster.lowercase()] ?: 0L
        if (startedAt - lastStoryAt < settings.waStoryCooldownMs) return

        val analysis = WaZeroTokenMediaAnalyzer.analyze(
            mediaType = message.mediaType.ifBlank { "IMAGE" },
            width = message.mediaWidth,
            height = message.mediaHeight,
            durationSec = message.mediaDurationSec,
            mimeType = message.mediaMime,
            caption = message.body,
            stickerExif = message.stickerEmojiOrExif,
            quotedText = "",
            isStory = true
        )
        if (enableHumanTypingDelays) {
            delay(WaAntiBanCalculator.humanReadingDelayMs())
        }
        val customNote = settings.waStoryCustomPrompt.trim()
        val finalReply = if (customNote.isNotBlank() && settings.waAiBrainEnabled) {
            val res = aiRouter.complete(
                settings = settings,
                complexity = TaskComplexity.SIMPLE,
                systemPrompt = "Reply naturally in 1st-person ('আমি') as one very short casual Bangla/English line to $poster's WhatsApp Story (${analysis.summary}). Never say 'স্যার' or act like an assistant. Extra rule: $customNote",
                messages = listOf(AiMessage("user", message.body.ifBlank { analysis.summary })),
                tools = emptyList(),
                fastMode = true
            )
            WaAccessGuard.sanitizeHumanReply(res.getOrNull()?.text.orEmpty()).ifBlank { analysis.suggestedHumanReply }
        } else {
            analysis.suggestedHumanReply
        }

        val chat = ensureChatRecord(poster, isGroup = false, preview = "[Story] ${analysis.summary}", settings = settings)
        if (WaAntiBanCalculator.isTakeoverPaused(chat.takeoverPausedUntil, startedAt)) return

        if (message.sourceChannel == "WA_WEB") {
            webBridge.sendReactionToMessage(poster, message.domMessageId, analysis.suggestedEmoji)
        }
        val sent = dispatchReply(chat.chatKey, poster, finalReply, message.sourceChannel, message.domMessageId)
        if (sent.isSuccess) {
            dailyReplyCounter.incrementAndGet()
            lastStoryReplyAtByPoster[poster.lowercase()] = System.currentTimeMillis()
            recordOutgoingBotMessage(chat, finalReply, "STORY_REPLY", System.currentTimeMillis() - startedAt)
            appendEvent("STORY", poster, "Reacted ${analysis.suggestedEmoji} + '$finalReply'", System.currentTimeMillis() - startedAt)
        }
    }

    private suspend fun handleSelfChatCommand(
        cmd: WaSelfChatCommand,
        selfChatName: String,
        rawText: String,
        settings: AppSettings,
        dhaka: WaDhakaClockSnapshot,
        startedAt: Long
    ) {
        val reply = when (cmd) {
            is WaSelfChatCommand.HelpMenu -> WhatsAppSelfChatCopilotParser.buildHelpGuide()
            is WaSelfChatCommand.StatusReport -> {
                val allChats = repository.getAllWhatsAppChatsSnapshot()
                val takeovers = allChats.count { WaAntiBanCalculator.isTakeoverPaused(it.takeoverPausedUntil, startedAt) }
                val unreadNotes = WaOwnerNote.parseList(settings.waOwnerNotesJson).count { !it.read }
                val memInfo = ActivityManager.MemoryInfo().also {
                    (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(it)
                }
                val availMb = memInfo.availMem / (1024L * 1024L)
                val totalMb = memInfo.totalMem / (1024L * 1024L)
                """
                📊 *System & Bot Live Report*
                • WA Web 24/7: ${if (settings.waWebEnabled) "ON" else "OFF"} (${webBridge.linkStatus.value.label})
                • Notif Quick-Reply: ${if (settings.waNotificationReplyEnabled) "ON" else "OFF"} (Listener=${if (_state.value.notificationAccessGranted) "Granted" else "Off"})
                • Virtual Hands: ${if (settings.virtualHandsEnabled) "ON" else "OFF"}
                • Global Anti-Link: ${if (settings.waGlobalAntiLink) "ON" else "OFF"}
                • Dhaka Clock: ${dhaka.weekdayShort} ${dhaka.timeLabel} (${dhaka.phase.label})
                • Free RAM: ${availMb}MB / ${totalMb}MB
                • Daily Replies: ${dailyReplyCounter.get()} / ${settings.waDailyReplyLimit}
                • Auto-Reply: ${if (!settings.waWhitelistOnlyMode && settings.waDefaultAutoReplyDm) "All DMs" else "Whitelist"} | Group AI: ${if (settings.waGroupAiEnabled) "ON" else "OFF"} | Brain: ${if (settings.waAiBrainEnabled) "ON" else "OFF"}
                • Active Tone: ${settings.waTone}
                • Unread Owner Notes: $unreadNotes | Active Takeovers: $takeovers
                """.trimIndent()
            }
            is WaSelfChatCommand.SetAutoReply -> {
                settingsStore.setWaWebEnabled(cmd.enable || settings.waWebEnabled)
                settingsStore.updateWhatsAppBotConfig(
                    defaultAutoReplyDm = cmd.enable,
                    whitelistOnlyMode = !cmd.enable
                )
                if (cmd.enable) "✅ সব DM-এ গ্লোবাল অটো-রিপ্লাই চালু হয়েছে।" else "⏸️ গ্লোবাল অটো-রিপ্লাই অফ করা হয়েছে (Whitelist মোড)।"
            }
            is WaSelfChatCommand.SetGroupAi -> {
                settingsStore.updateWhatsAppBotConfig(groupAiEnabled = cmd.enable)
                if (cmd.enable) "✅ গ্রুপ AI ক্লোন চালু হয়েছে।" else "⏸️ গ্রুপ AI ক্লোন অফ করা হয়েছে।"
            }
            is WaSelfChatCommand.SetAiBrain -> {
                settingsStore.updateWhatsAppBotConfig(aiBrainEnabled = cmd.enable)
                if (cmd.enable) "🧠 Cloud AI Brain চালু হয়েছে।" else "🛡️ AI Brain বন্ধ — এখন অফলাইন ইমোশনাল ফলব্যাক ব্যবহার হবে।"
            }
            is WaSelfChatCommand.SetTone -> {
                settingsStore.updateWhatsAppBotConfig(tone = cmd.tone.key)
                "🎭 টোন আপডেট হয়েছে: *${cmd.tone.banglaLabel}* (`${cmd.tone.key}`)"
            }
            is WaSelfChatCommand.SetDailyLimit -> {
                settingsStore.updateWhatsAppBotConfig(dailyReplyLimit = cmd.limit)
                "🛡️ ডেইলি সেফটি রিপ্লাই লিমিট সেট হয়েছে: *${cmd.limit} replies/day*"
            }
            is WaSelfChatCommand.ClearTakeovers -> {
                val all = repository.getAllWhatsAppChatsSnapshot()
                var cleared = 0
                for (c in all) {
                    if (c.takeoverPausedUntil > 0L) {
                        repository.upsertWhatsAppChat(c.copy(takeoverPausedUntil = 0L))
                        cleared++
                    }
                }
                refreshRuntimeCounters(settings)
                "🧹 সব টেকওভার পজ ($cleared টি চ্যাট) ক্লিয়ার করা হয়েছে — AI আবার সক্রিয়।"
            }
            is WaSelfChatCommand.SetStoryMode -> {
                settingsStore.updateWhatsAppBotConfig(storyWhitelistMode = cmd.mode)
                if (cmd.mode == "all") "👁️ স্টোরি অটো-রিয়্যাক্ট: এখন *সবার* স্টোরিতে চালু।"
                else "🎯 স্টোরি অটো-রিয়্যাক্ট: শুধু *সিলেক্টেড* কন্ট্যাক্টে চালু।"
            }
            is WaSelfChatCommand.SetContactPolicy -> {
                val targetChat = findMatchingChatRecord(cmd.targetPhoneOrName, isGroup = false)
                    ?: ensureChatRecord(cmd.targetPhoneOrName, isGroup = false, preview = "", settings = settings)
                val autoEn = cmd.policy != WaContactPolicy.MUTE_AI
                repository.upsertWhatsAppChat(
                    targetChat.copy(
                        contactPolicy = cmd.policy.key,
                        autoReplyEnabled = autoEn
                    )
                )
                "✅ *${targetChat.displayName}* রুল আপডেট: *${cmd.policy.banglaLabel}* (`${cmd.policy.key}`)"
            }
            is WaSelfChatCommand.MuteOneAllowOthers -> {
                val targetChat = findMatchingChatRecord(cmd.targetPhoneOrName, isGroup = false)
                    ?: ensureChatRecord(cmd.targetPhoneOrName, isGroup = false, preview = "", settings = settings)
                repository.upsertWhatsAppChat(
                    targetChat.copy(
                        contactPolicy = WaContactPolicy.MUTE_AI.key,
                        autoReplyEnabled = false
                    )
                )
                settingsStore.updateWhatsAppBotConfig(whitelistOnlyMode = false, defaultAutoReplyDm = true)
                "🔇 *${targetChat.displayName}* মিউট করা হয়েছে (কোনো SMS যাবে না) এবং বাকি সব DM-এ অটো-রিপ্লাই চালু করা হয়েছে।"
            }
            is WaSelfChatCommand.GroupSetAntiLink -> {
                val grp = findMatchingChatRecord(cmd.groupName, isGroup = true)
                    ?: ensureChatRecord(cmd.groupName, isGroup = true, preview = "", settings = settings)
                repository.upsertWhatsAppChat(grp.copy(antiLinkEnabled = cmd.enable))
                "✅ '${grp.displayName}' গ্রুপে Anti-Link ${if (cmd.enable) "চালু" else "বন্ধ"} করা হয়েছে।"
            }
            is WaSelfChatCommand.GroupSetAi -> {
                val grp = findMatchingChatRecord(cmd.groupName, isGroup = true)
                    ?: ensureChatRecord(cmd.groupName, isGroup = true, preview = "", settings = settings)
                repository.upsertWhatsAppChat(grp.copy(autoReplyEnabled = cmd.enable))
                "✅ '${grp.displayName}' গ্রুপে Group AI ${if (cmd.enable) "চালু" else "বন্ধ"} করা হয়েছে।"
            }
            is WaSelfChatCommand.GroupKickMember -> {
                val res = webBridge.kickGroupMember(cmd.groupName, cmd.memberTarget)
                res.fold(
                    onSuccess = { "✅ $it" },
                    onFailure = { "⚠️ ${it.message ?: "কিক করা যায়নি"}" }
                )
            }
            is WaSelfChatCommand.GroupMentionSay -> {
                val res = webBridge.sendGroupMentionMessage(cmd.groupName, cmd.mentionTarget, cmd.message)
                res.fold(
                    onSuccess = { "✅ $it" },
                    onFailure = { "⚠️ ${it.message ?: "মেনশন মেসেজ পাঠানো যায়নি"}" }
                )
            }
            is WaSelfChatCommand.DraftMessage -> {
                val draftText = if (settings.waAiBrainEnabled) {
                    val res = aiRouter.complete(
                        settings = settings,
                        complexity = TaskComplexity.SIMPLE,
                        systemPrompt = "Write one natural, ready-to-send 1st-person ('আমি') WhatsApp message in Bangla/English based on the request. Return ONLY the message text.",
                        messages = listOf(AiMessage("user", cmd.topic)),
                        tools = emptyList(),
                        fastMode = true
                    )
                    WaAccessGuard.sanitizeHumanReply(res.getOrNull()?.text.orEmpty())
                        .ifBlank { "হ্যালো, ${cmd.topic} সম্পর্কে একটু কথা বলতে চাচ্ছিলাম—সময় হলে জানাবেন।" }
                } else {
                    "হ্যালো, ${cmd.topic} সম্পর্কে একটু কথা বলতে চাচ্ছিলাম—সময় হলে জানাবেন।"
                }
                pendingSelfChatDraft = draftText
                "📝 *ড্রাফট প্রস্তুত:*\n\"$draftText\"\n\n👉 পাঠাতে লিখুন: `017... কে পাঠাও` অথবা বাতিল করতে `বাতিল` লিখুন।"
            }
            is WaSelfChatCommand.CancelPendingDraft -> {
                val had = pendingSelfChatDraft.isNotBlank()
                pendingSelfChatDraft = ""
                if (had) "❌ পেন্ডিং ড্রাফট বাতিল করা হয়েছে।" else "ℹ️ কোনো পেন্ডিং ড্রাফট নেই।"
            }
            is WaSelfChatCommand.SendToTarget -> {
                val textToSend = cmd.message.ifBlank { pendingSelfChatDraft }
                if (textToSend.isBlank()) {
                    "⚠️ পাঠানোর মতো কোনো মেসেজ বা ড্রাফট নেই।"
                } else {
                    pendingSelfChatDraft = ""
                    val res = sendManualOrAiMessage(
                        targetChatName = cmd.target,
                        isGroup = false,
                        messageOrPrompt = textToSend,
                        composeWithAi = false
                    )
                    res.fold(
                        onSuccess = { "✅ $it" },
                        onFailure = { "⚠️ পাঠানো যায়নি: ${it.message}" }
                    )
                }
            }
            is WaSelfChatCommand.MediaDiagnosticReport -> {
                val allChats = repository.getAllWhatsAppChatsSnapshot()
                val mutedCount = allChats.count { WaContactPolicy.fromKey(it.contactPolicy) == WaContactPolicy.MUTE_AI }
                val takeovers = allChats.count { WaAntiBanCalculator.isTakeoverPaused(it.takeoverPausedUntil, startedAt) }
                """
                🩺 *Media & Diagnostic Check (0 Tokens)*
                • WA Web: ${webBridge.linkStatus.value.label}
                • Notification Quick-Reply: ${if (_state.value.notificationAccessGranted) "Ready" else "Disabled"}
                • Daily Limit: ${dailyReplyCounter.get()}/${settings.waDailyReplyLimit}
                • Blockers -> Takeover Pauses: $takeovers | Muted Contacts: $mutedCount | AI Brain: ${settings.waAiBrainEnabled}
                • Anti-Ban Mode: Active (800-1800ms read + human typing)
                """.trimIndent()
            }
        }

        val normOut = WaAccessGuard.normalizeTextForDedup(reply)
        recentSelfBotTextCache[normOut] = System.currentTimeMillis()
        val sent = dispatchReply(WaChatKeyHelper.normalize(selfChatName, false), selfChatName, reply, "WA_WEB", "")
        val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        if (sent.isSuccess) {
            _state.update { it.copy(commandsExecutedCount = it.commandsExecutedCount + 1, lastLatencyMs = latency) }
            appendEvent("COPILOT", selfChatName, "${rawText.take(28)} -> OK", latency)
        } else {
            appendEvent("COPILOT_LOG", selfChatName, reply.take(120), latency)
        }
    }

    private suspend fun handleInChatCommand(
        cmd: WaCommandAction,
        chat: WhatsAppChatEntity,
        message: WaIncomingMessage,
        isSelfChat: Boolean,
        settings: AppSettings,
        dhaka: WaDhakaClockSnapshot,
        startedAt: Long
    ) {
        val replyText: String = when (cmd) {
            is WaCommandAction.ToggleAntiLink -> {
                if (cmd.queryOnly) {
                    if (isSelfChat) {
                        "🛡️ Global Anti-Link বর্তমানে ${if (settings.waGlobalAntiLink) "ON" else "OFF"} আছে।"
                    } else {
                        "🛡️ Anti-Link বর্তমানে ${if (chat.antiLinkEnabled) "ON" else "OFF"} আছে।"
                    }
                } else {
                    if (isSelfChat) {
                        settingsStore.updateWhatsAppBotConfig(globalAntiLink = cmd.enable)
                        repository.getAllWhatsAppChatsSnapshot()
                            .filter { it.isGroup }
                            .forEach { grp -> repository.upsertWhatsAppChat(grp.copy(antiLinkEnabled = cmd.enable)) }
                        if (cmd.enable) "✅ সব গ্রুপে Global Anti-Link Delete চালু হয়েছে — লিংক দিলেই ডিলিট হবে।"
                        else "⚪ সব গ্রুপে Global Anti-Link বন্ধ করা হয়েছে।"
                    } else {
                        repository.upsertWhatsAppChat(chat.copy(antiLinkEnabled = cmd.enable))
                        if (cmd.enable) "✅ '${chat.displayName}' চ্যাটে Anti-Link চালু হয়েছে — লিংক দিলে অটো-ডিলিট হবে।"
                        else "⚪ Anti-Link বন্ধ করা হয়েছে।"
                    }
                }
            }
            is WaCommandAction.ToggleAntiSticker -> {
                if (isSelfChat) {
                    settingsStore.updateWhatsAppBotConfig(globalAntiSticker = cmd.enable)
                    repository.getAllWhatsAppChatsSnapshot()
                        .filter { it.isGroup }
                        .forEach { grp -> repository.upsertWhatsAppChat(grp.copy(antiStickerEnabled = cmd.enable)) }
                    if (cmd.enable) "✅ সব গ্রুপে Global Anti-Sticker চালু হয়েছে।"
                    else "⚪ সব গ্রুপে Global Anti-Sticker বন্ধ করা হয়েছে।"
                } else {
                    repository.upsertWhatsAppChat(chat.copy(antiStickerEnabled = cmd.enable))
                    if (cmd.enable) "✅ Anti-Sticker চালু হয়েছে।" else "⚪ Anti-Sticker বন্ধ করা হয়েছে।"
                }
            }
            is WaCommandAction.ToggleAntiForward -> {
                if (isSelfChat) {
                    settingsStore.updateWhatsAppBotConfig(globalAntiForward = cmd.enable)
                    repository.getAllWhatsAppChatsSnapshot()
                        .filter { it.isGroup }
                        .forEach { grp -> repository.upsertWhatsAppChat(grp.copy(antiForwardEnabled = cmd.enable)) }
                    if (cmd.enable) "✅ সব গ্রুপে Global Anti-Forward চালু হয়েছে।"
                    else "⚪ সব গ্রুপে Global Anti-Forward বন্ধ করা হয়েছে।"
                } else {
                    repository.upsertWhatsAppChat(chat.copy(antiForwardEnabled = cmd.enable))
                    if (cmd.enable) "✅ Anti-Forward চালু হয়েছে।" else "⚪ Anti-Forward বন্ধ করা হয়েছে।"
                }
            }
            is WaCommandAction.ToggleAutoReply -> {
                if (cmd.queryOnly) {
                    if (isSelfChat) {
                        "🤖 Global Auto-Reply: DM=${if (!settings.waWhitelistOnlyMode && settings.waDefaultAutoReplyDm) "All DMs ON" else "Whitelist"}, Group=${if (settings.waDefaultAutoReplyGroup) "ON" else "OFF"}।"
                    } else {
                        "🤖 '${chat.displayName}' Auto-Reply বর্তমানে ${if (chat.autoReplyEnabled) "ON" else "OFF"}।"
                    }
                } else {
                    if (isSelfChat) {
                        settingsStore.setWaWebEnabled(cmd.enable || settings.waWebEnabled)
                        settingsStore.updateWhatsAppBotConfig(
                            defaultAutoReplyDm = cmd.enable,
                            whitelistOnlyMode = !cmd.enable
                        )
                        if (cmd.enable) "✅ সব DM-এ Global অটো-রিপ্লাই চালু হয়েছে!"
                        else "⏸️ Global অটো-রিপ্লাই বন্ধ করা হয়েছে (শুধু Whitelist মোড)।"
                    } else {
                        repository.upsertWhatsAppChat(chat.copy(autoReplyEnabled = cmd.enable))
                        if (cmd.enable) "✅ '${chat.displayName}'-এ AI অটো-রিপ্লাই চালু হয়েছে।"
                        else "⏸️ '${chat.displayName}'-এ অটো-রিপ্লাই বন্ধ করা হয়েছে।"
                    }
                }
            }
            is WaCommandAction.ToggleGroupAi -> {
                when {
                    cmd.queryOnly -> "🧠 Group AI: Global=${if (settings.waGroupAiEnabled) "ON" else "OFF"}, Mode=${chat.groupAiMode}"
                    cmd.mode != null -> {
                        repository.upsertWhatsAppChat(chat.copy(groupAiMode = cmd.mode, autoReplyEnabled = true))
                        settingsStore.updateWhatsAppBotConfig(groupAiEnabled = true, groupAiMode = cmd.mode)
                        "🎭 গ্রুপ AI মোড সেট হয়েছে: *${cmd.mode}*"
                    }
                    cmd.enable != null -> {
                        repository.upsertWhatsAppChat(chat.copy(autoReplyEnabled = cmd.enable))
                        settingsStore.updateWhatsAppBotConfig(groupAiEnabled = cmd.enable)
                        if (cmd.enable) "✅ Group AI চালু হয়েছে।" else "⏸️ Group AI বন্ধ করা হয়েছে।"
                    }
                    else -> "ℹ️ .groupai on | off | mode smart|mention|active"
                }
            }
            is WaCommandAction.ToggleCommands -> {
                repository.upsertWhatsAppChat(chat.copy(commandsEnabled = cmd.enable))
                if (cmd.enable) "✅ Bot Commands ON" else "⚪ Bot Commands OFF"
            }
            is WaCommandAction.Ping -> {
                val ms = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                "⚡ Online (${ms}ms • ${dhaka.timeLabel} Dhaka • Daily ${dailyReplyCounter.get()}/${settings.waDailyReplyLimit} • ${aiRouter.getActiveLabel(settings)})"
            }
            is WaCommandAction.ShowStatus -> {
                """
                📊 *${chat.displayName}* Status:
                • WA Web 24/7: ${if (settings.waWebEnabled) "ON" else "OFF"} | Notif Reply: ${if (settings.waNotificationReplyEnabled) "ON" else "OFF"} | Virtual Hands: ${if (settings.virtualHandsEnabled) "ON" else "OFF"}
                • Global Auto-Reply: ${if (!settings.waWhitelistOnlyMode && settings.waDefaultAutoReplyDm) "ALL DMs ON" else "Whitelist"} | Chat Reply: ${if (chat.autoReplyEnabled) "ON" else "OFF"}
                • Group Anti-Link: ${if (settings.waGlobalAntiLink || chat.antiLinkEnabled) "ON" else "OFF"} | Group AI: ${if (settings.waGroupAiEnabled) "ON (${settings.waGroupAiMode})" else "OFF"}
                • Daily Replies: ${dailyReplyCounter.get()}/${settings.waDailyReplyLimit} | Tone: ${settings.waTone}
                • AI Brain: ${aiRouter.getActiveLabel(settings)}
                """.trimIndent()
            }
            is WaCommandAction.ShowHelp -> WaCommandParser.helpText()
            is WaCommandAction.BroadcastSay -> cmd.text
            is WaCommandAction.AskAi -> {
                _state.update { it.copy(isGeneratingReply = true) }
                try {
                    val res = aiRouter.complete(
                        settings = settings,
                        complexity = TaskComplexity.SIMPLE,
                        systemPrompt = settings.waBotPersona,
                        messages = listOf(AiMessage("user", cmd.query)),
                        tools = emptyList(),
                        fastMode = true
                    )
                    val ans = WaAccessGuard.sanitizeHumanReply(res.getOrNull()?.text.orEmpty())
                        .ifBlank { res.exceptionOrNull()?.message ?: "Gemini উত্তর পাওয়া যায়নি।" }
                    sendReplyWithHumanSimulation(
                        chat = chat,
                        replyText = ans,
                        sourceChannel = message.sourceChannel,
                        domMessageId = message.domMessageId,
                        isGroup = chat.isGroup,
                        forceQuote = true,
                        startedAt = startedAt,
                        tag = "DOT_AI"
                    )
                } finally {
                    _state.update { it.copy(isGeneratingReply = false) }
                }
                return
            }
            is WaCommandAction.RunComputerTask -> {
                val bridge = ownerComputerTaskBridge
                if (bridge == null) {
                    "⚠️ AI Computer Task Bridge সংযুক্ত নেই।"
                } else {
                    _state.update { it.copy(isGeneratingReply = true) }
                    try {
                        bridge(cmd.taskPrompt)
                    } finally {
                        _state.update { it.copy(isGeneratingReply = false) }
                    }
                }
            }
        }

        val sent = dispatchReply(chat.chatKey, chat.displayName, replyText, message.sourceChannel, message.domMessageId)
        val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        if (sent.isSuccess) {
            recordOutgoingBotMessage(chat, replyText, "COMMAND", latency)
            _state.update {
                it.copy(commandsExecutedCount = it.commandsExecutedCount + 1, lastLatencyMs = latency)
            }
            appendEvent("COMMAND", chat.displayName, "${message.body.take(30)} -> OK", latency)
        } else {
            appendEvent("ERROR", chat.displayName, sent.exceptionOrNull()?.message ?: "Command reply failed", latency)
        }
    }

    private suspend fun sendReplyWithHumanSimulation(
        chat: WhatsAppChatEntity,
        replyText: String,
        sourceChannel: String,
        domMessageId: String,
        isGroup: Boolean,
        forceQuote: Boolean?,
        startedAt: Long,
        tag: String
    ) {
        if (enableHumanTypingDelays) {
            delay(WaAntiBanCalculator.humanReadingDelayMs())
            if (sourceChannel == "WA_WEB") {
                runCatching { webBridge.markChatRead(chat.displayName) }
                runCatching { webBridge.setComposingPresence(chat.displayName, true) }
            }
            delay(WaAntiBanCalculator.humanTypingDelayMs(replyText.length))
        }

        val shouldQuote = forceQuote ?: (!isGroup && WaAntiBanCalculator.shouldQuoteInDm())
        val quoteId = if (shouldQuote) domMessageId else ""

        val sendRes = try {
            dispatchReply(chat.chatKey, chat.displayName, replyText, sourceChannel, quoteId)
        } finally {
            if (enableHumanTypingDelays && sourceChannel == "WA_WEB") {
                runCatching { webBridge.setComposingPresence(chat.displayName, false) }
            }
        }

        val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        if (sendRes.isSuccess) {
            val countNow = dailyReplyCounter.incrementAndGet()
            recordOutgoingBotMessage(chat, replyText, "AI_REPLY", latency)
            _state.update {
                it.copy(
                    repliesSentCount = it.repliesSentCount + 1,
                    dailyRepliesSent = countNow,
                    lastLatencyMs = latency
                )
            }
            appendEvent(tag, chat.displayName, replyText.take(90), latency)
        } else {
            appendEvent("ERROR", chat.displayName, sendRes.exceptionOrNull()?.message ?: "Send failed", latency)
        }
    }

    private suspend fun executeModerationDelete(
        chat: WhatsAppChatEntity,
        message: WaIncomingMessage,
        reason: String,
        startedAt: Long
    ) {
        val delRes = webBridge.deleteOffendingMessage(chat.displayName, message.domMessageId, message.body)
        val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        val statusMsg = if (delRes.isSuccess) reason else "$reason (⚠️ সতর্কবার্তা)"

        dispatchReply(chat.chatKey, chat.displayName, statusMsg, message.sourceChannel, message.domMessageId)
        repository.insertWhatsAppMessage(
            WhatsAppMessageEntity(
                chatKey = chat.chatKey,
                chatName = chat.displayName,
                senderName = "Moderation Bot",
                isFromMe = true,
                isGroup = chat.isGroup,
                body = statusMsg,
                messageType = "MODERATION",
                sourceChannel = message.sourceChannel,
                deletedByModeration = delRes.isSuccess,
                latencyMs = latency
            )
        )
        _state.update { it.copy(moderatedCount = it.moderatedCount + 1, lastLatencyMs = latency) }
        appendEvent("MODERATION", chat.displayName, statusMsg, latency)
    }

    suspend fun sendManualOrAiMessage(
        targetChatName: String,
        isGroup: Boolean,
        messageOrPrompt: String,
        composeWithAi: Boolean
    ): Result<String> {
        val startedAt = System.currentTimeMillis()
        val cleanName = targetChatName.trim()
        if (cleanName.isBlank()) return Result.failure(IllegalArgumentException("Target contact, group name, or phone number required"))
        val settings = settingsStore.settings.first()
        val chat = ensureChatRecord(cleanName, isGroup, messageOrPrompt, settings)

        val finalBody = if (composeWithAi) {
            val history = repository.getRecentWhatsAppMessages(chat.chatKey, limit = 10)
            val convo = history.map {
                AiMessage(if (it.isFromMe) "assistant" else "user", "${it.senderName}: ${it.body}")
            } + AiMessage("user", "Write one natural 1st-person ('আমি') WhatsApp message from me for this goal (reply ONLY with the message text, never say 'স্যার'): $messageOrPrompt")
            val aiRes = aiRouter.complete(
                settings = settings,
                complexity = TaskComplexity.SIMPLE,
                systemPrompt = settings.waBotPersona,
                messages = convo,
                tools = emptyList(),
                fastMode = true
            )
            WaAccessGuard.sanitizeHumanReply(aiRes.getOrElse { return Result.failure(it) }.text)
        } else {
            messageOrPrompt.trim()
        }

        if (finalBody.isBlank()) return Result.failure(IllegalStateException("Message body cannot be empty"))

        val sendRes = dispatchReply(chat.chatKey, cleanName, finalBody, preferredChannel = "WA_WEB", quoteId = "")
        val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        if (sendRes.isSuccess) {
            recordOutgoingBotMessage(chat, finalBody, if (composeWithAi) "AI_REPLY" else "SENT", latency)
            _state.update { it.copy(repliesSentCount = it.repliesSentCount + 1, lastLatencyMs = latency) }
            appendEvent("SENT", cleanName, finalBody.take(100), latency)
            return Result.success("Sent to $cleanName (${latency}ms): $finalBody")
        }
        return sendRes
    }

    /**
     * Anti-Ban Bulk/Outreach Queue: 45s-90s random delay between recipients, 20/day daily cap.
     */
    suspend fun enqueueBulkOutreach(
        targets: List<String>,
        messageTemplate: String,
        composeWithAi: Boolean
    ): Result<Int> = bulkQueueMutex.withLock {
        ensureDhakaDailyReset()
        var sentCount = 0
        for ((idx, target) in targets.withIndex()) {
            if (dailyBulkCounter.get() >= WaAntiBanCalculator.DEFAULT_BULK_DAILY_LIMIT) {
                appendEvent("LIMIT", target, "Bulk daily safety cap (20/day) reached.", 1L)
                break
            }
            if (idx > 0 && enableHumanTypingDelays) {
                delay(WaAntiBanCalculator.randomBulkDelayMs())
            }
            val res = sendManualOrAiMessage(target, isGroup = false, messageTemplate, composeWithAi)
            if (res.isSuccess) {
                dailyBulkCounter.incrementAndGet()
                sentCount++
            }
        }
        Result.success(sentCount)
    }

    suspend fun executeScheduledDispatch(scheduleId: Long): Result<String> {
        val item = repository.getWhatsAppScheduleById(scheduleId)
            ?: return Result.failure(IllegalStateException("Schedule #$scheduleId not found"))
        if (item.status != "PENDING") return Result.success("Skipped (#$scheduleId status=${item.status})")

        val resolvedPrompt = item.messageTemplate
            .replace("{day}", item.dayIndex.toString())
            .replace("{total}", item.totalDays.toString())

        val res = sendManualOrAiMessage(
            targetChatName = item.targetDisplay,
            isGroup = item.isGroup,
            messageOrPrompt = resolvedPrompt,
            composeWithAi = item.useAiCompose
        )
        res.fold(
            onSuccess = { summary ->
                repository.updateWhatsAppSchedule(item.copy(status = "SENT", lastResult = summary.take(180)))
                _state.update { it.copy(scheduledSentCount = it.scheduledSentCount + 1) }
                appendEvent("SCHEDULED", item.targetDisplay, "Day ${item.dayIndex}/${item.totalDays}: ${summary.take(80)}", 0L)
            },
            onFailure = { err ->
                repository.updateWhatsAppSchedule(item.copy(status = "FAILED", lastResult = (err.message ?: "Dispatch failed").take(180)))
                appendEvent("ERROR", item.targetDisplay, "Schedule #${item.id} failed: ${err.message}", 0L)
            }
        )
        return res
    }

    suspend fun sweepDueScheduledDispatches(): Int {
        val due = repository.getDueWhatsAppSchedules(System.currentTimeMillis())
        var count = 0
        for (item in due) {
            if (executeScheduledDispatch(item.id).isSuccess) count++
        }
        return count
    }

    suspend fun configureChatRules(
        chatName: String,
        isGroup: Boolean,
        autoReply: Boolean? = null,
        antiLink: Boolean? = null,
        antiSticker: Boolean? = null,
        antiForward: Boolean? = null,
        commandsEnabled: Boolean? = null,
        customTopicPrompt: String? = null,
        contactPolicy: String? = null,
        groupAiMode: String? = null,
        groupTargetConfigJson: String? = null,
        clearTakeover: Boolean = false
    ): WhatsAppChatEntity {
        val settings = settingsStore.settings.first()
        val base = ensureChatRecord(chatName, isGroup, "", settings)
        val updated = base.copy(
            autoReplyEnabled = autoReply ?: base.autoReplyEnabled,
            antiLinkEnabled = antiLink ?: base.antiLinkEnabled,
            antiStickerEnabled = antiSticker ?: base.antiStickerEnabled,
            antiForwardEnabled = antiForward ?: base.antiForwardEnabled,
            commandsEnabled = commandsEnabled ?: base.commandsEnabled,
            customTopicPrompt = customTopicPrompt ?: base.customTopicPrompt,
            contactPolicy = contactPolicy ?: base.contactPolicy,
            groupAiMode = groupAiMode ?: base.groupAiMode,
            groupTargetConfigJson = groupTargetConfigJson ?: base.groupTargetConfigJson,
            takeoverPausedUntil = if (clearTakeover) 0L else base.takeoverPausedUntil
        )
        repository.upsertWhatsAppChat(updated)
        refreshRuntimeCounters(settings)
        return updated
    }

    suspend fun clearAllTakeovers(): Int {
        val settings = settingsStore.settings.first()
        val all = repository.getAllWhatsAppChatsSnapshot()
        var count = 0
        for (c in all) {
            if (c.takeoverPausedUntil > 0L) {
                repository.upsertWhatsAppChat(c.copy(takeoverPausedUntil = 0L))
                count++
            }
        }
        refreshRuntimeCounters(settings)
        return count
    }

    fun observeMessagesForChat(chatKey: String): Flow<List<WhatsAppMessageEntity>> =
        repository.observeWhatsAppMessages(chatKey)

    private suspend fun dispatchReply(
        chatKey: String,
        chatName: String,
        replyText: String,
        preferredChannel: String,
        quoteId: String = ""
    ): Result<String> = dispatchMutex.withLock {
        val now = System.currentTimeMillis()
        val normChat = WaAccessGuard.normalizeChatNameForDedup(chatName)
        val normBody = WaAccessGuard.normalizeTextForDedup(replyText)
        recentBotOutgoingFingerprints["$normChat::$normBody"] = now
        recentBotOutgoingFingerprints["body::$normBody"] = now
        recentSelfBotTextCache[normBody] = now
        if (quoteId.isNotBlank()) trackSentMessageId(quoteId)

        if (preferredChannel == "NOTIFICATION" &&
            WhatsAppNotificationService.sendQuickReply(context, chatKey, chatName, replyText)
        ) {
            return@withLock Result.success("Sent via Background Notification Quick-Reply")
        }

        if (webBridge.linkStatus.value == WaLinkStatus.LINKED) {
            val webRes = webBridge.sendMessageToChat(chatName, replyText, quoteDomMessageId = quoteId)
            if (webRes.isSuccess) return@withLock webRes
        }

        if (WhatsAppNotificationService.sendQuickReply(context, chatKey, chatName, replyText)) {
            return@withLock Result.success("Sent via Background Notification Quick-Reply")
        }

        return@withLock if (preferredChannel == "NOTIFICATION") {
            Result.failure(IllegalStateException("Link WhatsApp Web OR enable Notification Access for quick-reply."))
        } else {
            Result.failure(IllegalStateException("WhatsApp Web not linked yet and no active quick-reply notification for '$chatName'."))
        }
    }

    private fun trackSentMessageId(id: String) {
        if (id.isBlank()) return
        synchronized(botSentMessageIds) {
            botSentMessageIds.add(id)
            if (botSentMessageIds.size > 500) {
                val it = botSentMessageIds.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }
    }

    private suspend fun saveOwnerNote(chatName: String, summary: String, urgency: String, settings: AppSettings) {
        val current = WaOwnerNote.parseList(settings.waOwnerNotesJson).toMutableList()
        val newNote = WaOwnerNote(
            id = com.example.runtime.MonotonicIdGenerator.nextId(),
            chatName = chatName,
            summary = summary.take(180),
            urgency = urgency
        )
        current.add(0, newNote)
        settingsStore.updateWhatsAppBotConfig(ownerNotesJson = WaOwnerNote.serializeList(current))
        _state.update { it.copy(unreadNotesCount = current.count { n -> !n.read }) }
    }

    private suspend fun refreshRuntimeCounters(settings: AppSettings) {
        val now = System.currentTimeMillis()
        val takeovers = runCatching {
            repository.getAllWhatsAppChatsSnapshot().count { WaAntiBanCalculator.isTakeoverPaused(it.takeoverPausedUntil, now) }
        }.getOrDefault(0)
        val unreadNotes = WaOwnerNote.parseList(settings.waOwnerNotesJson).count { !it.read }
        _state.update {
            it.copy(
                dailyRepliesSent = dailyReplyCounter.get(),
                dailyReplyLimit = settings.waDailyReplyLimit,
                unreadNotesCount = unreadNotes,
                activeTakeoverCount = takeovers,
                activeTone = settings.waTone,
                groupAiEnabled = settings.waGroupAiEnabled,
                aiBrainEnabled = settings.waAiBrainEnabled
            )
        }
    }

    private suspend fun seedContextLinesIfFresh(
        chatKey: String,
        message: WaIncomingMessage,
        bodyClean: String,
        startedAt: Long
    ) {
        if (message.recentContextLines.isEmpty() || message.isFromMe) return
        val existingCount = repository.getRecentWhatsAppMessages(chatKey, limit = 3).size
        if (existingCount <= 1) {
            message.recentContextLines.dropLast(1).takeLast(6).forEach { line ->
                val isMe = line.startsWith("Me:", ignoreCase = true)
                val sender = if (isMe) "Me" else line.substringBefore(":").trim().ifBlank { message.senderName }
                val content = line.substringAfter(":", line).trim()
                if (content.isNotBlank() && content != bodyClean) {
                    repository.insertWhatsAppMessage(
                        WhatsAppMessageEntity(
                            chatKey = chatKey,
                            chatName = message.chatName,
                            senderName = sender,
                            isFromMe = isMe,
                            isGroup = message.isGroup,
                            body = content,
                            messageType = "TEXT",
                            sourceChannel = message.sourceChannel,
                            timestamp = startedAt - 1000L
                        )
                    )
                }
            }
        }
    }

    private suspend fun findMatchingChatRecord(chatName: String, isGroup: Boolean): WhatsAppChatEntity? {
        for (key in WaChatKeyHelper.lookupKeys(chatName, isGroup)) {
            val hit = repository.getWhatsAppChatByKey(key)
            if (hit != null) return hit
        }
        if (!isGroup && WaAccessGuard.extractPhoneDigits(chatName).length >= 8) {
            val all = repository.whatsAppChats.first()
            return all.firstOrNull { !it.isGroup && WaAccessGuard.phoneMatches(it.displayName, chatName) }
        }
        return null
    }

    private suspend fun ensureChatRecord(
        chatName: String,
        isGroup: Boolean,
        preview: String,
        settings: AppSettings
    ): WhatsAppChatEntity {
        val cleanName = WaChatKeyHelper.fallbackDisplayName(chatName)
        val chatKey = WaChatKeyHelper.normalize(cleanName, isGroup)
        val existing = repository.getWhatsAppChatByKey(chatKey)
            ?: findMatchingChatRecord(cleanName, isGroup)
        val record = if (existing == null) {
            val whitelistOnly = settings.waWhitelistOnlyMode
            WhatsAppChatEntity(
                chatKey = chatKey,
                displayName = cleanName,
                isGroup = isGroup,
                autoReplyEnabled = if (whitelistOnly) false else if (isGroup) settings.waDefaultAutoReplyGroup else settings.waDefaultAutoReplyDm,
                antiLinkEnabled = isGroup && settings.waGlobalAntiLink,
                antiStickerEnabled = isGroup && settings.waGlobalAntiSticker,
                antiForwardEnabled = isGroup && settings.waGlobalAntiForward,
                commandsEnabled = !settings.waOwnerOnlyCommands,
                lastMessagePreview = preview.take(100),
                lastMessageAt = System.currentTimeMillis(),
                groupAiMode = settings.waGroupAiMode
            )
        } else {
            existing.copy(
                displayName = cleanName,
                lastMessagePreview = preview.ifBlank { existing.lastMessagePreview }.take(100),
                lastMessageAt = System.currentTimeMillis()
            )
        }
        repository.upsertWhatsAppChat(record)
        return record
    }

    private suspend fun recordOutgoingBotMessage(
        chat: WhatsAppChatEntity,
        text: String,
        type: String,
        latencyMs: Long
    ) {
        repository.insertWhatsAppMessage(
            WhatsAppMessageEntity(
                chatKey = chat.chatKey,
                chatName = chat.displayName,
                senderName = "AI Bot",
                isFromMe = true,
                isGroup = chat.isGroup,
                body = text,
                messageType = type,
                sourceChannel = if (webBridge.linkStatus.value == WaLinkStatus.LINKED) "WA_WEB" else "NOTIFICATION",
                latencyMs = latencyMs
            )
        )
        repository.upsertWhatsAppChat(
            chat.copy(
                lastMessagePreview = "Bot: ${text.take(90)}",
                lastMessageAt = System.currentTimeMillis(),
                unreadCount = 0
            )
        )
    }

    private fun appendEvent(kind: String, chatName: String, summary: String, latencyMs: Long) {
        val ev = WaBotEvent(kind = kind, chatName = chatName, summary = summary, latencyMs = latencyMs)
        _state.update { st ->
            st.copy(recentEvents = (listOf(ev) + st.recentEvents).take(40))
        }
    }

    private fun pruneOldFingerprints(now: Long) {
        if (recentInboundByChatAndBody.size > 200) {
            recentInboundByChatAndBody.entries.removeIf { now - it.value > 35_000L }
        }
        if (recentInboundByBody.size > 150) {
            recentInboundByBody.entries.removeIf { now - it.value > 15_000L }
        }
        if (recentBotOutgoingFingerprints.size > 150) {
            recentBotOutgoingFingerprints.entries.removeIf { now - it.value > 65_000L }
        }
        if (recentSelfBotTextCache.size > 150) {
            recentSelfBotTextCache.entries.removeIf { now - it.value > 30_000L }
        }
        if (processedSelfMsgIds.size > 250) {
            processedSelfMsgIds.entries.removeIf { now - it.value > 10 * 60_000L }
        }
    }

    companion object {
        fun isSourceChannelEnabled(sourceChannel: String, settings: AppSettings): Boolean {
            return if (sourceChannel == "NOTIFICATION") {
                settings.waNotificationReplyEnabled
            } else {
                settings.waWebEnabled
            }
        }
    }
}
