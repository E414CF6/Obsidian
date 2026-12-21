package obsidian.modules.utility

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import obsidian.core.ObsidianContext
import obsidian.core.ui.ActionBarPriority
import obsidian.core.user.PlayerOption
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.DecoratedPot
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerItemDamageEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.EquipmentSlot
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles passive utility listeners:
 * - Low item durability alerts (`PlayerOption.INFORM_DURABILITY`)
 * - Decorated Pot inspection (`DecoratedPotListener`)
 * - Real-time vehicle/player speed tracker (`PlayerOption.SHOW_VEHICLE_SPEED`)
 */
class UtilityExtraListeners(private val context: ObsidianContext) : Listener {

    private val durabilityWarnCooldown = ConcurrentHashMap<UUID, Long>()
    private val lastPositions = ConcurrentHashMap<UUID, Pair<Location, Long>>()
    private var speedTask: ScheduledTask? = null

    fun start() {
        speedTask?.cancel()
        speedTask = context.scheduler.runGlobalTimer(1L, 1L) {
            tickSpeedTracker()
        }
    }

    fun stop() {
        speedTask?.cancel()
        speedTask = null
        lastPositions.clear()
        durabilityWarnCooldown.clear()
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onItemDamage(event: PlayerItemDamageEvent) {
        val player = event.player
        if (!context.playerOptions.isEnabled(player, PlayerOption.INFORM_DURABILITY)) return
        val item = event.item
        val max = item.type.maxDurability.toInt()
        if (max <= 0) return
        val meta = item.itemMeta as? org.bukkit.inventory.meta.Damageable ?: return
        val remaining = (max - meta.damage - event.damage).coerceAtLeast(0)
        val pct = (remaining * 100.0) / max
        if (pct <= 10.0) {
            val now = System.currentTimeMillis()
            val readyAt = durabilityWarnCooldown[player.uniqueId] ?: 0L
            if (now >= readyAt) {
                durabilityWarnCooldown[player.uniqueId] = now + 5_000L
                context.actionBar.pushTransientLocale(
                    player,
                    "utility.durability-low",
                    "item" to item.type.name.lowercase().replace('_', ' '),
                    "remaining" to remaining,
                    "max" to max,
                )
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDecoratedPotInspect(event: PlayerInteractEvent) {
        if (event.hand != EquipmentSlot.HAND || event.action != Action.RIGHT_CLICK_BLOCK) return
        if (!event.player.isSneaking) return
        val block = event.clickedBlock ?: return
        if (block.type != Material.DECORATED_POT) return
        val pot = block.state as? DecoratedPot ?: return
        val stack = pot.inventory.item ?: return
        if (stack.type.isAir) return
        context.actionBar.pushTransientLocale(
            event.player,
            "utility.decoratedpot-peek",
            "item" to stack.type.name.lowercase().replace('_', ' '),
            "amount" to stack.amount,
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val uuid = event.player.uniqueId
        lastPositions.remove(uuid)
        durabilityWarnCooldown.remove(uuid)
        context.actionBar.clearState(uuid, "speedtracker")
    }

    private fun tickSpeedTracker() {
        val now = System.currentTimeMillis()
        for (player in Bukkit.getOnlinePlayers()) {
            val uuid = player.uniqueId
            context.scheduler.runForEntity(player) {
                if (!player.isOnline) return@runForEntity
                if (!context.playerOptions.isEnabled(
                        player,
                        PlayerOption.SHOW_VEHICLE_SPEED
                    ) || player.vehicle == null
                ) {
                    lastPositions.remove(uuid)
                    context.actionBar.clearState(uuid, "speedtracker")
                    return@runForEntity
                }
                val currentLoc = player.location
                val prev = lastPositions.put(uuid, currentLoc.clone() to now) ?: return@runForEntity
                val (prevLoc, prevTime) = prev
                if (prevLoc.world != currentLoc.world) return@runForEntity
                val dtSec = (now - prevTime) / 1000.0
                if (dtSec <= 0.05) return@runForEntity
                val bps = prevLoc.distance(currentLoc) / dtSec
                val kmh = bps * 3.6
                context.actionBar.setLocaleState(
                    player,
                    "speedtracker",
                    ActionBarPriority.FLIGHT_CHARGE,
                    "utility.speed-tracker",
                    "bps" to "%.1f".format(bps),
                    "kmh" to "%.1f".format(kmh),
                )
            }
        }
    }
}
