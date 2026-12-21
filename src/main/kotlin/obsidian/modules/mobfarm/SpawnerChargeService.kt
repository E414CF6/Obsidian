package obsidian.modules.mobfarm

import kotlinx.coroutines.launch
import obsidian.core.ObsidianContext
import obsidian.core.database.SpawnerChargeRecord
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.CreatureSpawner
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.EntityType
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Silk Touch spawner mining with per-player charge quotas, chunk spawner density limits,
 * and spawner property editing.
 */
class SpawnerChargeService(private val context: ObsidianContext) : Listener {

    private val cache = ConcurrentHashMap<UUID, Int>()
    private val lastUpdatedCache = ConcurrentHashMap<UUID, Long>()

    @Volatile
    var enabled: Boolean = true
        private set

    @Volatile
    var defaultCharges: Int = 3
        private set

    @Volatile
    var maxCharges: Int = 100
        private set

    @Volatile
    var rechargeIntervalSeconds: Long = 0L
        private set

    @Volatile
    var silkTouchRequired: Boolean = true
        private set

    @Volatile
    var dropChance: Double = 100.0
        private set

    @Volatile
    var maxSpawnersPerChunk: Int = 0
        private set

    init {
        reload()
    }

    fun reload() {
        val raw = context.config.raw
        enabled = raw.getBoolean("spawners.charge.enabled", true)
        defaultCharges = raw.getInt("spawners.charge.default-charges", 3).coerceAtLeast(0)
        maxCharges = raw.getInt("spawners.charge.max-charges", 100).coerceAtLeast(1)
        silkTouchRequired = raw.getBoolean("spawners.charge.silk-touch-required", true)
        dropChance = raw.getDouble("spawners.charge.drop-chance", 100.0).coerceIn(0.0, 100.0)
        maxSpawnersPerChunk = raw.getInt("spawners.charge.max-spawners-per-chunk", 0).coerceAtLeast(0)
        rechargeIntervalSeconds = raw.getLong("spawners.charge.recharge-interval-seconds", 0L).coerceAtLeast(0L)
    }

    fun getCharges(uuid: UUID): Int {
        applyRechargeIfDue(uuid)
        return cache[uuid] ?: defaultCharges
    }

    fun getCooldownRemainingSeconds(uuid: UUID, now: Long = System.currentTimeMillis()): Long {
        if (rechargeIntervalSeconds <= 0L) return 0L
        val current = cache[uuid] ?: return 0L
        if (current >= maxCharges) return 0L
        val last = lastUpdatedCache[uuid] ?: now
        val elapsedSec = ((now - last) / 1000L).coerceAtLeast(0L)
        return (rechargeIntervalSeconds - (elapsedSec % rechargeIntervalSeconds)).coerceAtLeast(0L)
    }

    private fun applyRechargeIfDue(uuid: UUID, now: Long = System.currentTimeMillis()) {
        if (rechargeIntervalSeconds <= 0L) return
        val current = cache[uuid] ?: return
        if (current >= maxCharges) {
            lastUpdatedCache[uuid] = now
            return
        }
        val last = lastUpdatedCache[uuid] ?: run {
            lastUpdatedCache[uuid] = now
            return
        }
        val intervalMs = rechargeIntervalSeconds * 1000L
        val gained = ((now - last) / intervalMs).toInt()
        if (gained > 0) {
            val next = (current + gained).coerceAtMost(maxCharges)
            cache[uuid] = next
            lastUpdatedCache[uuid] = if (next >= maxCharges) now else last + gained * intervalMs
            persistAsync(uuid, next)
        }
    }

    fun setCharges(uuid: UUID, amount: Int): Int {
        val clamped = amount.coerceIn(0, maxCharges)
        val now = System.currentTimeMillis()
        cache[uuid] = clamped
        lastUpdatedCache[uuid] = now
        persistAsync(uuid, clamped)
        return clamped
    }

