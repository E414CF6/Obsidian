package obsidian.modules.automation

import obsidian.core.ObsidianContext
import obsidian.core.command.SpecializedCommandExecutor
import obsidian.core.config.YamlConfigFile
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityToggleGlideEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.*
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Executes configured [SpecializedCommandExecutor] hooks on player lifecycle events (`eventactions.yml`),
 * covering all 22 built-in event triggers.
 */
class EventActionService(private val context: ObsidianContext) : Listener {

    private val file = YamlConfigFile(context.plugin, "eventactions.yml")
    private val actions = LinkedHashMap<String, List<String>>()
    private val lastVoidDispatch = ConcurrentHashMap<UUID, Long>()
    private val lastPvpDispatch = ConcurrentHashMap<UUID, Long>()

    init {
        reload()
    }

    fun reload() {
        file.reload()
        actions.clear()
        val sec = file.yaml.getConfigurationSection("events") ?: return
        for (key in sec.getKeys(false)) {
            val enabled = sec.getBoolean("$key.enabled", true)
            if (enabled) {
                val cmds = sec.getStringList("$key.commands")
                if (cmds.isNotEmpty()) {
                    actions[normalizeKey(key)] = cmds
                }
            }
        }
    }

    fun dispatchEvent(eventKey: String, player: Player, extra: Map<String, String> = emptyMap()) {
        val cmds = actions[normalizeKey(eventKey)] ?: return
        if (cmds.isEmpty()) return
        SpecializedCommandExecutor.executeAll(context, cmds, player, extra)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val p = event.player
        if (!p.hasPlayedBefore()) {
            dispatchEvent("first-join", p)
        }
        dispatchEvent("join", p)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        lastVoidDispatch.remove(event.player.uniqueId)
        lastPvpDispatch.remove(event.player.uniqueId)
        dispatchEvent("quit", event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onDeath(event: PlayerDeathEvent) {
        val victim = event.entity
        dispatchEvent("death", victim)
        val killer = victim.killer
        if (killer != null && killer != victim) {
            dispatchEvent(
                "player-kill-player",
                killer,
                mapOf("victim" to victim.name, "killer" to killer.name),
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onRespawn(event: PlayerRespawnEvent) {
        context.scheduler.runForEntityDelayed(event.player, 1L) {
            if (event.player.isOnline) dispatchEvent("respawn", event.player)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldChange(event: PlayerChangedWorldEvent) {
        dispatchEvent(
            "world-change",
            event.player,
            mapOf("from_world" to event.from.name, "to_world" to event.player.world.name),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPreWorldTeleport(event: PlayerTeleportEvent) {
        val fromWorld = event.from.world ?: return
        val toWorld = event.to.world ?: return
        if (fromWorld != toWorld) {
            dispatchEvent(
                "pre-world-change",
                event.player,
                mapOf("from_world" to fromWorld.name, "to_world" to toWorld.name),
            )
        }
        dispatchEvent(
            "teleport",
            event.player,
            mapOf("cause" to event.cause.name.lowercase()),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBedEnter(event: PlayerBedEnterEvent) {
        dispatchEvent("bed-enter", event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onBedLeave(event: PlayerBedLeaveEvent) {
        dispatchEvent("bed-leave", event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onGameModeChange(event: PlayerGameModeChangeEvent) {
        dispatchEvent(
            "gamemode-change",
            event.player,
            mapOf("gamemode" to event.newGameMode.name.lowercase()),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onKick(event: PlayerKickEvent) {
        dispatchEvent("kick", event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onLevelChange(event: PlayerLevelChangeEvent) {
        dispatchEvent(
            "level-change",
            event.player,
            mapOf("old_level" to event.oldLevel.toString(), "new_level" to event.newLevel.toString()),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVoidFall(event: PlayerMoveEvent) {
        val to = event.to
        val minY = to.world?.minHeight ?: return
        if (to.y < minY - 4) {
            val now = System.currentTimeMillis()
            val last = lastVoidDispatch[event.player.uniqueId] ?: 0L
            if (now - last > 5_000L) {
                lastVoidDispatch[event.player.uniqueId] = now
                dispatchEvent("void-fall", event.player)
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onElytraToggle(event: EntityToggleGlideEvent) {
        val player = event.entity as? Player ?: return
        if (event.isGliding) {
            dispatchEvent("elytra-start", player)
        } else {
            dispatchEvent("elytra-end", player)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSwapHand(event: PlayerSwapHandItemsEvent) {
        if (event.player.isSneaking) {
            dispatchEvent("sneak-swap-hand", event.player)
        } else {
            dispatchEvent("swap-hand", event.player)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onAdvancement(event: PlayerAdvancementDoneEvent) {
        val key = event.advancement.key.key
        if (key.startsWith("recipes/")) return
        dispatchEvent("advancement-done", event.player, mapOf("advancement" to key))
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPvpHit(event: EntityDamageByEntityEvent) {
        val victim = event.entity as? Player ?: return
        val attacker = event.damager as? Player ?: return
        if (victim == attacker) return
        val now = System.currentTimeMillis()
        val last = lastPvpDispatch[attacker.uniqueId] ?: 0L
        if (now - last > 10_000L) {
            lastPvpDispatch[attacker.uniqueId] = now
            dispatchEvent("pvp-start", attacker, mapOf("target" to victim.name))
        }
    }

    companion object {
        private val aliases = mapOf(
            "firstjoinserver" to "first-join",
            "joinserver" to "join",
            "quitserver" to "quit",
            "playerdeath" to "death",
            "playerkillplayer" to "player-kill-player",
            "playerrespawn" to "respawn",
            "playerteleport" to "teleport",
            "bedleave" to "bed-leave",
            "bedenter" to "bed-enter",
            "playerworldchange" to "world-change",
            "playerpreworldchange" to "pre-world-change",
            "playergamemodechange" to "gamemode-change",
            "playerkick" to "kick",
            "playerban" to "ban",
            "playerlevelchange" to "level-change",
            "voidfall" to "void-fall",
            "elytrastartglide" to "elytra-start",
            "elytraendglide" to "elytra-end",
            "sneakingswaphanditems" to "sneak-swap-hand",
            "swaphanditems" to "swap-hand",
            "advancementdone" to "advancement-done",
            "pvpstart" to "pvp-start",
        )

        fun normalizeKey(raw: String): String {
            val clean = raw.trim().lowercase()
            return aliases[clean.replace("-", "").replace("_", "")] ?: clean
        }
    }
}
