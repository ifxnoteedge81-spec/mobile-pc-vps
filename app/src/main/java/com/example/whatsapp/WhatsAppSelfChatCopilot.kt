package com.example.whatsapp

/**
 * Own-Number Self-Chat Copilot ("Message Yourself").
 * Executes remote control, contact rules, group moderation, status/RAM checks,
 * and draft/send flows using ZERO cloud AI tokens for all control commands.
 */
sealed class WaSelfChatCommand {
    data object HelpMenu : WaSelfChatCommand()
    data object StatusReport : WaSelfChatCommand()
    data class SetAutoReply(val enable: Boolean) : WaSelfChatCommand()
    data class SetGroupAi(val enable: Boolean) : WaSelfChatCommand()
    data class SetAiBrain(val enable: Boolean) : WaSelfChatCommand()
    data class SetTone(val tone: WaTone) : WaSelfChatCommand()
    data class SetDailyLimit(val limit: Int) : WaSelfChatCommand()
    data object ClearTakeovers : WaSelfChatCommand()
    data class SetStoryMode(val mode: String) : WaSelfChatCommand() // "all" or "selected_only"
    data class SetContactPolicy(val targetPhoneOrName: String, val policy: WaContactPolicy) : WaSelfChatCommand()
    data class MuteOneAllowOthers(val targetPhoneOrName: String) : WaSelfChatCommand()
    data class GroupKickMember(val groupName: String, val memberTarget: String) : WaSelfChatCommand()
    data class GroupSetAntiLink(val groupName: String, val enable: Boolean) : WaSelfChatCommand()
    data class GroupSetAi(val groupName: String, val enable: Boolean) : WaSelfChatCommand()
    data class GroupMentionSay(val groupName: String, val mentionTarget: String, val message: String) : WaSelfChatCommand()
    data class DraftMessage(val topic: String) : WaSelfChatCommand()
    data class SendToTarget(val target: String, val message: String) : WaSelfChatCommand()
    data object CancelPendingDraft : WaSelfChatCommand()
    data object MediaDiagnosticReport : WaSelfChatCommand()
}

object WhatsAppSelfChatCopilotParser {
    private val phoneRegex = Regex("""(\+?\d[\d\s\-]{7,16}\d)""")

