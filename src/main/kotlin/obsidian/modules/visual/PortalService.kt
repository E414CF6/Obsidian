package obsidian.modules.visual

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import obsidian.core.ObsidianContext
import obsidian.core.command.SpecializedCommandExecutor
import obsidian.core.config.YamlConfigFile
import obsidian.core.database.StoredLocation
import obsidian.modules.teleport.TeleportService
import obsidian.modules.warp.WarpService
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause
import java.util.*
import java.util.concurrent.ConcurrentHashMap

data class PortalDefinition(
    val name: String,
    val region: CuboidRegion,
    var targetLocation: StoredLocation? = null,
    var targetWarp: String? = null,
    var permission: String? = null,
    var cooldownSeconds: Long = 3L,
    var commands: List<String> = emptyList(),
    var enabled: Boolean = true,
    var particle: String? = null,
    var sound: String? = null,
    var pushbackOnDeny: Boolean = true,
)

/**
 * Manages cuboid portals (`portals.yml`), entry detection, cooldowns, particle borders, sounds,
 * warp/location targets, and specialized commands.
 */
class PortalService(private val context: ObsidianContext) : Listener {

    private val portalsFile = YamlConfigFile(context.plugin, "portals.yml")
    private val portals = ConcurrentHashMap<String, PortalDefinition>()
    private val triggerCooldowns = ConcurrentHashMap<UUID, Long>()
    private val denyMessageCooldowns = ConcurrentHashMap<UUID, Long>()

    @Volatile
    private var particleTask: ScheduledTask? = null

    init {
        reload()
    }

    fun reload() {
        particleTask?.cancel()
        particleTask = null
        portalsFile.reload()
        portals.clear()
        val sec = portalsFile.yaml.getConfigurationSection("portals") ?: return
        for (key in sec.getKeys(false)) {
            val node = sec.getConfigurationSection(key) ?: continue
            val region = CuboidRegion.deserialize(node.getString("region")) ?: continue
            val portal = PortalDefinition(
                name = key,
                region = region,
                targetLocation = StoredLocation.deserialize(node.getString("target-location")),
                targetWarp = node.getString("target-warp")?.takeIf { it.isNotBlank() },
                permission = node.getString("permission")?.takeIf { it.isNotBlank() },
                cooldownSeconds = node.getLong("cooldown-seconds", 3L).coerceAtLeast(0L),
                commands = node.getStringList("commands"),
                enabled = node.getBoolean("enabled", true),
                particle = node.getString("particle")?.takeIf { it.isNotBlank() },
                sound = node.getString("sound")?.takeIf { it.isNotBlank() },
                pushbackOnDeny = node.getBoolean("pushback-on-deny", true),
            )
            portals[key.lowercase()] = portal
        }
        startParticleTimer()
    }

    private fun startParticleTimer() {
        if (portals.values.none { it.enabled && !it.particle.isNullOrBlank() }) return
        val intervalSeconds = context.config.raw.getLong("visual.portal-particle-seconds", 2L).coerceAtLeast(1L)
        particleTask = context.scheduler.runGlobalTimer(intervalSeconds, intervalSeconds) {
            for (portal in portals.values) {
                if (!portal.enabled) continue
                val particleName = portal.particle ?: continue
                val particle = runCatching { Particle.valueOf(particleName.uppercase()) }.getOrNull() ?: continue
                val world = Bukkit.getWorld(portal.region.worldName) ?: continue
                val r = portal.region
                val cx = (r.minX + r.maxX) / 2.0 + 0.5
                val cz = (r.minZ + r.maxZ) / 2.0 + 0.5
                if (!world.isChunkLoaded(cx.toInt() shr 4, cz.toInt() shr 4)) continue
                val sampleLoc = Location(world, cx, (r.minY + r.maxY) / 2.0 + 0.5, cz)
                context.scheduler.runAtLocation(sampleLoc) {
                    val corners = buildPortalBorderPoints(r)
                    for ((px, py, pz) in corners) {
                        world.spawnParticle(particle, px, py, pz, 1, 0.05, 0.05, 0.05, 0.0)
                    }
                }
            }
        }
    }

    fun shutdown() {
        particleTask?.cancel()
        particleTask = null
    }

    fun getAllPortals(): List<PortalDefinition> = portals.values.toList()

    fun getPortal(name: String): PortalDefinition? = portals[name.lowercase()]

    fun createOrUpdatePortal(portal: PortalDefinition) {
        portals[portal.name.lowercase()] = portal
        val base = "portals.${portal.name}"
        portalsFile.yaml.set("$base.region", portal.region.serialize())
        portalsFile.yaml.set("$base.target-location", portal.targetLocation?.serialize())
        portalsFile.yaml.set("$base.target-warp", portal.targetWarp)
        portalsFile.yaml.set("$base.permission", portal.permission)
        portalsFile.yaml.set("$base.cooldown-seconds", portal.cooldownSeconds)
        portalsFile.yaml.set("$base.commands", portal.commands)
        portalsFile.yaml.set("$base.enabled", portal.enabled)
        portalsFile.yaml.set("$base.particle", portal.particle)
        portalsFile.yaml.set("$base.sound", portal.sound)
        portalsFile.yaml.set("$base.pushback-on-deny", portal.pushbackOnDeny)
        portalsFile.save()
        if (particleTask == null && !portal.particle.isNullOrBlank()) {
            startParticleTimer()
        }
    }

