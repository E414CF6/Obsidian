package obsidian.modules.world

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import obsidian.core.ObsidianContext
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityToggleGlideEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * Enforces per-world gameplay rules (`world-limits`), damage multipliers (`damage-control`),
 * and sleep-based night acceleration (`night-speedup`).
 */
class WorldLimitsService(private val context: ObsidianContext) : Listener {

    data class WorldRule(
        val forcedGameMode: GameMode? = null,
        val allowFly: Boolean? = null,
        val allowElytra: Boolean = true,
        val allowGod: Boolean = true,
    )

    private val worldRules = ConcurrentHashMap<String, WorldRule>()
    private val damageMultipliers = ConcurrentHashMap<EntityDamageEvent.DamageCause, Double>()

    @Volatile
    var nightSpeedupEnabled: Boolean = false
        private set

    @Volatile
    var nightSpeedupStepTicks: Long = 100L
        private set

    private var nightTask: ScheduledTask? = null

    init {
        reload()
    }

    fun reload() {
        worldRules.clear()
        damageMultipliers.clear()
        val raw = context.config.raw

        raw.getConfigurationSection("world-limits")?.let { sec ->
            for (worldName in sec.getKeys(false)) {
                val node = sec.getConfigurationSection(worldName) ?: continue
                val gmStr = node.getString("gamemode")?.trim()
                val gm = gmStr?.let { runCatching { GameMode.valueOf(it.uppercase()) }.getOrNull() }
                val allowFly = if (node.contains("fly")) node.getBoolean("fly") else null
                val allowElytra = node.getBoolean("elytra", true)
                val allowGod = node.getBoolean("god", true)
                worldRules[worldName.lowercase()] = WorldRule(gm, allowFly, allowElytra, allowGod)
            }
        }

        raw.getConfigurationSection("damage-control")?.let { sec ->
            for (key in sec.getKeys(false)) {
                val cause = runCatching { EntityDamageEvent.DamageCause.valueOf(key.uppercase()) }.getOrNull()
                    ?: continue
                damageMultipliers[cause] = sec.getDouble(key, 1.0).coerceAtLeast(0.0)
            }
        }

        nightSpeedupEnabled = raw.getBoolean("night-speedup.enabled", false)
        nightSpeedupStepTicks = raw.getLong("night-speedup.ticks-per-second", 100L).coerceIn(10L, 1000L)
        restartNightTask()
    }

    fun shutdown() {
        nightTask?.cancel()
        nightTask = null
    }

    fun getRule(worldName: String): WorldRule? = worldRules[worldName.lowercase()]

    fun getDamageMultiplier(cause: EntityDamageEvent.DamageCause): Double = damageMultipliers[cause] ?: 1.0

    private fun restartNightTask() {
        nightTask?.cancel()
        nightTask = null
        if (!nightSpeedupEnabled) return
        nightTask = context.scheduler.runGlobalTimer(1L, 1L) {
            for (world in Bukkit.getWorlds()) {
                if (world.environment != World.Environment.NORMAL) continue
                val time = world.time
                if (time !in 12541L..23458L) continue
                val sleeping = world.players.count { it.isSleeping }
                if (sleeping <= 0) continue
                val ratio = (sleeping.toDouble() / world.players.size.coerceAtLeast(1)).coerceIn(0.1, 1.0)
                val add = (nightSpeedupStepTicks * ratio).toLong().coerceAtLeast(1L)
                world.time = (time + add) % 24000L
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onJoin(event: PlayerJoinEvent) {
        applyWorldRules(event.player, event.player.world)
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onWorldChange(event: PlayerChangedWorldEvent) {
        applyWorldRules(event.player, event.player.world)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onToggleGlide(event: EntityToggleGlideEvent) {
        if (!event.isGliding) return
        val player = event.entity as? Player ?: return
        val rule = getRule(player.world.name) ?: return
        if (!rule.allowElytra && !player.hasPermission("obsidian.worldlimit.bypass.elytra") && !player.hasPermission("obsidian.admin")) {
            event.isCancelled = true
            context.actionBar.pushTransientLocale(player, "world.elytra-disabled")
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDamage(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        val mult = damageMultipliers[event.cause] ?: return
        if (mult <= 0.0) {
            event.isCancelled = true
        } else if (mult != 1.0) {
            event.damage = event.damage * mult
        }
        val rule = getRule(player.world.name)
        if (rule != null && !rule.allowGod) {
            val profile = context.users.getCached(player)
            if (profile.godMode) {
                profile.godMode = false
                profile.markDirty()
            }
        }
    }

    private fun applyWorldRules(player: Player, world: World) {
        val rule = getRule(world.name) ?: return
        context.scheduler.runForEntity(player) {
            if (!player.isOnline) return@runForEntity
            if (rule.forcedGameMode != null &&
                !player.hasPermission("obsidian.worldlimit.bypass.gamemode") &&
                !player.hasPermission("obsidian.admin")
            ) {
                player.gameMode = rule.forcedGameMode
            }
            if (rule.allowFly == false &&
                !player.hasPermission("obsidian.worldlimit.bypass.fly") &&
                !player.hasPermission("obsidian.admin")
            ) {
                player.isFlying = false
                player.allowFlight = false
            } else if (rule.allowFly == true) {
                player.allowFlight = true
            }
            if (!rule.allowElytra && player.isGliding &&
                !player.hasPermission("obsidian.worldlimit.bypass.elytra") &&
                !player.hasPermission("obsidian.admin")
            ) {
                player.isGliding = false
            }
            if (!rule.allowGod) {
                val profile = context.users.getCached(player)
                if (profile.godMode) {
                    profile.godMode = false
                    profile.markDirty()
                }
            }
        }
    }
}
