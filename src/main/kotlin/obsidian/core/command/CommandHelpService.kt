package obsidian.core.command

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextReplacementConfig
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.*

data class HelpEntry(
    val name: String,
    val displayCommand: String,
    val rootCommand: String,
    val description: String,
    val aliases: List<String> = emptyList(),
    val moduleId: String? = null,
    val isCore: Boolean = false,
)

enum class HelpFilterMode {
    ALL,
    MODULE,
    SEARCH,
}

data class HelpPageResult<T>(
    val items: List<T>,
    val requestedPage: Int,
    val page: Int,
    val totalPages: Int,
    val totalItems: Int,
    val outOfRange: Boolean,
)

/**
 * Permission-filtered, paginated command help, module listing, and alias listing service.
 */
object CommandHelpService {

    const val DEFAULT_PAGE_SIZE = 8
    const val ALIASES_PAGE_SIZE = 8

    fun resolveDisplayCommand(
        subcommandName: String,
        regularAliases: Map<String, CommandAliasEntry>,
        isCore: Boolean = false,
    ): String {
        val clean = subcommandName.trim().lowercase(Locale.ROOT)
        if (isCore) return "/obsidian $clean"
        val entry = regularAliases[clean]
        return if (entry != null && entry.enabled) "/$clean" else "/obsidian $clean"
    }

    fun sortEntries(entries: List<HelpEntry>): List<HelpEntry> {
        return entries.sortedWith(
            compareByDescending<HelpEntry> { it.isCore }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )
    }

    fun filterEntries(
        entries: List<HelpEntry>,
        query: String?,
        activeModuleIds: Set<String> = emptySet(),
    ): Pair<HelpFilterMode, List<HelpEntry>> {
        val trimmed = query?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return HelpFilterMode.ALL to entries
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        val normalizedModules = activeModuleIds.map { it.lowercase(Locale.ROOT) }.toSet()

        if (lower in normalizedModules) {
            val moduleMatches = entries.filter { it.moduleId?.equals(lower, ignoreCase = true) == true }
            return HelpFilterMode.MODULE to moduleMatches
        }

        val inferredModuleMatches = entries.filter { it.moduleId?.equals(lower, ignoreCase = true) == true }
        if (inferredModuleMatches.isNotEmpty()) {
            return HelpFilterMode.MODULE to inferredModuleMatches
        }

        val searchMatches = entries.filter { entry ->
            entry.name.lowercase(Locale.ROOT).contains(lower) ||
                    entry.displayCommand.lowercase(Locale.ROOT).contains(lower) ||
                    entry.description.lowercase(Locale.ROOT).contains(lower) ||
                    entry.aliases.any { it.lowercase(Locale.ROOT).contains(lower) } ||
                    (entry.moduleId?.lowercase(Locale.ROOT)?.contains(lower) == true)
        }
        return HelpFilterMode.SEARCH to searchMatches
    }

    fun filterCustomAliases(
        customAliases: Map<String, List<String>>,
        query: String?,
    ): List<Pair<String, List<String>>> {
        val sorted = customAliases.entries
            .sortedBy { it.key.lowercase(Locale.ROOT) }
            .map { it.key to it.value }
        val trimmed = query?.trim().orEmpty()
        if (trimmed.isEmpty()) return sorted
        val lower = trimmed.lowercase(Locale.ROOT)
        return sorted.filter { (alias, cmds) ->
            alias.lowercase(Locale.ROOT).contains(lower) ||
                    cmds.any { it.lowercase(Locale.ROOT).contains(lower) }
        }
    }

    fun <T> paginate(
        items: List<T>,
        requestedPage: Int,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): HelpPageResult<T> {
        val safeSize = pageSize.coerceAtLeast(1)
        val totalItems = items.size
        val totalPages = if (totalItems == 0) 1 else ((totalItems + safeSize - 1) / safeSize)
        val clampedPage = requestedPage.coerceIn(1, totalPages)
        val outOfRange = requestedPage != clampedPage
        val from = (clampedPage - 1) * safeSize
        val to = (from + safeSize).coerceAtMost(totalItems)
        val slice = if (from in 0..totalItems) items.subList(from, to) else emptyList()
        return HelpPageResult(
            items = slice,
            requestedPage = requestedPage,
            page = clampedPage,
            totalPages = totalPages,
            totalItems = totalItems,
            outOfRange = outOfRange,
        )
    }

