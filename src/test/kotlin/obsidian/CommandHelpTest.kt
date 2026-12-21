package obsidian

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import obsidian.core.command.*
import obsidian.core.locale.LocaleService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CommandHelpTest {

    private val plain = PlainTextComponentSerializer.plainText()

    private fun sampleEntries(): List<HelpEntry> = listOf(
        HelpEntry(
            name = "help",
            displayCommand = "/obsidian help",
            rootCommand = "/obsidian help",
            description = "Browse available commands",
            isCore = true,
        ),
        HelpEntry(
            name = "home",
            displayCommand = "/home",
            rootCommand = "/obsidian home",
            description = "Teleport to your home",
            aliases = listOf("homes", "h"),
            moduleId = "home",
        ),
        HelpEntry(
            name = "sethome",
            displayCommand = "/obsidian sethome",
            rootCommand = "/obsidian sethome",
            description = "Save a home location",
            moduleId = "home",
        ),
        HelpEntry(
            name = "tp",
            displayCommand = "/obsidian tp",
            rootCommand = "/obsidian tp",
            description = "Teleport to a player",
            aliases = listOf("teleport"),
            moduleId = "utility",
        ),
        HelpEntry(
            name = "balance",
            displayCommand = "/balance",
            rootCommand = "/obsidian balance",
            description = "Check your coin balance",
            aliases = listOf("bal"),
            moduleId = "economy",
        ),
    )

    @Test
    fun `resolveDisplayCommand respects core flag and standalone alias enabled state`() {
        val aliases = mapOf(
            "home" to CommandAliasEntry(
                alias = "home",
                commands = listOf("obsidian home $1-"),
                enabled = true,
                type = CommandAliasType.BASE,
                targetSubcommand = "home",
            ),
            "tp" to CommandAliasEntry(
                alias = "tp",
                commands = listOf("obsidian tp $1-"),
                enabled = false,
                type = CommandAliasType.BASE,
                targetSubcommand = "tp",
            ),
        )

        assertEquals("/home", CommandHelpService.resolveDisplayCommand("home", aliases))
        assertEquals("/home", CommandHelpService.resolveDisplayCommand(" HOME ", aliases))
        assertEquals("/obsidian tp", CommandHelpService.resolveDisplayCommand("tp", aliases))
        assertEquals("/obsidian warp", CommandHelpService.resolveDisplayCommand("warp", aliases))
        assertEquals("/obsidian home", CommandHelpService.resolveDisplayCommand("home", aliases, isCore = true))
    }

    @Test
    fun `sortEntries places core commands first and sorts case-insensitively`() {
        val sorted = CommandHelpService.sortEntries(
            listOf(
                HelpEntry("zeta", "/zeta", "/obsidian zeta", "z"),
                HelpEntry("version", "/obsidian version", "/obsidian version", "v", isCore = true),
                HelpEntry("Alpha", "/alpha", "/obsidian alpha", "a"),
                HelpEntry("help", "/obsidian help", "/obsidian help", "h", isCore = true),
            )
        )
        assertEquals(listOf("help", "version", "Alpha", "zeta"), sorted.map { it.name })
    }

    @Test
    fun `filterEntries supports all, exact moduleId, inferred moduleId, and keyword search`() {
        val entries = sampleEntries()

        val (allMode, allItems) = CommandHelpService.filterEntries(entries, "  ", setOf("home", "utility"))
        assertEquals(HelpFilterMode.ALL, allMode)
        assertEquals(entries.size, allItems.size)

        val (modMode, modItems) = CommandHelpService.filterEntries(entries, "HOME", setOf("home", "utility"))
        assertEquals(HelpFilterMode.MODULE, modMode)
        assertEquals(listOf("home", "sethome"), modItems.map { it.name })

        // Active module with zero visible commands still resolves as MODULE filter with empty list.
        val (emptyModMode, emptyModItems) = CommandHelpService.filterEntries(entries, "moderation", setOf("moderation"))
        assertEquals(HelpFilterMode.MODULE, emptyModMode)
        assertTrue(emptyModItems.isEmpty())

        // Inferred moduleId when activeModuleIds is empty.
        val (inferredMode, inferredItems) = CommandHelpService.filterEntries(entries, "economy")
        assertEquals(HelpFilterMode.MODULE, inferredMode)
        assertEquals(listOf("balance"), inferredItems.map { it.name })

        // Keyword search matches name, aliases, description, and moduleId.
        val (aliasMode, aliasItems) = CommandHelpService.filterEntries(entries, "bal", setOf("home", "economy"))
        assertEquals(HelpFilterMode.SEARCH, aliasMode)
        assertEquals(listOf("balance"), aliasItems.map { it.name })

        val (descMode, descItems) = CommandHelpService.filterEntries(entries, "teleport", setOf("home", "utility"))
        assertEquals(HelpFilterMode.SEARCH, descMode)
        assertEquals(listOf("home", "tp"), descItems.map { it.name })

        val (noneMode, noneItems) = CommandHelpService.filterEntries(entries, "nonexistent", setOf("home"))
        assertEquals(HelpFilterMode.SEARCH, noneMode)
        assertTrue(noneItems.isEmpty())
    }

    @Test
    fun `paginate handles empty lists, normal slices, clamping, and out-of-range flags`() {
        val empty = CommandHelpService.paginate(emptyList<String>(), requestedPage = 1, pageSize = 8)
        assertTrue(empty.items.isEmpty())
        assertEquals(1, empty.page)
        assertEquals(1, empty.totalPages)
        assertFalse(empty.outOfRange)

        val items = (1..18).map { "cmd$it" }
        val page2 = CommandHelpService.paginate(items, requestedPage = 2, pageSize = 8)
        assertEquals(2, page2.page)
        assertEquals(3, page2.totalPages)
        assertEquals(18, page2.totalItems)
        assertFalse(page2.outOfRange)
        assertEquals((9..16).map { "cmd$it" }, page2.items)

        val page3 = CommandHelpService.paginate(items, requestedPage = 3, pageSize = 8)
        assertEquals(listOf("cmd17", "cmd18"), page3.items)
        assertFalse(page3.outOfRange)

        val tooLow = CommandHelpService.paginate(items, requestedPage = 0, pageSize = 8)
        assertEquals(1, tooLow.page)
        assertEquals(0, tooLow.requestedPage)
        assertTrue(tooLow.outOfRange)
        assertEquals((1..8).map { "cmd$it" }, tooLow.items)

        val tooHigh = CommandHelpService.paginate(items, requestedPage = 99, pageSize = 8)
        assertEquals(3, tooHigh.page)
        assertEquals(99, tooHigh.requestedPage)
        assertTrue(tooHigh.outOfRange)
        assertEquals(listOf("cmd17", "cmd18"), tooHigh.items)

        val zeroSize = CommandHelpService.paginate(listOf("a", "b"), requestedPage = 1, pageSize = 0)
        assertEquals(2, zeroSize.totalPages)
        assertEquals(listOf("a"), zeroSize.items)
    }

    @Test
    fun `parseQueryAndPage and page command builders handle queries and page numbers`() {
        assertEquals(null to 1, CommandHelpService.parseQueryAndPage(null))
        assertEquals(null to 1, CommandHelpService.parseQueryAndPage("   "))
        assertEquals(null to 3, CommandHelpService.parseQueryAndPage("3"))
        assertEquals("home" to 1, CommandHelpService.parseQueryAndPage("home"))
        assertEquals("home" to 2, CommandHelpService.parseQueryAndPage("home 2"))
        assertEquals("kit vip" to 4, CommandHelpService.parseQueryAndPage("kit vip 4"))
        assertEquals("kit vip" to 1, CommandHelpService.parseQueryAndPage("kit vip"))

        assertEquals("/obsidian help 2", CommandHelpService.buildPageCommand(null, 2))
        assertEquals("/obsidian help home 2", CommandHelpService.buildPageCommand("home", 2))
        assertEquals("/obsidian aliases 3", CommandHelpService.buildAliasesPageCommand(" ", 3))
        assertEquals("/obsidian aliases kit 2", CommandHelpService.buildAliasesPageCommand("kit", 2))
    }

    @Test
    fun `filterCustomAliases sorts case-insensitively and filters by alias or target`() {
        val custom = linkedMapOf(
            "zeta" to listOf("obsidian home"),
            "Alpha" to listOf("obsidian spawn"),
            "vipkit" to listOf("msg: claim vip", "obsidian kit vip"),
        )
        assertEquals(
            listOf("Alpha", "vipkit", "zeta"),
            CommandHelpService.filterCustomAliases(custom, null).map { it.first },
        )
        assertEquals(
            listOf("vipkit"),
            CommandHelpService.filterCustomAliases(custom, "claim").map { it.first },
        )
        assertEquals(
            listOf("Alpha"),
            CommandHelpService.filterCustomAliases(custom, "alpha").map { it.first },
        )
    }

    @Test
    fun `formatEntryComponent produces interactive events for players and plain output for console`() {
        val entry = HelpEntry(
            name = "home",
            displayCommand = "/home",
            rootCommand = "/obsidian home",
            description = "Teleport home",
            aliases = listOf("homes", "h"),
            moduleId = "home",
        )
        val entryTpl = " <aqua>{cmd}</aqua> - <gray>{desc}</gray>"
        val hoverTpl = "<aqua>{cmd}</aqua>\nRoot: {root}\nAliases: {aliases}"

        val playerComp = CommandHelpService.formatEntryComponent(entryTpl, hoverTpl, entry, interactive = true)
        assertEquals(" /home - Teleport home", plain.serialize(playerComp))
        assertEquals(ClickEvent.Action.SUGGEST_COMMAND, playerComp.clickEvent()?.action())
        assertEquals("/home ", (playerComp.clickEvent()?.payload() as ClickEvent.Payload.Text).value())
        assertEquals(HoverEvent.Action.SHOW_TEXT, playerComp.hoverEvent()?.action())
        val hoverText = plain.serialize(playerComp.hoverEvent()?.value() as Component)
        assertTrue(hoverText.contains("/obsidian home"))
        assertTrue(hoverText.contains("homes, h"))

        val consoleComp = CommandHelpService.formatEntryComponent(entryTpl, hoverTpl, entry, interactive = false)
        assertEquals(" /home - Teleport home", plain.serialize(consoleComp))
        assertNull(consoleComp.clickEvent())
        assertNull(consoleComp.hoverEvent())
    }

    @Test
    fun `formatFooterComponent embeds prev and next components with click events intact`() {
        val prev = Component.text("< Prev").clickEvent(ClickEvent.runCommand("/obsidian help 1"))
        val next = Component.text("Next >").clickEvent(ClickEvent.runCommand("/obsidian help 3"))
        val footer = CommandHelpService.formatFooterComponent(
            template = "{prev} | {page}/{total} | {next}",
            prevComponent = prev,
            nextComponent = next,
            page = 2,
            totalPages = 4,
        )

        assertEquals("< Prev | 2/4 | Next >", plain.serialize(footer))
        val clickValues = mutableListOf<String>()
        fun collect(comp: Component) {
            (comp.clickEvent()?.payload() as? ClickEvent.Payload.Text)?.let { clickValues += it.value() }
            comp.children().forEach { collect(it) }
        }
        collect(footer)
        assertEquals(listOf("/obsidian help 1", "/obsidian help 3"), clickValues)
    }

    @Test
    fun `LocaleService formatDuration formats zero, seconds, minutes, and hours in Korean and English`() {
        // Korean units
        assertEquals("0초", LocaleService.formatDuration(0L, "시간", "분", "초", "0초"))
        assertEquals("0초", LocaleService.formatDuration(-500L, "시간", "분", "초", "0초"))
        assertEquals("1초", LocaleService.formatDuration(1L, "시간", "분", "초", "0초"))
        assertEquals("45초", LocaleService.formatDuration(45_000L, "시간", "분", "초", "0초"))
        assertEquals("2분 5초", LocaleService.formatDuration(125_000L, "시간", "분", "초", "0초"))
        assertEquals("1시간 2분 3초", LocaleService.formatDuration((3600 + 120 + 3) * 1000L, "시간", "분", "초", "0초"))
        assertEquals("2시간", LocaleService.formatDuration(7_200_000L, "시간", "분", "초", "0초"))

        // English units
        assertEquals("0s", LocaleService.formatDuration(0L, "h", "m", "s", "0s"))
        assertEquals("30s", LocaleService.formatDuration(30_000L, "h", "m", "s", "0s"))
        assertEquals("1m 15s", LocaleService.formatDuration(75_000L, "h", "m", "s", "0s"))
        assertEquals("1h 23m 45s", LocaleService.formatDuration((3600 + 23 * 60 + 45) * 1000L, "h", "m", "s", "0s"))
    }
}
