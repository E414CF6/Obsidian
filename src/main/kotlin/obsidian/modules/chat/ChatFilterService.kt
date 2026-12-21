package obsidian.modules.chat

import obsidian.core.ObsidianContext
import obsidian.core.config.YamlConfigFile
import org.bukkit.Bukkit
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

enum class FilterRuleAction {
    BLOCK,
    REPLACE,
    ALLOW_AND_LOG,
    COMMAND,
}

data class FilterRule(
    val id: String,
    val regex: Regex,
    val action: FilterRuleAction = FilterRuleAction.BLOCK,
    val replacement: String = "***",
    val notifyStaff: Boolean = true,
    val command: String? = null,
    val localeKey: String = "chat.filter-rule-blocked",
    val bypassPermission: String? = null,
)

/**
 * Configurable chat filter supporting anti-spam, duplicate/similarity throttling, anti-caps,
 * anti-advertising, blocked words, and regex-driven `chatfilter.yml` rules with staff alerts.
 */
class ChatFilterService(private val context: ObsidianContext) {

    private val filterFile = YamlConfigFile(context.plugin, "chatfilter.yml")

    var enabled: Boolean = true
        private set
    var spamCooldownMs: Long = 1200L
        private set
    var repeatSimilarityThreshold: Double = 0.85
        private set
    var repeatWindowMs: Long = 10_000L
        private set
    var antiCaps: Boolean = true
        private set
    var capsMinLength: Int = 6
        private set
    var capsThresholdPercent: Int = 65
        private set
    var blockUrls: Boolean = true
        private set
    var whitelistedDomains: List<String> = emptyList()
        private set
    var blockedWords: List<String> = emptyList()
        private set
    var rules: List<FilterRule> = emptyList()
        private set

    private data class MessageMemory(val text: String, val atMillis: Long)

    private val lastMessages = ConcurrentHashMap<UUID, MessageMemory>()

    init {
        reload()
    }

    fun reload() {
        filterFile.reload()
        val raw = context.config.raw
        enabled = raw.getBoolean("chat.filter.enabled", true)
        spamCooldownMs = raw.getLong("chat.filter.spam-cooldown-ms", 1200L).coerceAtLeast(0L)
        repeatSimilarityThreshold = raw.getDouble("chat.filter.repeat-similarity-threshold", 0.85).coerceIn(0.0, 1.0)
        repeatWindowMs = raw.getLong("chat.filter.repeat-window-ms", 10_000L).coerceAtLeast(0L)
        antiCaps = raw.getBoolean("chat.filter.anti-caps", true)
        capsMinLength = raw.getInt("chat.filter.caps-min-length", 6).coerceAtLeast(1)
        capsThresholdPercent = raw.getInt("chat.filter.caps-threshold-percent", 65).coerceIn(1, 100)
        blockUrls = raw.getBoolean("chat.filter.block-urls", true)
        whitelistedDomains = raw.getStringList("chat.filter.whitelisted-domains").map { it.lowercase() }
        blockedWords = raw.getStringList("chat.filter.blocked-words").filter { it.isNotBlank() }

        val parsedRules = mutableListOf<FilterRule>()
        filterFile.yaml.getConfigurationSection("rules")?.let { sec ->
            for (id in sec.getKeys(false)) {
                val node = sec.getConfigurationSection(id) ?: continue
                if (!node.getBoolean("enabled", true)) continue
                val patternText = node.getString("pattern")?.takeIf { it.isNotBlank() } ?: continue
                val compiled = runCatching { Regex(patternText, RegexOption.IGNORE_CASE) }.getOrNull() ?: continue
                val action = runCatching {
                    FilterRuleAction.valueOf((node.getString("action") ?: "BLOCK").uppercase())
                }.getOrDefault(FilterRuleAction.BLOCK)
                parsedRules += FilterRule(
                    id = id,
                    regex = compiled,
                    action = action,
                    replacement = node.getString("replacement") ?: "***",
                    notifyStaff = node.getBoolean("notify-staff", true),
                    command = node.getString("command")?.takeIf { it.isNotBlank() },
                    localeKey = node.getString("locale-key") ?: "chat.filter-rule-blocked",
                    bypassPermission = node.getString("bypass-permission")?.takeIf { it.isNotBlank() },
                )
            }
        }
        rules = parsedRules
    }

    fun checkAndProcess(
        senderUuid: UUID?,
        rawMessage: String,
        bypass: Boolean,
        now: Long = System.currentTimeMillis(),
        senderName: String? = null,
        hasPermission: ((String) -> Boolean)? = null,
    ): FilterOutcome {
        if (!enabled || bypass) return FilterOutcome.Allowed(rawMessage)

        if (senderUuid != null) {
            val prev = lastMessages[senderUuid]
            if (prev != null && spamCooldownMs > 0L && (now - prev.atMillis) < spamCooldownMs) {
                return FilterOutcome.Blocked("chat.filter-spam")
            }
            if (prev != null && repeatWindowMs > 0L && repeatSimilarityThreshold in 0.01..1.0 &&
                (now - prev.atMillis) < repeatWindowMs &&
                computeSimilarity(prev.text, rawMessage) >= repeatSimilarityThreshold
            ) {
                return FilterOutcome.Blocked("chat.filter-repeat")
            }
            lastMessages[senderUuid] = MessageMemory(rawMessage, now)
        }

        if (blockUrls && containsDisallowedUrl(rawMessage, whitelistedDomains)) {
            notifyStaff(senderName, "url", rawMessage)
            return FilterOutcome.Blocked("chat.filter-url")
        }

        var processed = rawMessage
        val ruleOutcome = applyRules(
            text = processed,
            rules = rules,
            senderName = senderName,
            hasPermission = hasPermission,
            onLogRule = { rule, msg ->
                logAndNotifyRule(senderName, rule, msg)
            },
        )
        when (ruleOutcome) {
            is FilterOutcome.Blocked -> {
                val triggered = ruleOutcome.rule
                if (triggered?.notifyStaff == true) {
                    notifyStaff(senderName, triggered.id, rawMessage)
                }
                if (triggered?.command != null && senderName != null) {
                    val cmd = triggered.command.replace("{player}", senderName).replace("{message}", rawMessage)
                    context.scheduler.runGlobal {
                        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
                    }
                }
                return ruleOutcome
            }

            is FilterOutcome.Allowed -> processed = ruleOutcome.processedMessage
        }

        processed = maskBlockedWords(processed, blockedWords)
        if (antiCaps) {
            processed = normalizeExcessiveCaps(processed, capsMinLength, capsThresholdPercent)
        }
        return FilterOutcome.Allowed(processed)
    }

