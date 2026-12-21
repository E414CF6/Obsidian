package obsidian.modules.chat

import net.kyori.adventure.text.Component
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import obsidian.integration.LuckPermsHook
import obsidian.integration.PlaceholderService
import obsidian.modules.economy.EconomyService
import obsidian.modules.moderation.ModerationService
import obsidian.modules.playtime.RankService
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import java.util.concurrent.atomic.AtomicInteger

enum class TabSortMode {
    NONE,
    NAME,
    GROUP_WEIGHT,
    PLAYTIME,
    BALANCE,
}

/**
 * Renders animated, sorted, vanish-aware, placeholder-driven TabList header, footer, and player list names.
 */
class TabListService(private val context: ObsidianContext) : Listener {

    var enabled: Boolean = true
        private set
    var updateIntervalSeconds: Long = 5L
        private set
    var sortMode: TabSortMode = TabSortMode.NONE
        private set
    var respectVanish: Boolean = true
        private set

    private var headerFrames: List<List<String>> = emptyList()
    private var footerFrames: List<List<String>> = emptyList()
    private var playerFormat: String = "<white>{displayname}</white>"
    private val frameCounter = AtomicInteger(0)

    init {
        reload()
    }

    fun reload() {
        val raw = context.config.raw
        enabled = raw.getBoolean("tablist.enabled", true)
        updateIntervalSeconds = raw.getLong("tablist.update-interval-seconds", 5L).coerceAtLeast(1L)
        respectVanish = raw.getBoolean("tablist.respect-vanish", true)
        sortMode = runCatching {
            TabSortMode.valueOf((raw.getString("tablist.sort-mode") ?: "NONE").uppercase())
        }.getOrDefault(TabSortMode.NONE)

        headerFrames = parseFrames(raw.get("tablist.header-frames"), raw.getStringList("tablist.header"))
        footerFrames = parseFrames(raw.get("tablist.footer-frames"), raw.getStringList("tablist.footer"))
        playerFormat =
            raw.getString("tablist.player-format", "<white>{displayname}</white>") ?: "<white>{displayname}</white>"
    }

    fun updateAll() {
        if (!enabled) return
        val frame = frameCounter.getAndIncrement()
        val players = Bukkit.getOnlinePlayers().toList()
        if (players.isEmpty()) return

        val mod = context.getService<ModerationService>()
        val visibleCount = if (respectVanish && mod != null) {
            players.count { !mod.isVanished(it.uniqueId) }
        } else {
            players.size
        }

        val orderMap = computeOrderMap(players)
        val headerLines = headerFrames.takeIf { it.isNotEmpty() }?.let { it[frame % it.size] }.orEmpty()
        val footerLines = footerFrames.takeIf { it.isNotEmpty() }?.let { it[frame % it.size] }.orEmpty()

        for (player in players) {
            val order = orderMap[player.uniqueId] ?: 0
            val countForViewer = if (respectVanish && mod != null &&
                (player.hasPermission("obsidian.vanish.see") || player.hasPermission("obsidian.admin"))
            ) {
                players.size
            } else {
                visibleCount
            }
            context.scheduler.runForEntity(player) {
                if (player.isOnline) {
                    applyToPlayer(player, headerLines, footerLines, countForViewer, order)
                }
            }
        }
    }

    fun updatePlayer(player: Player) {
        if (!enabled) return
        val frame = frameCounter.get()
        val headerLines = headerFrames.takeIf { it.isNotEmpty() }?.let { it[frame % it.size] }.orEmpty()
        val footerLines = footerFrames.takeIf { it.isNotEmpty() }?.let { it[frame % it.size] }.orEmpty()
        val mod = context.getService<ModerationService>()
        val players = Bukkit.getOnlinePlayers()
        val count = if (respectVanish && mod != null &&
            !(player.hasPermission("obsidian.vanish.see") || player.hasPermission("obsidian.admin"))
        ) {
            players.count { !mod.isVanished(it.uniqueId) }
        } else {
            players.size
        }
        applyToPlayer(player, headerLines, footerLines, count, order = 0)
    }

