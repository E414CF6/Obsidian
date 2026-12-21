package obsidian.core.user

import kotlinx.coroutines.launch
import obsidian.core.ObsidianContext
import obsidian.core.gui.MenuItems
import obsidian.core.gui.MenuWindow
import obsidian.core.ui.UiPreferences
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * Per-player toggleable personal preferences and Obsidian HUD/dialog toggles.
 */
enum class PlayerOption(
    val key: String,
    val defaultEnabled: Boolean,
    val icon: Material,
    val localeKey: String,
) {
    VISIBLE_HOLOGRAMS("holograms", true, Material.BLACK_STAINED_GLASS, "options.visible-holograms"),
    SHIFT_SIGN_EDIT("shiftedit", true, Material.OAK_SIGN, "options.shift-sign-edit"),
    TOTEM_BOSSBAR("totembar", true, Material.TOTEM_OF_UNDYING, "options.totem-bossbar"),
    BOSSBAR_COMPASS("compass", false, Material.COMPASS, "options.bossbar-compass"),
    TAG_SOUND("tagsound", true, Material.PAPER, "options.tag-sound"),
    CHAT_SPY("chatspy", false, Material.BUCKET, "options.chat-spy"),
    CMD_SPY("cmdspy", false, Material.WATER_BUCKET, "options.cmd-spy"),
    SIGN_SPY("signspy", false, Material.LAVA_BUCKET, "options.sign-spy"),
    ACCEPTING_PM("msg", true, Material.MAP, "options.accepting-pm"),
    ACCEPTING_TPA("tp", true, Material.CLOCK, "options.accepting-tpa"),
    ACCEPTING_MONEY("pay", true, Material.KNOWLEDGE_BOOK, "options.accepting-money"),
    CHAT_BUBBLE("chatbubble", true, Material.LANTERN, "options.chat-bubble"),
    PM_SOUND("pmsound", true, Material.STONE_BUTTON, "options.pm-sound"),
    RIDE_ME("rideme", true, Material.SADDLE, "options.ride-me"),
    PVE_DAMAGE_NUMBERS("pvenumbers", false, Material.WOODEN_SWORD, "options.pve-damage-numbers"),
    PVP_DAMAGE_NUMBERS("pvpnumbers", false, Material.DIAMOND_SWORD, "options.pvp-damage-numbers"),
    INFORM_DURABILITY("durability", true, Material.ANVIL, "options.inform-durability"),
    RECEIVE_PETS("receivepets", true, Material.LEAD, "options.receive-pets"),
    DEATH_MESSAGES("deathmessages", true, Material.DEAD_BUSH, "options.death-messages"),
    NO_TARGET("notarget", false, Material.BEDROCK, "options.no-target"),
    SHOW_VEHICLE_SPEED("vehiclespeed", false, Material.MINECART, "options.show-vehicle-speed"),
    TP_AUTO("tpauto", false, Material.ENDER_PEARL, "options.tp-auto"),
    HP_BAR("hpbar", true, Material.REDSTONE, "utility.options-hp-bar"),
    ELYTRA_BOOST("elytraboost", true, Material.ELYTRA, "utility.options-elytra-boost"),
    AUTO_RECHARGE("autorecharge", false, Material.FEATHER, "utility.options-auto-recharge"),
    ACTIONBAR_HUD("actionbar", true, Material.EXPERIENCE_BOTTLE, "utility.options-actionbar-hud"),
    BOSSBAR_TIMERS("bossbar", true, Material.DRAGON_HEAD, "utility.options-bossbar-timers"),
    DIALOG_POPUPS("dialogs", true, Material.BOOK, "utility.options-dialog-popups");

    companion object {
        fun fromKey(input: String): PlayerOption? {
            val clean = input.trim().lowercase()
            return entries.firstOrNull { it.key == clean || it.name.equals(clean, ignoreCase = true) }
        }
    }
}

/**
 * Manages persistent per-player [PlayerOption] toggles and the paginated `/options` GUI.
 */
class PlayerOptionsService(private val context: ObsidianContext) : Listener {

    private val cache = ConcurrentHashMap<UUID, ConcurrentHashMap<PlayerOption, Boolean>>()

    fun isEnabled(player: Player, option: PlayerOption): Boolean = isEnabled(player.uniqueId, option)

    fun isEnabled(uuid: UUID, option: PlayerOption): Boolean {
        return when (option) {
            PlayerOption.ACTIONBAR_HUD -> Bukkit.getPlayer(uuid)
                ?.let { UiPreferences.isActionBarHudEnabled(context, it) } ?: option.defaultEnabled

            PlayerOption.BOSSBAR_TIMERS -> Bukkit.getPlayer(uuid)
                ?.let { UiPreferences.isBossBarTimersEnabled(context, it) } ?: option.defaultEnabled

            PlayerOption.DIALOG_POPUPS -> Bukkit.getPlayer(uuid)
                ?.let { UiPreferences.isDialogPopupsEnabled(context, it) } ?: option.defaultEnabled

            else -> cache[uuid]?.get(option) ?: option.defaultEnabled
        }
    }