    fun parse(rawText: String, isMediaMessage: Boolean = false): WaSelfChatCommand? {
        if (isMediaMessage) return WaSelfChatCommand.MediaDiagnosticReport
        val trimmed = rawText.trim()
        if (trimmed.isBlank()) return null
        val lower = trimmed.lowercase()

        // Never intercept explicit dot/bang/slash commands (.ai, .gemini, .ping, .cmd)
        if (trimmed.first() in setOf('.', '!', '/')) return null

        if (lower in setOf("help", "menu", "কমান্ড", "মেনু", "হেল্প")) {
            return WaSelfChatCommand.HelpMenu
        }
        if (lower in setOf("cancel", "বাতিল", "বাদ দাও", "ক্যানসেল")) {
            return WaSelfChatCommand.CancelPendingDraft
        }
        if (lower in setOf("স্ট্যাটাস", "status", "ram", "খবর", "অবস্থা", "রিপোর্ট")) {
            return WaSelfChatCommand.StatusReport
        }

        // Takeover clear
        if ((lower.contains("টেকওভার") || lower.contains("takeover")) &&
            (lower.contains("ক্লিয়ার") || lower.contains("clear") || lower.contains("রিসেট"))
        ) {
            return WaSelfChatCommand.ClearTakeovers
        }

        // Daily limit: "ডেইলি লিমিট 150 করো" / "daily limit 150"
        val limitMatch = Regex("""(?:ডেইলি\s*লিমিট|daily\s*limit)\s*(\d{1,3})""", RegexOption.IGNORE_CASE).find(trimmed)
        if (limitMatch != null) {
            val n = limitMatch.groupValues[1].toIntOrNull()?.coerceIn(1, 500) ?: 120
            return WaSelfChatCommand.SetDailyLimit(n)
        }

        // Tone switching: "টোন ফর্মাল/পোলাইট/ফ্লার্টি/কড়া করো"
        if (lower.contains("টোন") || lower.contains("tone")) {
            val tone = when {
                lower.contains("ফর্মাল") || lower.contains("formal") -> WaTone.EXECUTIVE_FORMAL
                lower.contains("পোলাইট") || lower.contains("polite") || lower.contains("নম্র") -> WaTone.WARM_POLITE
                lower.contains("ফ্লার্টি") || lower.contains("flirt") || lower.contains("উইটি") || lower.contains("দুষ্টু") -> WaTone.WITTY_FLIRTY
                lower.contains("কড়া") || lower.contains("sharp") || lower.contains("hard") -> WaTone.SHARP_SHUT_DOWN
                else -> null
            }
            if (tone != null) return WaSelfChatCommand.SetTone(tone)
        }

        // Story mode: "স্টোরি সবার/সিলেক্ট করো"
        if (lower.contains("স্টোরি") || lower.contains("story") || lower.contains("status")) {
            if (lower.contains("সবার") || lower.contains("all")) {
                return WaSelfChatCommand.SetStoryMode("all")
            }
            if (lower.contains("সিলেক্ট") || lower.contains("select")) {
                return WaSelfChatCommand.SetStoryMode("selected_only")
            }
        }

        // Group remote controls: "[গ্রুপ] গ্রুপের 017... কে কিক আউট করে দাও"
        val kickMatch = Regex("""(.+?)\s*গ্রুপের\s+(.+?)\s*কে\s*(?:কিক\s*আউট|রিমুভ|বের)\s*""", RegexOption.IGNORE_CASE).find(trimmed)
        if (kickMatch != null) {
            val grp = cleanGroupName(kickMatch.groupValues[1])
            val member = kickMatch.groupValues[2].trim()
            if (grp.isNotBlank() && member.isNotBlank()) {
                return WaSelfChatCommand.GroupKickMember(grp, member)
            }
        }

        // "[গ্রুপ] গ্রুপে অ্যান্টি-লিংক অন/অফ করো"
        val grpAntiLinkMatch = Regex("""(.+?)\s*গ্রুপে\s+(?:অ্যান্টি[- ]?লিংক|এন্টি[- ]?লিংক|anti[- ]?link)\s+(অন|অফ|on|off|চালু|বন্ধ)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (grpAntiLinkMatch != null) {
            val grp = cleanGroupName(grpAntiLinkMatch.groupValues[1])
            val enable = isEnableWord(grpAntiLinkMatch.groupValues[2])
            if (grp.isNotBlank()) return WaSelfChatCommand.GroupSetAntiLink(grp, enable)
        }

        // "[গ্রুপ] গ্রুপে গ্রুপ এআই অন/অফ করো"
        val grpAiMatch = Regex("""(.+?)\s*গ্রুপে\s+(?:গ্রুপ\s*এআই|group\s*ai)\s+(অন|অফ|on|off|চালু|বন্ধ)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (grpAiMatch != null) {
            val grp = cleanGroupName(grpAiMatch.groupValues[1])
            val enable = isEnableWord(grpAiMatch.groupValues[2])
            if (grp.isNotBlank()) return WaSelfChatCommand.GroupSetAi(grp, enable)
        }

        // "[গ্রুপ] গ্রুপে [নাম/নাম্বার] কে মেনশন করে বলো ..."
        val grpMentionMatch = Regex("""(.+?)\s*গ্রুপে\s+(.+?)\s*কে\s*মেনশন\s*করে\s*বলো\s+(.+)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (grpMentionMatch != null) {
            val grp = cleanGroupName(grpMentionMatch.groupValues[1])
            val member = grpMentionMatch.groupValues[2].trim()
            val msg = grpMentionMatch.groupValues[3].trim()
            if (grp.isNotBlank() && member.isNotBlank() && msg.isNotBlank()) {
                return WaSelfChatCommand.GroupMentionSay(grp, member, msg)
            }
        }

        // Mute one number, allow others: "017... এই নাম্বারে কোনো এসএমএস করবা না, বাকিগুলোতে করবা"
        if ((lower.contains("কোনো এসএমএস করবা না") || lower.contains("sms korba na") || lower.contains("রিপ্লাই দিবা না")) &&
            (lower.contains("বাকি") || lower.contains("others"))
        ) {
            val phone = phoneRegex.find(trimmed)?.value?.replace(Regex("\\s+"), "")
            val target = phone ?: trimmed.substringBefore("এই নাম্বারে").trim()
            if (target.isNotBlank()) {
                return WaSelfChatCommand.MuteOneAllowOthers(target)
            }
        }

        // Contact policy rules: "017... কে হোল্ডে রাখো / দীর্ঘক্ষণ কথা বলো / অফ করে দাও / নরমাল করো"
        val policyMatch = Regex("""(.+?)\s*কে\s+(হোল্ডে রাখো|হোল্ড করো|হোল্ড|দীর্ঘক্ষণ কথা বলো|দীর্ঘক্ষণ কথা|অফ করে দাও|মিউট করো|বন্ধ করো|নরমাল করো|নরমাল)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (policyMatch != null) {
            val target = policyMatch.groupValues[1].trim()
            val actionRaw = policyMatch.groupValues[2].lowercase()
            val policy = when {
                actionRaw.contains("হোল্ড") -> WaContactPolicy.HOLD_WAIT
                actionRaw.contains("দীর্ঘক্ষণ") -> WaContactPolicy.LONG_ENGAGE
                actionRaw.contains("অফ") || actionRaw.contains("মিউট") || actionRaw.contains("বন্ধ") -> WaContactPolicy.MUTE_AI
                else -> WaContactPolicy.NORMAL
            }
            if (target.isNotBlank()) return WaSelfChatCommand.SetContactPolicy(target, policy)
        }

        // Global toggles: "অটোরিপ্লাই অন/অফ", "গ্রুপ এআই অন/অফ", "এআই ব্রেইন অন/অফ"
        val globalToggleMatch = Regex("""^(অটোরিপ্লাই|অটো-রিপ্লাই|autoreply|গ্রুপ\s*এআই|group\s*ai|এআই\s*ব্রেইন|ai\s*brain)\s+(অন|অফ|on|off|চালু|বন্ধ)(?:\s+করো)?$""", RegexOption.IGNORE_CASE).find(trimmed)
        if (globalToggleMatch != null) {
            val key = globalToggleMatch.groupValues[1].lowercase()
            val en = isEnableWord(globalToggleMatch.groupValues[2])
            return when {
                key.contains("গ্রুপ") || key.contains("group") -> WaSelfChatCommand.SetGroupAi(en)
                key.contains("ব্রেইন") || key.contains("brain") -> WaSelfChatCommand.SetAiBrain(en)
                else -> WaSelfChatCommand.SetAutoReply(en)
            }
        }

        // Draft message: "আমার জন্য একটা মেসেজ ড্রাফট করো [বিষয়]"
        val draftMatch = Regex("""^(?:আমার জন্য\s+)?(?:একটা\s+)?(?:মেসেজ\s*)?ড্রাফট\s*করো\s+(.+)$""", RegexOption.IGNORE_CASE).find(trimmed)
        if (draftMatch != null) {
            return WaSelfChatCommand.DraftMessage(draftMatch.groupValues[1].trim())
        }

        // Direct send: "017... কে পাঠাও [মেসেজ]" or "017... কে পাঠাও" (uses pending draft)
        val sendMatch = Regex("""^(.+?)\s*কে\s*পাঠাও(?:\s+(.+))?$""", RegexOption.IGNORE_CASE).find(trimmed)
        if (sendMatch != null) {
            val target = sendMatch.groupValues[1].trim()
            val msg = sendMatch.groupValues[2].trim()
            if (target.isNotBlank()) return WaSelfChatCommand.SendToTarget(target, msg)
        }

        return null
    }

    private fun cleanGroupName(raw: String): String =
        raw.trim().removePrefix("[").removeSuffix("]").trim()

    private fun isEnableWord(raw: String): Boolean {
        val w = raw.trim().lowercase()
        return w == "অন" || w == "on" || w == "চালু" || w == "true"
    }

    fun buildHelpGuide(): String = """
        👑 *Self-Chat Copilot (0 API Tokens)*
        *সিস্টেম ও স্ট্যাটাস:*
        • `স্ট্যাটাস` / `ram` / `খবর` — কানেকশন, RAM, ডেইলি রিপ্লাই ও টেকওভার রিপোর্ট
        • `অটোরিপ্লাই অন` / `অটোরিপ্লাই অফ`
        • `গ্রুপ এআই অন` / `গ্রুপ এআই অফ`
        • `এআই ব্রেইন অন` / `এআই ব্রেইন অফ`
        • `টোন ফ্লার্টি করো` / `পোলাইট` / `ফর্মাল` / `কড়া`
        • `ডেইলি লিমিট 120 করো`
        • `টেকওভার ক্লিয়ার করো`
        • `স্টোরি সবার করো` / `স্টোরি সিলেক্ট করো`

        *কন্ট্যাক্ট রুল:*
        • `017... কে হোল্ডে রাখো` / `দীর্ঘক্ষণ কথা বলো` / `অফ করে দাও` / `নরমাল করো`
        • `017... এই নাম্বারে কোনো এসএমএস করবা না, বাকিগুলোতে করবা`

        *গ্রুপ রিমোট কন্ট্রোল:*
        • `গ্রুপের নাম গ্রুপে অ্যান্টি-লিংক অন করো`
        • `গ্রুপের নাম গ্রুপে গ্রুপ এআই অফ করো`
        • `গ্রুপের নাম গ্রুপের 017... কে কিক আউট করে দাও`
        • `গ্রুপের নাম গ্রুপে করিম কে মেনশন করে বলো ...`

        *ড্রাফট ও মেসেজ পাঠানো:*
        • `আমার জন্য একটা মেসেজ ড্রাফট করো মিটিং রিমাইন্ডার`
        • `017... কে পাঠাও আসসালামু আলাইকুম`
        • `বাতিল` / `cancel` — পেন্ডিং ড্রাফট বাতিল
    """.trimIndent()
}
