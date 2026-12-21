package obsidian

import obsidian.core.command.CommandAliasService
import obsidian.core.command.SpecializedCommandExecutor
import obsidian.core.database.DatabaseManager
import obsidian.core.user.UserProfile
import obsidian.integration.DiscordWebhookService
import obsidian.modules.chat.ChatFilterService
import obsidian.modules.chat.ChatFilterService.FilterOutcome
import obsidian.modules.chat.FilterRule
import obsidian.modules.chat.FilterRuleAction
import obsidian.modules.chat.NotificationService
import obsidian.modules.economy.EconomyService
import obsidian.modules.economy.WorthService
import obsidian.modules.teleport.TeleportService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.*

class CompletenessRegressionTest {

    @Test
    fun `TeleportService isBackExpired enforces expirationSeconds cleanly`() {
        val now = 100_000L
        assertFalse(TeleportService.isBackExpired(recordedAtMillis = 0L, expirationSeconds = 0, nowMillis = now))
        assertFalse(TeleportService.isBackExpired(recordedAtMillis = null, expirationSeconds = 60, nowMillis = now))
        assertFalse(
            TeleportService.isBackExpired(
                recordedAtMillis = now - 59_000L,
                expirationSeconds = 60,
                nowMillis = now
            )
        )
        assertTrue(
            TeleportService.isBackExpired(
                recordedAtMillis = now - 60_000L,
                expirationSeconds = 60,
                nowMillis = now
            )
        )
        assertTrue(
            TeleportService.isBackExpired(
                recordedAtMillis = now - 120_000L,
                expirationSeconds = 60,
                nowMillis = now
            )
        )
    }

    @Test
    fun `WorthService calculateItemSellPrice sums base and positive enchant bonuses`() {
        val prices = mapOf("sharpness" to 50.0, "unbreaking" to 25.0)
        assertEquals(
            100.0,
            WorthService.calculateItemSellPrice(100.0, emptyMap(), prices),
        )
        assertEquals(
            325.0,
            WorthService.calculateItemSellPrice(
                basePrice = 100.0,
                enchantments = mapOf("Sharpness" to 3, "unbreaking" to 3, "unknown" to 5, "zero" to 0),
                enchantPrices = prices + ("zero" to 10.0),
            ),
        )
    }

    @Test
    fun `EconomyService wouldExceedMax rejects overflow, negative, NaN, and Infinity`() {
        assertFalse(EconomyService.wouldExceedMax(100.0, 50.0, 200.0))
        assertFalse(EconomyService.wouldExceedMax(100.0, 100.0, 200.0))
        assertTrue(EconomyService.wouldExceedMax(150.0, 50.01, 200.0))
        assertTrue(EconomyService.wouldExceedMax(10.0, Double.NaN, 1000.0))
        assertTrue(EconomyService.wouldExceedMax(10.0, Double.POSITIVE_INFINITY, 1000.0))
        assertTrue(EconomyService.wouldExceedMax(10.0, -5.0, 1000.0))
    }

    @Test
    fun `ChatFilterService applyRules enforces bypassPermission and fires ALLOW_AND_LOG callback`() {
        val blockRule = FilterRule(
            id = "no-bad",
            regex = Regex("badword", RegexOption.IGNORE_CASE),
            action = FilterRuleAction.BLOCK,
            bypassPermission = "obsidian.chatfilter.bypass.badword",
        )
        val logRule = FilterRule(
            id = "audit-link",
            regex = Regex("discord\\.gg/", RegexOption.IGNORE_CASE),
            action = FilterRuleAction.ALLOW_AND_LOG,
        )

        // Regular player blocked by blockRule
        val blocked = ChatFilterService.applyRules(
            text = "hello badword",
            rules = listOf(blockRule, logRule),
            hasPermission = { false },
        )
        assertTrue(blocked is FilterOutcome.Blocked)

        // Bypass permission allows message through blockRule
        val bypassed = ChatFilterService.applyRules(
            text = "hello badword",
            rules = listOf(blockRule, logRule),
            hasPermission = { it == "obsidian.chatfilter.bypass.badword" },
        )
        assertTrue(bypassed is FilterOutcome.Allowed)

        // ALLOW_AND_LOG allows message and invokes callback once
        val logged = mutableListOf<Pair<String, String>>()
        val allowedLogged = ChatFilterService.applyRules(
            text = "join discord.gg/abc",
            rules = listOf(blockRule, logRule),
            hasPermission = { false },
            onLogRule = { rule, msg -> logged += rule.id to msg },
        )
        assertTrue(allowedLogged is FilterOutcome.Allowed)
        assertEquals(listOf("audit-link" to "join discord.gg/abc"), logged)
    }