    fun setOption(player: Player, option: PlayerOption, enabled: Boolean) {
        when (option) {
            PlayerOption.ACTIONBAR_HUD -> {
                UiPreferences.setActionBarHudEnabled(context, player, enabled)
                context.actionBar.setHudEnabledCache(player.uniqueId, enabled)
            }

            PlayerOption.BOSSBAR_TIMERS -> {
                UiPreferences.setBossBarTimersEnabled(context, player, enabled)
                if (!enabled) context.bossBar.hideAll(player)
            }

            PlayerOption.DIALOG_POPUPS -> UiPreferences.setDialogPopupsEnabled(context, player, enabled)
            else -> {
                val map = cache.computeIfAbsent(player.uniqueId) { ConcurrentHashMap() }
                map[option] = enabled
                persistAsync(player.uniqueId, map)
            }
        }
    }

    fun toggleOption(player: Player, option: PlayerOption): Boolean {
        val next = !isEnabled(player, option)
        setOption(player, option, next)
        return next
    }

    fun getSnapshot(uuid: UUID): Map<PlayerOption, Boolean> {
        val map = cache[uuid]
        return PlayerOption.entries.associateWith { opt -> map?.get(opt) ?: opt.defaultEnabled }
    }

    fun openOptionsGui(player: Player, page: Int = 1) {
        val items = PlayerOption.entries.toList()
        val pageSize = 21 // 3 interior rows x 7 cols
        val totalPages = ceil(items.size.toDouble() / pageSize).toInt().coerceAtLeast(1)
        val safePage = page.coerceIn(1, totalPages)
        val window = MenuWindow(
            context.locale.component(
                "utility.options-title-paged",
                mapOf("page" to safePage.toString(), "total" to totalPages.toString()),
            ),
            5,
        )
        window.fillBorder(MenuItems.item(Material.GRAY_STAINED_GLASS_PANE, " "))

        val start = (safePage - 1) * pageSize
        val slice = items.subList(start, (start + pageSize).coerceAtMost(items.size))
        slice.forEachIndexed { idx, option ->
            val row = 1 + (idx / 7)
            val col = 1 + (idx % 7)
            val slot = row * 9 + col
            val state = isEnabled(player, option)
            window.set(
                slot,
                MenuItems.toggle(option.icon, context.locale.raw(option.localeKey), state, context),
            ) {
                toggleOption(player, option)
                openOptionsGui(player, safePage)
            }
        }

        window.setFooterNav(
            context = context,
            page = safePage,
            totalPages = totalPages,
            onPrev = { openOptionsGui(player, safePage - 1) },
            onNext = { openOptionsGui(player, safePage + 1) },
            showClose = true,
        )
        window.open(player)
    }

    @EventHandler(priority = EventPriority.LOW)
    fun onJoin(event: PlayerJoinEvent) {
        val uuid = event.player.uniqueId
        context.scheduler.asyncScope.launch {
            val raw = runCatching { context.playerOptionsRepository.loadRaw(uuid) }
                .onFailure { err ->
                    context.plugin.logger.warning("Failed to load player options for $uuid: ${err.message}")
                }
                .getOrNull()
            val isOnline = runCatching { Bukkit.getPlayer(uuid)?.isOnline == true }.getOrDefault(false)
            if (!isOnline) return@launch
            val loaded = raw?.let { deserialize(it) } ?: emptyMap()
            val target = cache.computeIfAbsent(uuid) { ConcurrentHashMap() }
            for ((opt, value) in loaded) {
                target.putIfAbsent(opt, value)
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val uuid = event.player.uniqueId
        cache.remove(uuid)
        context.cooldowns.clear(uuid)
    }

    private fun persistAsync(uuid: UUID, map: Map<PlayerOption, Boolean>) {
        val serialized = serialize(map)
        context.scheduler.asyncScope.launch {
            runCatching { context.playerOptionsRepository.saveRaw(uuid, serialized) }
                .onFailure { err ->
                    context.plugin.logger.warning("Failed to save player options for $uuid: ${err.message}")
                }
        }
    }

    companion object {
        fun serialize(map: Map<PlayerOption, Boolean>): String {
            return map.entries
                .sortedBy { it.key.key }
                .joinToString(";") { "${it.key.key}=${if (it.value) 1 else 0}" }
        }

        fun deserialize(raw: String): EnumMap<PlayerOption, Boolean> {
            val out = EnumMap<PlayerOption, Boolean>(PlayerOption::class.java)
            if (raw.isBlank()) return out
            for (part in raw.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val key = part.substring(0, eq).trim()
                val valStr = part.substring(eq + 1).trim()
                val opt = PlayerOption.fromKey(key) ?: continue
                out[opt] = (valStr == "1" || valStr.equals("true", ignoreCase = true))
            }
            return out
        }
    }
}