    fun parseQueryAndPage(rawArgs: String?): Pair<String?, Int> {
        val trimmed = rawArgs?.trim().orEmpty()
        if (trimmed.isEmpty()) return null to 1
        val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size == 1) {
            val asPage = tokens[0].toIntOrNull()
            return if (asPage != null) null to asPage else tokens[0] to 1
        }
        val lastAsPage = tokens.last().toIntOrNull()
        return if (lastAsPage != null) {
            tokens.dropLast(1).joinToString(" ") to lastAsPage
        } else {
            tokens.joinToString(" ") to 1
        }
    }

    fun buildPageCommand(query: String?, page: Int): String {
        val cleanQuery = query?.trim().orEmpty()
        return if (cleanQuery.isEmpty()) {
            "/obsidian help $page"
        } else {
            "/obsidian help $cleanQuery $page"
        }
    }

    fun buildAliasesPageCommand(query: String?, page: Int): String {
        val cleanQuery = query?.trim().orEmpty()
        return if (cleanQuery.isEmpty()) {
            "/obsidian aliases $page"
        } else {
            "/obsidian aliases $cleanQuery $page"
        }
    }

    fun formatEntryComponent(
        entryTemplate: String,
        hoverTemplate: String?,
        entry: HelpEntry,
        interactive: Boolean,
    ): Component {
        val base = TextFormatter.format(
            entryTemplate,
            mapOf(
                "cmd" to entry.displayCommand,
                "desc" to entry.description,
            ),
        )
        if (!interactive) return base
        val aliasesText = if (entry.aliases.isEmpty()) "-" else entry.aliases.joinToString(", ")
        val hover = hoverTemplate?.let {
            TextFormatter.format(
                it,
                mapOf(
                    "cmd" to entry.displayCommand,
                    "root" to entry.rootCommand,
                    "aliases" to aliasesText,
                ),
            )
        }
        return base
            .clickEvent(ClickEvent.suggestCommand("${entry.displayCommand} "))
            .let { comp -> if (hover != null) comp.hoverEvent(HoverEvent.showText(hover)) else comp }
    }

    fun formatFooterComponent(
        template: String,
        prevComponent: Component,
        nextComponent: Component,
        page: Int,
        totalPages: Int,
    ): Component {
        val withNumbers = TextFormatter.format(
            template,
            mapOf(
                "page" to page.toString(),
                "total" to totalPages.toString(),
            ),
        )
        return withNumbers
            .replaceText(
                TextReplacementConfig.builder().matchLiteral("{prev}").replacement(prevComponent).build()
            )
            .replaceText(
                TextReplacementConfig.builder().matchLiteral("{next}").replacement(nextComponent).build()
            )
    }

    fun collectEntries(context: ObsidianContext, sender: CommandSender): List<HelpEntry> {
        val isAdmin = sender.hasPermission("obsidian.admin")
        val regularAliases = context.commandAliases.getRegularAliases()
        val source = CommandSourceResolver.resolve(sender)

        val coreByName = LinkedHashMap<String, HelpEntry>()
        fun addCore(name: String, descKey: String) {
            coreByName[name] = HelpEntry(
                name = name,
                displayCommand = resolveDisplayCommand(name, regularAliases, isCore = true),
                rootCommand = "/obsidian $name",
                description = context.locale.raw(descKey),
                isCore = true,
            )
        }

        addCore("help", "general.help-desc-help")
        addCore("version", "general.help-desc-version")
        if (isAdmin) {
            addCore("menu", "general.help-desc-menu")
            addCore("info", "general.help-desc-info")
            addCore("modules", "general.help-desc-modules")
            addCore("aliases", "general.help-desc-aliases")
            addCore("reload", "general.help-desc-reload")
        }

        val moduleEntries = ArrayList<HelpEntry>()
        for (sub in context.commandRegistry.allSubcommands()) {
            if (context.commandAliases.isBaseDisabled(sub.name)) continue
            if (!sub.node.canUse(source)) continue

            val existingCore = coreByName[sub.name]
            if (existingCore != null) {
                coreByName[sub.name] = existingCore.copy(
                    aliases = sub.aliases,
                    moduleId = sub.moduleId,
                )
                continue
            }

            moduleEntries += HelpEntry(
                name = sub.name,
                displayCommand = resolveDisplayCommand(sub.name, regularAliases, isCore = false),
                rootCommand = "/obsidian ${sub.name}",
                description = sub.description,
                aliases = sub.aliases,
                moduleId = sub.moduleId,
                isCore = false,
            )
        }

        return sortEntries(coreByName.values + moduleEntries)
    }

    fun sendHelp(
        context: ObsidianContext,
        sender: CommandSender,
        query: String? = null,
        page: Int = 1,
    ) {
        val entries = collectEntries(context, sender)
        val activeModuleIds = context.modules.activeModules().map { it.id }.toSet()
        val (mode, filtered) = filterEntries(entries, query, activeModuleIds)
        val cleanQuery = query?.trim().orEmpty()

        if (filtered.isEmpty()) {
            val emptyComp = context.locale.prefixedComponent("general.help-empty", mapOf("query" to cleanQuery))
            if (sender is Player) {
                val showAll = context.locale.component("general.help-show-all")
                    .clickEvent(ClickEvent.runCommand("/obsidian help"))
                sender.sendMessage(emptyComp.append(Component.text(" ")).append(showAll))
            } else {
                sender.sendMessage(emptyComp)
            }
            return
        }

        val result = paginate(filtered, page, DEFAULT_PAGE_SIZE)
        if (result.outOfRange) {
            context.locale.send(
                sender,
                "general.help-page-out-of-range",
                "page" to result.requestedPage,
                "total" to result.totalPages,
            )
        }

        when (mode) {
            HelpFilterMode.ALL -> context.locale.sendRaw(
                sender,
                "general.help-header",
                "page" to result.page,
                "total" to result.totalPages,
                "count" to result.totalItems,
            )

            HelpFilterMode.MODULE -> context.locale.sendRaw(
                sender,
                "general.help-header-module",
                "module" to cleanQuery.lowercase(Locale.ROOT),
                "page" to result.page,
                "total" to result.totalPages,
                "count" to result.totalItems,
            )

            HelpFilterMode.SEARCH -> context.locale.sendRaw(
                sender,
                "general.help-header-search",
                "query" to cleanQuery,
                "page" to result.page,
                "total" to result.totalPages,
                "count" to result.totalItems,
            )
        }

        val isPlayer = sender is Player
        val entryTemplate = context.locale.raw("general.help-entry")
        val hoverTemplate = if (isPlayer) context.locale.raw("general.help-entry-hover") else null
        for (entry in result.items) {
            sender.sendMessage(formatEntryComponent(entryTemplate, hoverTemplate, entry, isPlayer))
        }

        if (result.totalPages > 1) {
            val prevCmd = buildPageCommand(if (mode == HelpFilterMode.ALL) null else cleanQuery, result.page - 1)
            val nextCmd = buildPageCommand(if (mode == HelpFilterMode.ALL) null else cleanQuery, result.page + 1)
            val prevComp = if (result.page > 1) {
                context.locale.component("general.help-prev").let { comp ->
                    if (isPlayer) comp.clickEvent(ClickEvent.runCommand(prevCmd)) else comp
                }
            } else {
                context.locale.component("general.help-prev-disabled")
            }
            val nextComp = if (result.page < result.totalPages) {
                context.locale.component("general.help-next").let { comp ->
                    if (isPlayer) comp.clickEvent(ClickEvent.runCommand(nextCmd)) else comp
                }
            } else {
                context.locale.component("general.help-next-disabled")
            }
            sender.sendMessage(
                formatFooterComponent(
                    template = context.locale.raw("general.help-footer"),
                    prevComponent = prevComp,
                    nextComponent = nextComp,
                    page = result.page,
                    totalPages = result.totalPages,
                )
            )
        }

        if (isPlayer && sender.hasPermission("obsidian.admin") && mode == HelpFilterMode.ALL) {
            val shortcuts = Component.empty()
                .append(context.locale.component("general.help-admin-shortcuts"))
                .append(Component.text(" "))
                .append(
                    context.locale.component("general.help-shortcut-menu")
                        .clickEvent(ClickEvent.runCommand("/obsidian menu"))
                )
                .append(Component.text(" "))
                .append(
                    context.locale.component("general.help-shortcut-modules")
                        .clickEvent(ClickEvent.runCommand("/obsidian modules"))
                )
                .append(Component.text(" "))
                .append(
                    context.locale.component("general.help-shortcut-aliases")
                        .clickEvent(ClickEvent.runCommand("/obsidian aliases"))
                )
                .append(Component.text(" "))
                .append(
                    context.locale.component("general.help-shortcut-reload")
                        .clickEvent(ClickEvent.runCommand("/obsidian reload"))
                )
            sender.sendMessage(shortcuts)
        }
    }

    fun suggestHelpArgs(
        context: ObsidianContext,
        sender: CommandSender,
        rawRemaining: String,
    ): List<String> {
        val entries = collectEntries(context, sender)
        val activeModuleIds = context.modules.activeModules().map { it.id }.sorted()
        val moduleIdSet = activeModuleIds.toSet()

        val lastSpace = rawRemaining.lastIndexOf(' ')
        if (lastSpace < 0) {
            val prefix = rawRemaining.lowercase(Locale.ROOT)
            val totalPages = paginate(entries, 1, DEFAULT_PAGE_SIZE).totalPages
            val pageNums = (1..totalPages).map { it.toString() }
            return (activeModuleIds + pageNums)
                .distinct()
                .filter { it.lowercase(Locale.ROOT).startsWith(prefix) }
        }

        val queryPart = rawRemaining.substring(0, lastSpace).trim()
        val pagePrefix = rawRemaining.substring(lastSpace + 1).trim()
        val (_, filtered) = filterEntries(entries, queryPart, moduleIdSet)
        val totalPages = paginate(filtered, 1, DEFAULT_PAGE_SIZE).totalPages
        return (1..totalPages).map { it.toString() }.filter { it.startsWith(pagePrefix) }
    }

    fun sendModules(context: ObsidianContext, sender: CommandSender) {
        val activeModules = context.modules.activeModules()
        val countsByModule = context.commandRegistry.allSubcommands()
            .groupingBy { it.moduleId?.lowercase(Locale.ROOT).orEmpty() }
            .eachCount()
        val isPlayer = sender is Player

        context.locale.sendRaw(sender, "general.modules-header", "count" to activeModules.size)
        for (mod in activeModules) {
            val cmdCount = countsByModule[mod.id.lowercase(Locale.ROOT)] ?: 0
            val line = context.locale.component(
                "general.module-entry-count",
                mapOf(
                    "id" to mod.id,
                    "count" to cmdCount.toString(),
                    "description" to mod.description,
                ),
            )
            val rendered = if (isPlayer) {
                val hover = context.locale.component("general.module-entry-hover", mapOf("id" to mod.id))
                line.clickEvent(ClickEvent.runCommand("/obsidian help ${mod.id}"))
                    .hoverEvent(HoverEvent.showText(hover))
            } else {
                line
            }
            sender.sendMessage(rendered)
        }
    }

    fun sendAliases(
        context: ObsidianContext,
        sender: CommandSender,
        query: String? = null,
        page: Int = 1,
    ) {
        val regular = context.commandAliases.getRegularAliases().values
        val enabledCount = regular.count { it.enabled }
        val disabledCount = regular.size - enabledCount
        val customMap = context.commandAliases.getCustomAliases()

        context.locale.send(
            sender,
            "general.aliases-summary",
            "enabled" to enabledCount,
            "total" to regular.size,
            "custom" to customMap.size,
        )
        if (disabledCount > 0) {
            context.locale.sendRaw(sender, "general.aliases-disabled-note", "count" to disabledCount)
        }

        val filteredCustom = filterCustomAliases(customMap, query)
        if (filteredCustom.isEmpty()) {
            context.locale.sendRaw(sender, "general.aliases-none")
            return
        }

        val result = paginate(filteredCustom, page, ALIASES_PAGE_SIZE)
        if (result.outOfRange) {
            context.locale.send(
                sender,
                "general.help-page-out-of-range",
                "page" to result.requestedPage,
                "total" to result.totalPages,
            )
        }

        for ((alias, commands) in result.items) {
            context.locale.sendRaw(
                sender,
                "general.aliases-entry",
                "alias" to alias.removePrefix("/"),
                "target" to commands.joinToString("; "),
            )
        }

        if (result.totalPages > 1) {
            val isPlayer = sender is Player
            val cleanQuery = query?.trim().orEmpty().ifEmpty { null }
            val prevCmd = buildAliasesPageCommand(cleanQuery, result.page - 1)
            val nextCmd = buildAliasesPageCommand(cleanQuery, result.page + 1)
            val prevComp = if (result.page > 1) {
                context.locale.component("general.help-prev").let { comp ->
                    if (isPlayer) comp.clickEvent(ClickEvent.runCommand(prevCmd)) else comp
                }
            } else {
                context.locale.component("general.help-prev-disabled")
            }
            val nextComp = if (result.page < result.totalPages) {
                context.locale.component("general.help-next").let { comp ->
                    if (isPlayer) comp.clickEvent(ClickEvent.runCommand(nextCmd)) else comp
                }
            } else {
                context.locale.component("general.help-next-disabled")
            }
            sender.sendMessage(
                formatFooterComponent(
                    template = context.locale.raw("general.help-footer"),
                    prevComponent = prevComp,
                    nextComponent = nextComp,
                    page = result.page,
                    totalPages = result.totalPages,
                )
            )
        }
    }
}
