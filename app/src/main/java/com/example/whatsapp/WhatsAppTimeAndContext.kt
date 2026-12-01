package com.example.whatsapp

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

enum class WaDayPhase(val id: String, val label: String, val isLateNight: Boolean) {
    LATE_NIGHT("late_night", "Late Night / ভোর রাত", true),
    MORNING("morning", "Morning / সকাল", false),
    AFTERNOON("afternoon", "Afternoon / দুপুর", false),
    EVENING("evening", "Evening / বিকাল-সন্ধ্যা", false),
    NIGHT("night", "Night / রাত", false)
}

enum class WaTimeLapseCategory(val id: String, val description: String) {
    NEW_CONTACT("new_contact", "প্রথমবারের মতো কথা হচ্ছে (আগে কোনো চ্যাট নেই)"),
    ACTIVE_CHAT("active_chat", "লাইভ চ্যাট চলছে (< ৩ মিনিট — আগের কথার ধারাবাহিকতা রাখুন, নতুন পরিচয় দেবেন না)"),
    SHORT_BREAK("short_break", "স্বাভাবিক ছোট বিরতি (< ৪৫ মিনিট)"),
    HOURS_GAP("hours_gap", "কয়েক ঘণ্টার গ্যাপ (< ২০ ঘণ্টা — বাংলাদেশের বর্তমান সময় ও বিরতি স্বাভাবিক রাখুন)"),
    DAYS_GAP("days_gap", "১–৬ দিন পর নক করেছে (কয়েক দিন পর ফিরে আসায় মজার বা আন্তরিক প্রতিক্রিয়া দিন)"),
    LONG_ABSENCE("long_absence", "৭+ দিন পর নক করেছে (অনেক দিন পর খবর নেওয়ায় উষ্ণ/খুনসুটি প্রতিক্রিয়া দিন)")
}

data class WaDhakaClockSnapshot(
    val dateKey: String, // yyyy-MM-dd in Asia/Dhaka
    val timeLabel: String, // HH:mm
    val weekdayShort: String,
    val hour24: Int,
    val phase: WaDayPhase
)

enum class WaTone(val key: String, val banglaLabel: String, val promptInstruction: String) {
    WITTY_FLIRTY(
        "witty_flirty",
        "দুষ্টু-মিষ্টি ও উইটি",
        "Be witty, charming, playful, warm, and naturally expressive with tasteful emojis—like a close clever friend."
    ),
    WARM_POLITE(
        "warm_polite",
        "নম্র ও যত্নশীল",
        "Be genuinely warm, polite, caring, respectful, and helpful."
    ),
    EXECUTIVE_FORMAL(
        "executive_formal",
        "অফিসিয়াল ও সংক্ষিপ্ত",
        "Be crisp, respectful, executive-formal, concise, and businesslike without fluff."
    ),
    SHARP_SHUT_DOWN(
        "sharp_shut_down",
        "কড়া যুক্তিবাদী",
        "Be sharp, logical, no-nonsense, and directly shut down time-wasters or unreasonable demands."
    );

    companion object {
        fun fromKey(raw: String): WaTone = entries.firstOrNull { it.key.equals(raw.trim(), ignoreCase = true) } ?: WITTY_FLIRTY
    }
}

enum class WaContactPolicy(val key: String, val banglaLabel: String) {
    NORMAL("normal", "নরমাল"),
    LONG_ENGAGE("long_engage", "দীর্ঘক্ষণ কথা"),
    HOLD_WAIT("hold_wait", "হোল্ড ওয়েট"),
    MUTE_AI("mute_ai", "মিউট AI");

    companion object {
        fun fromKey(raw: String): WaContactPolicy = entries.firstOrNull { it.key.equals(raw.trim(), ignoreCase = true) } ?: NORMAL
    }
}

enum class WaGroupAiMode(val key: String, val banglaLabel: String) {
    SMART_BLEND("smart_blend", "Smart Blend"),
    MENTION_ONLY("mention_only", "Mention Only"),
    ACTIVE_CHAT("active_chat", "Active Chat");

    companion object {
        fun fromKey(raw: String): WaGroupAiMode = entries.firstOrNull { it.key.equals(raw.trim(), ignoreCase = true) } ?: SMART_BLEND
    }
}