    private fun logAndNotifyRule(senderName: String?, rule: FilterRule, message: String) {
        val actor = senderName ?: "UNKNOWN"
        val snippet = message.take(80)
        context.plugin.logger.info("[ChatFilter:${rule.id}] $actor: $snippet")
        if (!rule.notifyStaff) return
        for (staff in Bukkit.getOnlinePlayers()) {
            if (!staff.hasPermission("obsidian.chatfilter.notify") && !staff.hasPermission("obsidian.admin")) continue
            context.locale.send(
                staff,
                "chat.filter-log-notify",
                "player" to actor,
                "rule" to rule.id,
                "message" to snippet,
            )
        }
    }

    private fun notifyStaff(senderName: String?, ruleId: String, message: String) {
        if (senderName.isNullOrBlank()) return
        for (staff in Bukkit.getOnlinePlayers()) {
            if (!staff.hasPermission("obsidian.chatfilter.notify") && !staff.hasPermission("obsidian.admin")) continue
            context.locale.send(
                staff,
                "chat.filter-staff-alert",
                "player" to senderName,
                "rule" to ruleId,
                "message" to message.take(80),
            )
        }
    }

    sealed interface FilterOutcome {
        data class Allowed(val processedMessage: String) : FilterOutcome
        data class Blocked(val localeKey: String, val rule: FilterRule? = null) : FilterOutcome
    }

    companion object {
        private val urlPattern = Pattern.compile(
            """(?:https?://)?(?:[a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}(?:/[^\s]*)?""",
            Pattern.CASE_INSENSITIVE,
        )

        fun containsDisallowedUrl(text: String, whitelistedDomains: Collection<String>): Boolean {
            val matcher = urlPattern.matcher(text)
            while (matcher.find()) {
                val match = matcher.group().lowercase()
                val allowed = whitelistedDomains.any { domain -> match.contains(domain.lowercase()) }
                if (!allowed) return true
            }
            return false
        }

        fun maskBlockedWords(text: String, blockedWords: Collection<String>): String {
            if (blockedWords.isEmpty()) return text
            var result = text
            for (word in blockedWords) {
                if (word.isBlank()) continue
                val regex = Regex(Regex.escape(word), RegexOption.IGNORE_CASE)
                result = regex.replace(result) { match -> "*".repeat(match.value.length) }
            }
            return result
        }

        fun normalizeExcessiveCaps(text: String, minLength: Int, thresholdPercent: Int): String {
            val letters = text.count { it.isLetter() }
            if (letters < minLength) return text
            val upper = text.count { it.isUpperCase() }
            val percent = (upper * 100.0) / letters
            return if (percent >= thresholdPercent) text.lowercase() else text
        }

        fun applyRules(text: String, rules: List<FilterRule>, senderName: String? = null): FilterOutcome =
            applyRules(text, rules, senderName, hasPermission = null, onLogRule = null)

        fun applyRules(
            text: String,
            rules: List<FilterRule>,
            senderName: String? = null,
            hasPermission: ((String) -> Boolean)? = null,
            onLogRule: ((FilterRule, String) -> Unit)? = null,
        ): FilterOutcome {
            var current = text
            for (rule in rules) {
                if (!rule.bypassPermission.isNullOrBlank() && hasPermission?.invoke(rule.bypassPermission) == true) {
                    continue
                }
                if (!rule.regex.containsMatchIn(current)) continue
                when (rule.action) {
                    FilterRuleAction.BLOCK -> return FilterOutcome.Blocked(rule.localeKey, rule)
                    FilterRuleAction.COMMAND -> return FilterOutcome.Blocked(rule.localeKey, rule)
                    FilterRuleAction.REPLACE -> current = rule.regex.replace(current, rule.replacement)
                    FilterRuleAction.ALLOW_AND_LOG -> onLogRule?.invoke(rule, current)
                }
            }
            return FilterOutcome.Allowed(current)
        }

        /**
         * Normalized similarity score in `[0.0, 1.0]` using Levenshtein edit distance.
         */
        fun computeSimilarity(a: String, b: String): Double {
            val s1 = a.trim().lowercase()
            val s2 = b.trim().lowercase()
            if (s1 == s2) return 1.0
            if (s1.isEmpty() || s2.isEmpty()) return 0.0
            val maxLen = maxOf(s1.length, s2.length)
            val prev = IntArray(s2.length + 1) { it }
            val curr = IntArray(s2.length + 1)
            for (i in 1..s1.length) {
                curr[0] = i
                for (j in 1..s2.length) {
                    val cost = if (s1[i - 1] == s2[j - 1]) 0 else 1
                    curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
                }
                curr.copyInto(prev)
            }
            return 1.0 - (prev[s2.length].toDouble() / maxLen.toDouble())
        }
    }
}