    @Test
    fun `NotificationService escapeJson escapes quotes, backslashes, and control characters`() {
        assertEquals(
            """he said \"hi\"\\n\nline2\tend""",
            NotificationService.escapeJson("he said \"hi\"\\n\nline2\tend")
        )
        assertEquals("""plain text""", NotificationService.escapeJson("plain text"))
    }

    @Test
    fun `DatabaseManager resolveJdbcUrl handles MariaDB driver presence and SSL flag`() {
        val mariaWithDriver = DatabaseManager.resolveJdbcUrl(
            "mariadb",
            "db.local",
            3306,
            "obs",
            useSsl = true,
            mariaDbDriverAvailable = true
        )
        assertTrue(mariaWithDriver.startsWith("jdbc:mariadb://db.local:3306/obs"))
        assertTrue(mariaWithDriver.contains("useSSL=true"))

        val mariaWithoutDriver = DatabaseManager.resolveJdbcUrl(
            "mariadb",
            "db.local",
            3306,
            "obs",
            useSsl = false,
            mariaDbDriverAvailable = false
        )
        assertTrue(mariaWithoutDriver.startsWith("jdbc:mysql://db.local:3306/obs"))
        assertTrue(mariaWithoutDriver.contains("useSSL=false"))

        val mysql = DatabaseManager.resolveJdbcUrl(
            "mysql",
            "127.0.0.1",
            3306,
            "obsidian",
            useSsl = false,
            mariaDbDriverAvailable = true
        )
        assertTrue(mysql.startsWith("jdbc:mysql://127.0.0.1:3306/obsidian"))
    }

    @Test
    fun `CommandAliasService stripAliasPrefix strips mixed-case aliases and wildcard markers`() {
        assertEquals("Steve 100", CommandAliasService.stripAliasPrefix("PAY Steve 100", "pay"))
        assertEquals("rules", CommandAliasService.stripAliasPrefix("Ca Rules".replace("Rules", "rules"), "ca ?"))
        assertEquals("arg1", CommandAliasService.stripAliasPrefix("MyCmd arg1", "mycmd"))
        assertEquals("other text", CommandAliasService.stripAliasPrefix("other text", "home"))
    }

    @Test
    fun `SpecializedCommandExecutor pruneExpiredCooldowns removes only expired entries`() {
        val map = mutableMapOf(
            "a" to 900L,
            "b" to 1000L,
            "c" to 1500L,
        )
        val removed = SpecializedCommandExecutor.pruneExpiredCooldowns(map, nowMillis = 1000L)
        assertEquals(2, removed)
        assertEquals(setOf("c"), map.keys)
    }

    @Test
    fun `DiscordWebhookService parseWebhookUri rejects malformed URLs and non-HTTP schemes`() {
        val errors = mutableListOf<String>()
        assertNotNull(DiscordWebhookService.parseWebhookUri("https://discord.com/api/webhooks/123/abc") { errors += it })
        assertNull(DiscordWebhookService.parseWebhookUri("") { errors += it })
        assertNull(DiscordWebhookService.parseWebhookUri("ftp://example.com/hook") { errors += it })
        assertNull(DiscordWebhookService.parseWebhookUri("https://bad url with spaces") { errors += it })
        assertTrue(errors.isNotEmpty(), "Malformed URL should invoke onError callback")
    }

    @Test
    fun `UserProfile dirty revision tracking prevents clearing concurrent writes`() {
        val profile = UserProfile(uuid = UUID.randomUUID(), username = "Steve")
        profile.markDirty()
        val snapRev = profile.revision
        assertTrue(profile.dirty)

        // Concurrent mutation bumps revision before flush finishes
        profile.markDirty()
        assertFalse(profile.clearDirtyIfUnchanged(snapRev), "Must not clear dirty when revision changed")
        assertTrue(profile.dirty)

        // Matching revision clears dirty cleanly
        assertTrue(profile.clearDirtyIfUnchanged(profile.revision))
        assertFalse(profile.dirty)
    }
}