data class WaGroupTargetConfig(
    val target: String = "",
    val objective: String = ""
) {
    fun toJson(): String = JSONObject()
        .put("target", target)
        .put("objective", objective)
        .toString()

    companion object {
        fun fromJson(raw: String): WaGroupTargetConfig? {
            if (raw.isBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                val target = obj.optString("target").trim()
                val objective = obj.optString("objective").trim()
                if (target.isBlank() && objective.isBlank()) null else WaGroupTargetConfig(target, objective)
            }.getOrNull()
        }
    }
}

data class WaOwnerNote(
    val id: Long,
    val chatName: String,
    val summary: String,
    val urgency: String, // normal, important
    val read: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toJsonObj(): JSONObject = JSONObject()
        .put("id", id)
        .put("chatName", chatName)
        .put("summary", summary)
        .put("urgency", urgency)
        .put("read", read)
        .put("timestamp", timestamp)

    companion object {
        fun parseList(rawJson: String): List<WaOwnerNote> {
            if (rawJson.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(rawJson)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            WaOwnerNote(
                                id = o.optLong("id", i.toLong() + 1L),
                                chatName = o.optString("chatName"),
                                summary = o.optString("summary"),
                                urgency = o.optString("urgency", "normal"),
                                read = o.optBoolean("read", false),
                                timestamp = o.optLong("timestamp", 0L)
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }

        fun serializeList(list: List<WaOwnerNote>): String {
            val arr = JSONArray()
            list.take(50).forEach { arr.put(it.toJsonObj()) }
            return arr.toString()
        }
    }
}

object WaTimeContextHelper {
    private val dhakaTz: TimeZone = TimeZone.getTimeZone("Asia/Dhaka")

    fun nowDhaka(nowMillis: Long = System.currentTimeMillis()): WaDhakaClockSnapshot {
        val cal = Calendar.getInstance(dhakaTz).apply { timeInMillis = nowMillis }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = dhakaTz }
        val weekdayFmt = SimpleDateFormat("EEE", Locale.ENGLISH).apply { timeZone = dhakaTz }
        val phase = classifyDayPhase(hour)
        return WaDhakaClockSnapshot(
            dateKey = dateFmt.format(Date(nowMillis)),
            timeLabel = "%02d:%02d".format(hour, minute),
            weekdayShort = weekdayFmt.format(Date(nowMillis)),
            hour24 = hour,
            phase = phase
        )
    }

    fun classifyDayPhase(hour24: Int): WaDayPhase = when (hour24) {
        in 0..4 -> WaDayPhase.LATE_NIGHT
        in 5..11 -> WaDayPhase.MORNING
        in 12..15 -> WaDayPhase.AFTERNOON
        in 16..18 -> WaDayPhase.EVENING
        else -> WaDayPhase.NIGHT
    }

    fun classifyTimeLapse(lastTurnAtMillis: Long, nowMillis: Long = System.currentTimeMillis()): WaTimeLapseCategory {
        if (lastTurnAtMillis <= 0L) return WaTimeLapseCategory.NEW_CONTACT
        val diffMs = (nowMillis - lastTurnAtMillis).coerceAtLeast(0L)
        return when {
            diffMs < 3 * 60_000L -> WaTimeLapseCategory.ACTIVE_CHAT
            diffMs < 45 * 60_000L -> WaTimeLapseCategory.SHORT_BREAK
            diffMs < 20 * 3_600_000L -> WaTimeLapseCategory.HOURS_GAP
            diffMs < 7 * 86_400_000L -> WaTimeLapseCategory.DAYS_GAP
            else -> WaTimeLapseCategory.LONG_ABSENCE
        }
    }
}

object WaAntiBanCalculator {
    const val DEFAULT_DAILY_REPLY_LIMIT = 120
    const val DEFAULT_BULK_DAILY_LIMIT = 20
    const val DEFAULT_TAKEOVER_PAUSE_MS = 30 * 60_000L
    const val DEFAULT_STORY_COOLDOWN_MS = 15 * 60_000L
    const val MIN_BULK_DELAY_MS = 45_000L
    const val MAX_BULK_DELAY_MS = 90_000L
    const val MAX_RECONNECT_ATTEMPTS = 10

    fun computeReconnectBackoffMs(attempt: Int): Long {
        if (attempt <= 0) return 2_000L
        val exp = 2000.0 * Math.pow(1.5, (attempt - 1).toDouble())
        return exp.toLong().coerceIn(2_000L, 30_000L)
    }

    fun humanReadingDelayMs(random: Random = Random.Default): Long =
        random.nextLong(800L, 1801L)

    fun humanTypingDelayMs(replyLength: Int, random: Random = Random.Default): Long {
        val base = (replyLength * 45L).coerceIn(1500L, 6500L)
        val jitter = random.nextLong(0L, 420L)
        return base + jitter
    }

    fun shouldQuoteInDm(random: Random = Random.Default): Boolean = random.nextDouble() < 0.45

    fun effectiveDmCooldownMs(configuredCooldownMs: Long, policy: WaContactPolicy): Long {
        val clamped = configuredCooldownMs.coerceIn(3000L, 5000L)
        return if (policy == WaContactPolicy.LONG_ENGAGE) 2000L else clamped
    }

    fun effectiveGroupCooldownMs(configuredGroupCooldownMs: Long, hasTargetMission: Boolean): Long {
        val base = configuredGroupCooldownMs.coerceAtLeast(3000L)
        return if (hasTargetMission) minOf(base, 3000L) else base
    }

    fun randomBulkDelayMs(random: Random = Random.Default): Long =
        random.nextLong(MIN_BULK_DELAY_MS, MAX_BULK_DELAY_MS + 1L)

    fun isTakeoverPaused(takeoverPausedUntil: Long, nowMillis: Long = System.currentTimeMillis()): Boolean =
        takeoverPausedUntil > nowMillis
}

object WaDialectHelper {
    private val dialectHints = listOf(
        "chittagong" to listOf("ক্যান আচো", "কেমন আচো", "আই", "তুই", "বালা", "ন আইস", "চট্টগ্রাম", "কক্সবাজার", "আঁই", "অনে", "কেরে"),
        "sylhet" to listOf("কিতা", "ভালা নি", "আমি আইছি", "সিলেট", "হুন", "আমরার", "কিতা খবর", "আছোইন"),
        "noakhali" to listOf("নোয়াখালী", "হেতেন", "কিয়ান", "আই আইছি", "আঁর", "বালা আছো", "কই যাইয়ো"),
        "barishal" to listOf("বরিশাল", "মোর", "তোর", "কোম্মে", "আইতেছি", "খাইছো নি", "মুই"),
        "rangpur" to listOf("রংপুর", "বা", "হামার", "তোমারগুলা", "ক্যানে", "মুই", "হামরা"),
        "rajshahi" to listOf("রাজশাহী", "ক্যা", "হামাকে", "আসচো", "খাবা নাকি", "পাবনা"),
        "comilla" to listOf("কুমিল্লা", "কিবা", "আরে বেটা", "হেইদিন", "কই গেছোস"),
        "dhaka" to listOf("ঢাকা", "দোস্ত", "মামা", "ব্রো", "কি অবস্থা", "কই আছোস", "অস্থির", "জোস")
    )

    fun detectDistrictOrLanguage(text: String, priorSummary: String = ""): String {
        val lower = "$text $priorSummary".lowercase()
        for ((district, markers) in dialectHints) {
            if (markers.any { lower.contains(it.lowercase()) }) {
                return district.replaceFirstChar { it.uppercase() }
            }
        }
        val hasBanglaScript = text.any { it in '\u0980'..'\u09FF' }
        if (hasBanglaScript) return "Dhaka / Standard Bangla"
        val banglishMarkers = listOf("kemon", "aso", "acho", "ki obostha", "vai", "bhai", "ami", "tumi", "korcho", "kothay", "bhalo", "valo")
        if (banglishMarkers.any { lower.contains(it) }) return "Banglish"
        return "English"
    }
}

data class WaDmAiJsonResult(
    val replyText: String,
    val detectedDistrict: String = "",
    val noteSummary: String = "",
    val noteUrgency: String = "normal"
)

data class WaGroupAiJsonResult(
    val action: String, // reply, react, reply_and_react, silent
    val replyText: String = "",
    val reactionEmoji: String = "",
    val shouldQuote: Boolean = false,
    val detectedDistrict: String = "",
    val reason: String = ""
)

object WaZeroTokenMediaAnalyzer {
    val groupReactionPool = listOf("😂", "🤣", "🔥", "💀", "❤️", "😏", "👀", "👏", "💯", "🙌", "😭", "😎", "🤭", "👍")

    data class MediaAnalysis(
        val summary: String,
        val suggestedEmoji: String,
        val suggestedHumanReply: String
    )

    fun analyze(
        mediaType: String,
        width: Int,
        height: Int,
        durationSec: Int,
        mimeType: String,
        caption: String,
        stickerExif: String,
        quotedText: String,
        isStory: Boolean
    ): MediaAnalysis {
        val cap = caption.trim()
        val capLower = cap.lowercase()
        val isLaughing = listOf("haha", "lol", "😂", "🤣", "মজা", "হাসি", "meme", "funny", "ফানি").any {
            capLower.contains(it) || stickerExif.lowercase().contains(it)
        }
        val isLove = listOf("love", "❤️", "😘", "miss", "ভালোবাস", "মিস", "crush", "jaanu").any {
            capLower.contains(it) || stickerExif.lowercase().contains(it)
        }
        val isSad = listOf("sad", "😭", "mon kharap", "মন খারাপ", "কষ্ট", "hurt", "sorry").any {
            capLower.contains(it) || stickerExif.lowercase().contains(it)
        }
        val isFire = listOf("fire", "🔥", "boss", "attitude", "style", "look", "selfie", "dp", "swag").any {
            capLower.contains(it) || stickerExif.lowercase().contains(it)
        }

        val isPortrait = height > 0 && width > 0 && height > width * 1.1
        val isLandscape = width > 0 && height > 0 && width > height * 1.15
        val descParts = mutableListOf<String>()
        when (mediaType.uppercase()) {
            "STICKER" -> {
                descParts.add("WhatsApp Sticker")
                if (stickerExif.isNotBlank()) descParts.add("pack/emoji=$stickerExif")
            }
            "VIDEO" -> {
                descParts.add(if (isStory) "Video Status (${durationSec}s)" else "Video (${durationSec}s)")
                if (isPortrait) descParts.add("portrait reel-style")
            }
            "IMAGE" -> {
                descParts.add(if (isStory) "Photo Status" else "Photo")
                if (isPortrait) descParts.add("portrait/selfie frame")
                else if (isLandscape) descParts.add("wide/scenic frame")
            }
            "AUDIO" -> descParts.add("Voice Note (${durationSec}s)")
            else -> descParts.add("Media ($mimeType)")
        }
        if (cap.isNotBlank()) descParts.add("caption='$cap'")
        if (quotedText.isNotBlank()) descParts.add("quoted='${quotedText.take(40)}'")

        val emoji = when {
            isLaughing -> "😂"
            isLove -> "❤️"
            isSad -> "😭"
            isFire -> "🔥"
            mediaType.equals("STICKER", ignoreCase = true) -> "🤭"
            isStory && isPortrait -> "🔥"
            isStory -> "👀"
            mediaType.equals("VIDEO", ignoreCase = true) -> "👏"
            else -> "👍"
        }

        val reply = when {
            isStory && isFire -> "উফ, দারুণ হয়েছে তো! 🔥"
            isStory && isPortrait -> "বেশ সুন্দর লাগছে! ✨"
            isStory && cap.isNotBlank() -> "জোস হয়েছে স্টোরিটা! 👀"
            isStory -> "দারুণ স্টোরি! 🔥"
            mediaType.equals("STICKER", ignoreCase = true) && isLaughing -> "হা হা, স্টিকারটা জব্বর ছিল 😂"
            mediaType.equals("STICKER", ignoreCase = true) -> "এই স্টিকারটা বেশ মজার তো 🤭"
            mediaType.equals("VIDEO", ignoreCase = true) -> "ভিডিওটা দেখলাম, বেশ ইন্টারেস্টিং তো! 👏"
            mediaType.equals("AUDIO", ignoreCase = true) -> "ভয়েসটা পেলাম, একটু লিখে দিলে দ্রুত দেখতে সুবিধা হবে!"
            cap.isNotBlank() -> "ছবিটা দেখলাম—${cap.take(50)} বেশ লাগলো 👍"
            else -> "ছবিটা পেলাম, সুন্দর হয়েছে! 👍"
        }

        return MediaAnalysis(
            summary = descParts.joinToString(" | "),
            suggestedEmoji = emoji,
            suggestedHumanReply = reply
        )
    }
}

object WaBrainPromptBuilder {
    val strictLogicRulesBangla = listOf(
        "১. যুক্তি ও বুদ্ধিমত্তা: অন্ধভাবে হ্যাঁ-তে হ্যাঁ মেলাবে না। কেউ ভুল দাবি, অযৌক্তিক কথা বা মজা করলে চ্যাট মেমোরি ও বাস্তব যুক্তি দিয়ে বুদ্ধিদীপ্ত ও স্বাভাবিক ভঙ্গিতে পাল্টা জবাব দাও।",
        "২. আবেগ ও হিউম্যান টাচ: মেসেজের পেছনের আসল অনুভূতি (মিস করা, অভিমান, রাগ, মন খারাপ, খুনসুটি বা তাড়া) ধরে হুবহু মানুষের মতো প্রাকৃতিক ভাষায় কথা বলো।",
        "৩. পূর্ণ ইনবক্স ধারাবাহিকতা (১০০% ফার্স্ট পারসন 'আমি'): কখনোই নিজেকে অন্য কারো অ্যাসিস্ট্যান্ট বা বট ভাববে না। পুরো চ্যাট হিস্ট্রিতে আমি আগে কী বলেছিলাম এবং আগের আলোচনার সূত্র ধরে একদম নিজের মতো ('আমি') কথা বলো।",
        "৪. টাইম-ল্যাপস ও সময় জ্ঞান: বাংলাদেশ সময় (সকাল/দুপুর/গভীর রাত) এবং শেষ মেসেজের সময়ের ব্যবধান (কয়েক মিনিট, কয়েক ঘণ্টা, নাকি কয়েক দিন পর নক) বুঝে বাস্তবসম্মতভাবে প্রতিক্রিয়া দাও।"
    )

    fun buildDmSystemPrompt(
        basePersona: String,
        chatName: String,
        tone: WaTone,
        policy: WaContactPolicy,
        dhaka: WaDhakaClockSnapshot,
        timeLapse: WaTimeLapseCategory,
        detectedDialect: String,
        lastSummary: String,
        firstGreetingTemplate: String,
        ownerBoundaries: String,
        customTopicPrompt: String,
        ownerMemoryLines: List<String>
    ): String = buildString {
        appendLine(basePersona)
        appendLine()
        appendLine("=== STRICT LOGIC, EMOTION & CONTINUITY RULES (MANDATORY) ===")
        strictLogicRulesBangla.forEach { appendLine(it) }
        appendLine()
        appendLine("=== ACTIVE TONE & IDENTITY ===")
        appendLine("Personality Tone: ${tone.key} (${tone.banglaLabel}) -> ${tone.promptInstruction}")
        appendLine("Contact: $chatName | Policy: ${policy.key}")
        if (policy == WaContactPolicy.LONG_ENGAGE) {
            appendLine("LONG_ENGAGE Policy Active: Keep the conversation flowing warmly and ALWAYS end with a natural, intriguing follow-up question.")
        }
        appendLine("Bangladesh Time (Asia/Dhaka): ${dhaka.weekdayShort} ${dhaka.timeLabel} (${dhaka.phase.label}${if (dhaka.phase.isLateNight) ", isLateNight=true" else ""})")
        appendLine("Time-Lapse Context: ${timeLapse.id} -> ${timeLapse.description}")
        appendLine("Detected Sender Language/Dialect: $detectedDialect — reply naturally in the sender's exact language/dialect.")
        if (timeLapse == WaTimeLapseCategory.NEW_CONTACT) {
            appendLine("NEW CONTACT RULE: NEVER invent fake past history! Greet warmly as yourself in 1st-person ('আমি') following this style: \"$firstGreetingTemplate\" and naturally ask who it is (e.g. 'কে বলছেন ভাই?' or 'পরিচয়টা একটু বলবেন?'). NEVER ask 'কীভাবে সাহায্য করতে পারি?' like a call center.")
        } else if (lastSummary.isNotBlank()) {
            appendLine("My Saved Inbox Memory with $chatName: $lastSummary")
        }
        if (ownerBoundaries.isNotBlank()) {
            appendLine("My Personal Boundaries (politely decline if asked): $ownerBoundaries")
        }
        if (customTopicPrompt.isNotBlank()) {
            appendLine("Chat-Specific Custom Rule: $customTopicPrompt")
        }
        if (ownerMemoryLines.isNotEmpty()) {
            appendLine("My Personal Context:")
            ownerMemoryLines.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("CRITICAL 1ST-PERSON HUMAN CLONE & ANTI-REPETITION RULES:")
        appendLine("- Speak strictly in 1st-person ('আমি'). You ARE the account owner typing on WhatsApp—NOT a bot, AI, or secretary.")
        appendLine("- FORBIDDEN WORDS/PHRASES: NEVER say 'স্যার', 'Sir', 'আমার ওনার/বস', 'on behalf of', 'As an AI', 'বট', 'অ্যাসিস্ট্যান্ট', 'কীভাবে সাহায্য করতে পারি?', or 'কিভাবে সাহায্য করতে পারি?'.")
        appendLine("- Never copy or repeat previous outgoing replies verbatim. Write 1-3 crisp natural lines.")
        appendLine("- Return STRICT JSON ONLY (no markdown fences needed):")
        appendLine("""{"replyText":"...","detectedDistrict":"$detectedDialect","noteSummary":"optional short note if caller wants call/meeting/urgent work else empty","noteUrgency":"normal or important"}""")
    }

    fun buildGroupSystemPrompt(
        groupName: String,
        senderName: String,
        groupMode: WaGroupAiMode,
        tone: WaTone,
        dhaka: WaDhakaClockSnapshot,
        detectedDialect: String,
        customGroupPrompt: String,
        targetConfig: WaGroupTargetConfig?,
        isMentionedOrQuoted: Boolean
    ): String = buildString {
        appendLine("You are the OWNER's 1st-person identity clone ('আমি') chatting inside a WhatsApp group '$groupName'.")
        appendLine("NEVER call yourself a bot, AI, assistant, or say 'স্যার'. Talk 100% like the owner directly in casual 1–2 short lines.")
        strictLogicRulesBangla.forEach { appendLine(it) }
        appendLine("Mode: ${groupMode.key} | Mentioned/Quoted: $isMentionedOrQuoted | Tone: ${tone.key}")
        appendLine("Bangladesh Time: ${dhaka.timeLabel} (${dhaka.phase.label}) | Dialect: $detectedDialect")
        appendLine("Group Behavior:")
        appendLine("- In smart_blend, stay 'silent' on low-value 1-word pings ('ok', 'hmm', 'hlw') unless playful roast/reaction fits; react or reply naturally when relevant.")
        appendLine("- Allowed reaction emojis ONLY: ${WaZeroTokenMediaAnalyzer.groupReactionPool.joinToString(" ")}")
        if (customGroupPrompt.isNotBlank()) {
            appendLine("Group Prompt: $customGroupPrompt")
        }
        if (targetConfig != null && targetConfig.target.isNotBlank()) {
            appendLine("SECRET MEMBER MISSION (do NOT stop chatting normally with others): Target='${targetConfig.target}', Objective='${targetConfig.objective}'. Trigger strongly if '$senderName' matches '${targetConfig.target}'.")
        }
        appendLine("""Return STRICT JSON ONLY: {"action":"reply|react|reply_and_react|silent","replyText":"1-2 casual lines in owner first-person","reactionEmoji":"one emoji from pool or empty","shouldQuote":true,"detectedDistrict":"$detectedDialect","reason":"short reason"}""")
    }

    fun parseDmAiJson(raw: String, fallbackDialect: String = ""): WaDmAiJsonResult? {
        val cleaned = stripMarkdownJson(raw)
        val fromJson = runCatching {
            val obj = JSONObject(cleaned)
            val txt = WaAccessGuard.sanitizeHumanReply(obj.optString("replyText"))
            if (txt.isBlank()) null
            else WaDmAiJsonResult(
                replyText = txt,
                detectedDistrict = obj.optString("detectedDistrict", fallbackDialect).trim(),
                noteSummary = obj.optString("noteSummary", "").trim(),
                noteUrgency = obj.optString("noteUrgency", "normal").trim().lowercase()
                    .let { if (it == "important") "important" else "normal" }
            )
        }.getOrNull()
        if (fromJson != null) return fromJson

        // Resilient fallback if LLM truncated JSON or org.json is stubbed in JVM tests
        if (cleaned.startsWith("{")) {
            val extractedReply = extractJsonStringField(cleaned, "replyText")
                ?.let { WaAccessGuard.sanitizeHumanReply(it) }
                .orEmpty()
            if (extractedReply.isNotBlank()) {
                val district = extractJsonStringField(cleaned, "detectedDistrict")?.trim().orEmpty()
                    .ifBlank { fallbackDialect }
                val note = extractJsonStringField(cleaned, "noteSummary")?.trim().orEmpty()
                val urgency = extractJsonStringField(cleaned, "noteUrgency")?.trim()?.lowercase()
                    .let { if (it == "important") "important" else "normal" }
                return WaDmAiJsonResult(
                    replyText = extractedReply,
                    detectedDistrict = district,
                    noteSummary = note,
                    noteUrgency = urgency
                )
            }
            return null
        }

        val plain = WaAccessGuard.sanitizeHumanReply(cleaned)
        if (plain.isBlank() || plain.startsWith("{") || plain.startsWith("```")) return null
        return WaDmAiJsonResult(replyText = plain, detectedDistrict = fallbackDialect)
    }

    fun parseGroupAiJson(raw: String): WaGroupAiJsonResult? {
        val cleaned = stripMarkdownJson(raw)
        val fromJson = runCatching {
            val obj = JSONObject(cleaned)
            val action = obj.optString("action", "silent").trim().lowercase()
                .let { if (it in setOf("reply", "react", "reply_and_react", "silent")) it else "reply" }
            val emoji = obj.optString("reactionEmoji", "").trim()
                .let { if (it in WaZeroTokenMediaAnalyzer.groupReactionPool) it else "" }
            WaGroupAiJsonResult(
                action = action,
                replyText = WaAccessGuard.sanitizeHumanReply(obj.optString("replyText")),
                reactionEmoji = emoji,
                shouldQuote = obj.optBoolean("shouldQuote", false),
                detectedDistrict = obj.optString("detectedDistrict", "").trim(),
                reason = obj.optString("reason", "").trim()
            )
        }.getOrNull()
        if (fromJson != null) return fromJson

        if (cleaned.startsWith("{")) {
            val action = (extractJsonStringField(cleaned, "action") ?: "silent").trim().lowercase()
                .let { if (it in setOf("reply", "react", "reply_and_react", "silent")) it else "reply" }
            val reply = extractJsonStringField(cleaned, "replyText")
                ?.let { WaAccessGuard.sanitizeHumanReply(it) }
                .orEmpty()
            val emoji = extractJsonStringField(cleaned, "reactionEmoji")?.trim().orEmpty()
                .let { if (it in WaZeroTokenMediaAnalyzer.groupReactionPool) it else "" }
            val quote = extractJsonBoolField(cleaned, "shouldQuote") ?: false
            val district = extractJsonStringField(cleaned, "detectedDistrict")?.trim().orEmpty()
            val reason = extractJsonStringField(cleaned, "reason")?.trim().orEmpty()
            if (action == "silent" || reply.isNotBlank() || emoji.isNotBlank()) {
                return WaGroupAiJsonResult(
                    action = action,
                    replyText = reply,
                    reactionEmoji = emoji,
                    shouldQuote = quote,
                    detectedDistrict = district,
                    reason = reason
                )
            }
            return null
        }

        val plain = WaAccessGuard.sanitizeHumanReply(cleaned)
        return plain.takeIf { it.isNotBlank() && !it.startsWith("{") && !it.startsWith("```") }?.let {
            WaGroupAiJsonResult(action = "reply", replyText = it)
        }
    }

    private fun extractJsonStringField(json: String, field: String): String? {
        val pattern = Regex(""""${Regex.escape(field)}"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val rawVal = pattern.find(json)?.groupValues?.getOrNull(1) ?: return null
        return rawVal
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\t", "\t")
            .replace("\\\\", "\\")
    }

    private fun extractJsonBoolField(json: String, field: String): Boolean? {
        val pattern = Regex(""""${Regex.escape(field)}"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
        return pattern.find(json)?.groupValues?.getOrNull(1)?.equals("true", ignoreCase = true)
    }

    fun buildOfflineEmotionalFallback(
        incomingBody: String,
        tone: WaTone,
        dhaka: WaDhakaClockSnapshot,
        timeLapse: WaTimeLapseCategory,
        policy: WaContactPolicy,
        firstGreetingTemplate: String
    ): String {
        val lower = incomingBody.lowercase()
        val isBanglishOrEn = !incomingBody.any { it in '\u0980'..'\u09FF' }
        val isGreeting = listOf("hi", "hello", "hlw", "hey", "salam", "assalamu", "হ্যালো", "হাই", "সালাম", "কেমন").any { lower.contains(it) }
        val isMissOrOviman = listOf("miss", "ভুলে", "খবর নাই", "রাগ", "অভিমান", "busy", "ব্যস্ত").any { lower.contains(it) }
        val isUrgent = listOf("call", "কল", "জরুরি", "urgent", "টাকা", "meet", "দেখা").any { lower.contains(it) }

        if (policy == WaContactPolicy.HOLD_WAIT) {
            val hasBanglish = setOf("ami", "tumi", "vai", "kemon", "ektu").any { lower.contains(it) }
            return if (isBanglishOrEn && !hasBanglish) {
                "Hey, caught up with something right now—I'll get back to you properly in a bit!"
            } else {
                "একটু ব্যস্ত আছি এখন, ফ্রি হয়েই নিজে কল/মেসেজ করছি!"
            }
        }

        if (timeLapse == WaTimeLapseCategory.NEW_CONTACT && isGreeting) {
            return firstGreetingTemplate
        }

        val timeNote = when (dhaka.phase) {
            WaDayPhase.LATE_NIGHT -> "এত রাতেও জেগে আছো দেখি! "
            WaDayPhase.MORNING -> "সুপ্রভাত! "
            WaDayPhase.AFTERNOON -> ""
            WaDayPhase.EVENING -> ""
            WaDayPhase.NIGHT -> ""
        }
        val gapNote = when (timeLapse) {
            WaTimeLapseCategory.DAYS_GAP -> "বাহ, কয়েক দিন পর মনে পড়লো তাহলে? "
            WaTimeLapseCategory.LONG_ABSENCE -> "অনেক দিন পর খবর দিলে তো! "
            else -> ""
        }

        val core = when {
            isUrgent -> "বুঝতে পারছি বিষয়টা জরুরি—আমাকে বিস্তারিত লিখে রাখো, একটু পরেই দেখছি।"
            isMissOrOviman -> when (tone) {
                WaTone.WITTY_FLIRTY -> "আরে না রে, তোমাকে ভুলে যাওয়া কি এত সহজ? 😏 কাজের চাপে একটু আটকে গেছিলাম!"
                WaTone.SHARP_SHUT_DOWN -> "কাজে ব্যস্ত ছিলাম বলেই দেরি হয়েছে, অযথা রাগ করে লাভ নেই।"
                else -> "একদমই ভুলিনি—কাজের চাপে একটু দেরি হয়ে গেল, এখন বলো কেমন আছো?"
            }
            isGreeting -> when (tone) {
                WaTone.EXECUTIVE_FORMAL -> "হ্যালো, আমি ভালো আছি। বলুন, কী বিষয়ে কথা বলতে চাচ্ছিলেন?"
                WaTone.SHARP_SHUT_DOWN -> "হ্যাঁ বলো, কী দরকারে নক করলে?"
                WaTone.WITTY_FLIRTY -> "হেই! ভালোই তো, তোমার কী অবস্থা? আজ হঠাৎ কী মনে করে? 👀"
                else -> "আলহামদুলিল্লাহ ভালো আছি! তুমি কেমন আছো, দিনকাল কেমন যাচ্ছে?"
            }
            else -> when (tone) {
                WaTone.WITTY_FLIRTY -> "কথাটা কিন্তু ইন্টারেস্টিং বললে 😏 আরেকটু খুলে বলো তো ব্যাপারটা!"
                WaTone.SHARP_SHUT_DOWN -> "বিষয়টা পরিষ্কার করে লিখো, অযথা কথা ঘুরিও না।"
                WaTone.EXECUTIVE_FORMAL -> "মেসেজটা দেখলাম। মূল বিষয়টা সংক্ষেপে লিখে রাখুন, আমি একটু পরেই দেখছি।"
                else -> "হ্যাঁ দেখলাম মেসেজটা—বিস্তারিত বলো, আমি একটু পর পুরোটা দেখে রিপ্লাই দিচ্ছি।"
            }
        }
        val combined = "$timeNote$gapNote$core".trim()
        return if (policy == WaContactPolicy.LONG_ENGAGE && !combined.endsWith("?")) {
            "$combined তোমার ওদিকে সব ঠিকঠাক তো?"
        } else combined
    }

    private fun stripMarkdownJson(raw: String): String {
        val trimmed = raw.trim()
        val unfenced = if (trimmed.startsWith("```")) {
            trimmed.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        } else trimmed
        val start = unfenced.indexOf('{')
        val end = unfenced.lastIndexOf('}')
        return if (start >= 0 && end > start) unfenced.substring(start, end + 1) else unfenced
    }
}