    fun addCharges(uuid: UUID, delta: Int): Int {
        val next = (getCharges(uuid) + delta).coerceIn(0, maxCharges)
        val now = System.currentTimeMillis()
        cache[uuid] = next
        if (next >= maxCharges || !lastUpdatedCache.containsKey(uuid)) {
            lastUpdatedCache[uuid] = now
        }
        persistAsync(uuid, next)
        return next
    }

    private fun persistAsync(uuid: UUID, charges: Int) {
        context.scheduler.asyncScope.launch {
            context.spawnerChargeRepository.upsert(SpawnerChargeRecord(uuid, charges, System.currentTimeMillis()))
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onSpawnerBreak(event: BlockBreakEvent) {
        if (!enabled) return
        val block = event.block
        if (block.type != Material.SPAWNER) return
        val player = event.player
        if (player.gameMode == GameMode.CREATIVE) return

        val tool = player.inventory.itemInMainHand
        if (silkTouchRequired && !tool.containsEnchantment(Enchantment.SILK_TOUCH)) {
            return
        }
        if (!player.hasPermission("obsidian.spawner.silktouch") && !player.hasPermission("obsidian.admin")) {
            return
        }

        val bypassCharges = player.hasPermission("obsidian.spawner.charges.bypass") ||
                player.hasPermission("obsidian.admin")
        val current = getCharges(player.uniqueId)
        if (!bypassCharges && current <= 0) {
            event.isCancelled = true
            context.locale.send(player, "mobfarm.spawner-no-charges")
            return
        }

        val spawner = block.state as? CreatureSpawner ?: return
        val spawnedType = spawner.spawnedType ?: EntityType.PIG

        event.isDropItems = false
        event.expToDrop = 0

        if (dropChance < 100.0 && Random.nextDouble(0.0, 100.0) > dropChance) {
            context.locale.send(player, "mobfarm.spawner-drop-failed")
            return
        }

        if (!bypassCharges) {
            val remaining = setCharges(player.uniqueId, current - 1)
            context.locale.send(player, "mobfarm.spawner-charge-used", "charges" to remaining)
        }

        val drop = ItemStack(Material.SPAWNER, 1).apply {
            val meta = itemMeta as? BlockStateMeta
            if (meta != null) {
                val bs = meta.blockState as? CreatureSpawner
                if (bs != null) {
                    bs.spawnedType = spawnedType
                    meta.blockState = bs
                }
                meta.displayName(
                    context.locale.component("mobfarm.spawner-item-name", mapOf("type" to spawnedType.name))
                )
                itemMeta = meta
            }
        }
        block.world.dropItemNaturally(block.location.add(0.5, 0.5, 0.5), drop)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onSpawnerPlace(event: BlockPlaceEvent) {
        val block = event.blockPlaced
        if (block.type != Material.SPAWNER) return
        val player = event.player

        if (maxSpawnersPerChunk > 0 &&
            !player.hasPermission("obsidian.mobfarm.bypasslimit.*") &&
            !player.hasPermission("obsidian.admin")
        ) {
            val count = block.chunk.tileEntities.count { it is CreatureSpawner }
            if (count > maxSpawnersPerChunk) {
                event.isCancelled = true
                context.locale.send(player, "mobfarm.spawner-chunk-limit", "limit" to maxSpawnersPerChunk)
                return
            }
        }

        val meta = event.itemInHand.itemMeta as? BlockStateMeta ?: return
        val sourceSpawner = meta.blockState as? CreatureSpawner ?: return
        val type = sourceSpawner.spawnedType ?: return
        val placedState = block.state as? CreatureSpawner ?: return
        placedState.spawnedType = type
        placedState.update(true, false)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val uuid = event.player.uniqueId
        context.scheduler.asyncScope.launch {
            val rec = context.spawnerChargeRepository.findByUuid(uuid)
            if (rec != null) {
                cache[uuid] = rec.charges
                lastUpdatedCache[uuid] = rec.lastUpdated
            } else {
                cache.putIfAbsent(uuid, defaultCharges)
                lastUpdatedCache.putIfAbsent(uuid, System.currentTimeMillis())
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        cache.remove(event.player.uniqueId)
        lastUpdatedCache.remove(event.player.uniqueId)
    }
}