    private fun applyToPlayer(
        player: Player,
        headerLines: List<String>,
        footerLines: List<String>,
        onlineCount: Int,
        order: Int,
    ) {
        val placeholders = context.getService<PlaceholderService>()
        val header = renderLines(player, headerLines, onlineCount, placeholders)
        val footer = renderLines(player, footerLines, onlineCount, placeholders)
        player.sendPlayerListHeaderAndFooter(header, footer)

        val nameResolved = (placeholders?.applyPlaceholders(player, playerFormat)
            ?: playerFormat.replace("{displayname}", player.name))
            .replace("{online}", onlineCount.toString())
        player.playerListName(TextFormatter.format(nameResolved))

        if (sortMode != TabSortMode.NONE) {
            player.playerListOrder = order
        }
    }

    private fun computeOrderMap(players: List<Player>): Map<java.util.UUID, Int> {
        if (sortMode == TabSortMode.NONE || players.isEmpty()) return emptyMap()
        val eco = context.getService<EconomyService>()
        val ranks = context.getService<RankService>()
        val lp = context.getService<LuckPermsHook>()
        val entries = players.map { p ->
            val weight = when (sortMode) {
                TabSortMode.GROUP_WEIGHT -> lp?.getPrimaryGroup(p)?.let { group ->
                    groupWeightOf(group)
                } ?: 0

                else -> 0
            }
            val numeric = when (sortMode) {
                TabSortMode.PLAYTIME -> ranks?.getOrLoadSnapshot(p.uniqueId, p.name)?.totalMillis?.toDouble() ?: 0.0
                TabSortMode.BALANCE -> eco?.getBalance(p.uniqueId) ?: 0.0
                else -> 0.0
            }
            SortEntry(p.uniqueId, p.name, weight, numeric)
        }
        return sortEntries(entries, sortMode)
    }

    private fun groupWeightOf(group: String): Int {
        val key = "tablist.group-weights.${group.lowercase()}"
        return context.config.raw.getInt(key, 0)
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onJoin(event: PlayerJoinEvent) {
        if (!enabled) return
        val player = event.player
        context.scheduler.runForEntityDelayed(player, delayTicks = 10L) {
            if (player.isOnline) updatePlayer(player)
        }
    }

    private fun renderLines(
        player: Player,
        lines: List<String>,
        onlineCount: Int,
        placeholders: PlaceholderService?,
    ): Component {
        if (lines.isEmpty()) return Component.empty()
        val joined = lines.joinToString("\n") { line ->
            val withCount = line.replace("{online}", onlineCount.toString())
            placeholders?.applyPlaceholders(player, withCount) ?: withCount
        }
        return TextFormatter.format(joined)
    }

    internal data class SortEntry(
        val uuid: java.util.UUID,
        val name: String,
        val weight: Int = 0,
        val numericValue: Double = 0.0,
    )

    companion object {
        internal fun parseFrames(framesRaw: Any?, fallback: List<String>): List<List<String>> {
            val parsed = (framesRaw as? List<*>)?.mapNotNull { frame ->
                (frame as? List<*>)?.map { it.toString() }?.takeIf { it.isNotEmpty() }
            }.orEmpty()
            return if (parsed.isNotEmpty()) parsed else if (fallback.isNotEmpty()) listOf(fallback) else emptyList()
        }

        internal fun sortEntries(entries: List<SortEntry>, mode: TabSortMode): Map<java.util.UUID, Int> {
            val sorted = when (mode) {
                TabSortMode.NONE -> entries
                TabSortMode.NAME -> entries.sortedBy { it.name.lowercase() }
                TabSortMode.GROUP_WEIGHT -> entries.sortedWith(
                    compareByDescending<SortEntry> { it.weight }.thenBy { it.name.lowercase() }
                )

                TabSortMode.PLAYTIME, TabSortMode.BALANCE -> entries.sortedWith(
                    compareByDescending<SortEntry> { it.numericValue }.thenBy { it.name.lowercase() }
                )
            }
            // Paper playerListOrder sorts higher values first; assign descending indices cleanly.
            val total = sorted.size
            return sorted.mapIndexed { index, entry -> entry.uuid to (total - index) }.toMap()
        }
    }
}