    fun removePortal(name: String): Boolean {
        val removed = portals.remove(name.lowercase()) ?: return false
        portalsFile.yaml.set("portals.${removed.name}", null)
        portalsFile.save()
        if (portals.values.none { it.enabled && !it.particle.isNullOrBlank() }) {
            particleTask?.cancel()
            particleTask = null
        }
        return true
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMove(event: PlayerMoveEvent) {
        val from = event.from
        val to = event.to
        if (from.world == to.world && from.blockX == to.blockX && from.blockY == to.blockY && from.blockZ == to.blockZ) {
            return
        }
        if (portals.isEmpty()) return

        val player = event.player
        val worldName = to.world.name
        val bx = to.blockX
        val by = to.blockY
        val bz = to.blockZ

        val matching = portals.values.firstOrNull {
            it.enabled && it.region.contains(worldName, bx, by, bz) && !it.region.contains(
                from.world.name,
                from.blockX,
                from.blockY,
                from.blockZ
            )
        } ?: return

        val now = System.currentTimeMillis()
        val perm = matching.permission
        if (!perm.isNullOrBlank() && !player.hasPermission(perm) && !player.hasPermission("obsidian.admin")) {
            val lastDeny = denyMessageCooldowns[player.uniqueId] ?: 0L
            if (now - lastDeny >= DENY_MESSAGE_COOLDOWN_MS) {
                denyMessageCooldowns[player.uniqueId] = now
                context.locale.send(player, "general.no-permission")
            }
            if (matching.pushbackOnDeny) {
                val pushDir = from.toVector().subtract(to.toVector())
                if (pushDir.lengthSquared() > 0.0001) {
                    pushDir.normalize().multiply(0.55).setY(0.25)
                    player.velocity = pushDir
                }
            }
            return
        }

        val last = triggerCooldowns[player.uniqueId] ?: 0L
        if (now - last < matching.cooldownSeconds * 1000L) return
        triggerCooldowns[player.uniqueId] = now

        triggerPortal(player, matching)
    }

    private fun triggerPortal(player: Player, portal: PortalDefinition) {
        val warpName = portal.targetWarp
        val tpService = context.getService<TeleportService>()
        val warpService = context.getService<WarpService>()

        if (!warpName.isNullOrBlank() && warpService != null) {
            val warp = warpService.getWarp(warpName)
            if (warp != null) {
                warpService.teleportToWarp(player, warp)
            }
        } else {
            val dest = portal.targetLocation?.toBukkitLocation()
            if (dest != null) {
                if (tpService != null) {
                    tpService.teleport(player, dest, TeleportCause.PLUGIN, ensureSafe = true, recordBack = true)
                } else {
                    player.teleportAsync(dest)
                }
            }
        }

        portal.sound?.let { soundName ->
            runCatching { Sound.valueOf(soundName.uppercase()) }.getOrNull()?.let { sound ->
                context.scheduler.runForEntity(player) {
                    if (player.isOnline) {
                        player.playSound(player.location, sound, 0.8f, 1.0f)
                    }
                }
            }
        }

        if (portal.commands.isNotEmpty()) {
            SpecializedCommandExecutor.executeAll(
                context,
                portal.commands,
                player,
                mapOf("portal" to portal.name),
            )
        }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        triggerCooldowns.remove(event.player.uniqueId)
        denyMessageCooldowns.remove(event.player.uniqueId)
    }

    companion object {
        private const val DENY_MESSAGE_COOLDOWN_MS = 3_000L

        internal fun buildPortalBorderPoints(
            region: CuboidRegion,
            maxPoints: Int = 24
        ): List<Triple<Double, Double, Double>> {
            val minX = region.minX.toDouble()
            val maxX = region.maxX + 1.0
            val minY = region.minY.toDouble()
            val maxY = region.maxY + 1.0
            val minZ = region.minZ.toDouble()
            val maxZ = region.maxZ + 1.0
            val midX = (minX + maxX) / 2.0
            val midY = (minY + maxY) / 2.0
            val midZ = (minZ + maxZ) / 2.0

            val candidates = listOf(
                Triple(minX, minY, minZ), Triple(maxX, minY, minZ),
                Triple(minX, minY, maxZ), Triple(maxX, minY, maxZ),
                Triple(minX, maxY, minZ), Triple(maxX, maxY, minZ),
                Triple(minX, maxY, maxZ), Triple(maxX, maxY, maxZ),
                Triple(midX, minY, minZ), Triple(midX, minY, maxZ),
                Triple(midX, maxY, minZ), Triple(midX, maxY, maxZ),
                Triple(minX, midY, minZ), Triple(maxX, midY, minZ),
                Triple(minX, midY, maxZ), Triple(maxX, midY, maxZ),
                Triple(minX, minY, midZ), Triple(maxX, minY, midZ),
                Triple(minX, maxY, midZ), Triple(maxX, maxY, midZ),
            )
            return candidates.take(maxPoints)
        }
    }
}
