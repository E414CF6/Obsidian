package obsidian.modules.world

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import obsidian.core.user.PlayerOption
import org.bukkit.*
import org.bukkit.block.Block
import org.bukkit.block.Sign
import org.bukkit.block.sign.Side
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.SignChangeEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerToggleSneakEvent
import org.bukkit.inventory.EquipmentSlot
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Implements CMI-style `[elevator]` sign & block elevators, block/plate launchpads,
 * and directional BossBar compass HUD.
 */
class ElevatorAndLaunchPadService(private val context: ObsidianContext) : Listener {

    @Volatile
    var elevatorsEnabled: Boolean = true
        private set

    @Volatile
    var elevatorBlockMaterial: Material = Material.DAYLIGHT_DETECTOR
        private set

    @Volatile
    var elevatorMaxDistance: Int = 64
        private set

    @Volatile
    var launchPadsEnabled: Boolean = true
        private set

    @Volatile
    var launchPadBaseMaterial: Material = Material.EMERALD_BLOCK
        private set

    @Volatile
    var launchPadPlateMaterial: Material = Material.LIGHT_WEIGHTED_PRESSURE_PLATE
        private set

    @Volatile
    var launchPadForwardPower: Double = 1.6
        private set

    @Volatile
    var launchPadUpwardPower: Double = 0.9
        private set

    private val elevatorCooldown = ConcurrentHashMap<UUID, Long>()
    private val launchCooldown = ConcurrentHashMap<UUID, Long>()
    private val launchFallImmunityUntil = ConcurrentHashMap<UUID, Long>()
    private var compassTask: ScheduledTask? = null

    init {
        reload()
    }

    fun reload() {
        val raw = context.config.raw
        elevatorsEnabled = raw.getBoolean("elevators.enabled", true)
        elevatorBlockMaterial = Material.matchMaterial(raw.getString("elevators.block", "DAYLIGHT_DETECTOR") ?: "")
            ?: Material.DAYLIGHT_DETECTOR
        elevatorMaxDistance = raw.getInt("elevators.max-distance", 64).coerceIn(4, 320)

        launchPadsEnabled = raw.getBoolean("launchpads.enabled", true)
        launchPadBaseMaterial = Material.matchMaterial(raw.getString("launchpads.base-block", "EMERALD_BLOCK") ?: "")
            ?: Material.EMERALD_BLOCK
        launchPadPlateMaterial =
            Material.matchMaterial(raw.getString("launchpads.plate-block", "LIGHT_WEIGHTED_PRESSURE_PLATE") ?: "")
                ?: Material.LIGHT_WEIGHTED_PRESSURE_PLATE
        launchPadForwardPower = raw.getDouble("launchpads.forward-power", 1.6).coerceIn(0.1, 5.0)
        launchPadUpwardPower = raw.getDouble("launchpads.upward-power", 0.9).coerceIn(0.1, 4.0)

        compassTask?.cancel()
        compassTask = context.scheduler.runGlobalTimer(1L, 1L) {
            updateCompassBossBars()
        }
    }

    fun shutdown() {
        compassTask?.cancel()
        compassTask = null
        launchFallImmunityUntil.clear()
        elevatorCooldown.clear()
        launchCooldown.clear()
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onElevatorSignCreate(event: SignChangeEvent) {
        if (!elevatorsEnabled) return
        val firstLine = PlainTextComponentSerializer.plainText().serialize(event.line(0) ?: return).trim()
        if (!firstLine.equals("[elevator]", ignoreCase = true)) return
        if (!event.player.hasPermission("obsidian.elevator.create") && !event.player.hasPermission("obsidian.admin")) {
            event.isCancelled = true
            context.locale.send(event.player, "general.no-permission")
            return
        }
        val secondLine = PlainTextComponentSerializer.plainText().serialize(event.line(1) ?: return).trim().lowercase()
        val direction = if (secondLine == "down") "Down" else "Up"
        event.line(0, TextFormatter.format("<dark_aqua>[Elevator]</dark_aqua>"))
        event.line(1, TextFormatter.format("<gray>$direction</gray>"))
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onSignInteract(event: PlayerInteractEvent) {
        if (!elevatorsEnabled) return
        if (event.hand != EquipmentSlot.HAND || event.action != Action.RIGHT_CLICK_BLOCK) return
        val block = event.clickedBlock ?: return
        val sign = block.state as? Sign ?: return
        val line0 = PlainTextComponentSerializer.plainText().serialize(sign.getSide(Side.FRONT).line(0)).trim()
        if (!line0.equals("[elevator]", ignoreCase = true)) return
        val line1 = PlainTextComponentSerializer.plainText().serialize(sign.getSide(Side.FRONT).line(1)).trim()
        val goUp = !line1.equals("down", ignoreCase = true)
        event.isCancelled = true
        trySignElevator(event.player, block, goUp)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSneakElevator(event: PlayerToggleSneakEvent) {
        if (!elevatorsEnabled || !event.isSneaking) return
        val player = event.player
        val standing = player.location.block
        val below = standing.getRelative(0, -1, 0)
        val anchor = when {
            standing.type == elevatorBlockMaterial -> standing
            below.type == elevatorBlockMaterial -> below
            else -> return
        }
        tryBlockElevator(player, anchor, goUp = false)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMoveElevatorAndLaunchPad(event: PlayerMoveEvent) {
        val player = event.player
        val to = event.to
        val from = event.from

        if (launchPadsEnabled) {
            val plateBlock = to.block
            val baseBlock = plateBlock.getRelative(0, -1, 0)
            if (plateBlock.type == launchPadPlateMaterial && baseBlock.type == launchPadBaseMaterial) {
                val now = System.currentTimeMillis()
                val readyAt = launchCooldown[player.uniqueId] ?: 0L
                if (now >= readyAt) {
                    launchCooldown[player.uniqueId] = now + 500L
                    launchFallImmunityUntil[player.uniqueId] = now + 5_000L
                    val dir = player.location.direction.setY(0).normalize().multiply(launchPadForwardPower)
                    dir.y = launchPadUpwardPower
                    player.velocity = dir
                    player.playSound(player.location, Sound.ENTITY_FIREWORK_ROCKET_LAUNCH, 1.0f, 1.2f)
                    return
                }
            }
        }

        if (elevatorsEnabled && to.y > from.y + 0.15 && !player.isFlying) {
            val anchor = from.block.let { b ->
                if (b.type == elevatorBlockMaterial) b else b.getRelative(0, -1, 0)
            }
            if (anchor.type == elevatorBlockMaterial) {
                tryBlockElevator(player, anchor, goUp = true)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLaunchFallDamage(event: EntityDamageEvent) {
        if (event.cause != EntityDamageEvent.DamageCause.FALL) return
        val player = event.entity as? Player ?: return
        val until = launchFallImmunityUntil[player.uniqueId] ?: return
        if (System.currentTimeMillis() <= until) {
            event.isCancelled = true
            launchFallImmunityUntil.remove(player.uniqueId)
        } else {
            launchFallImmunityUntil.remove(player.uniqueId)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val uuid = event.player.uniqueId
        elevatorCooldown.remove(uuid)
        launchCooldown.remove(uuid)
        launchFallImmunityUntil.remove(uuid)
    }

    private fun tryBlockElevator(player: Player, anchor: Block, goUp: Boolean) {
        if (!player.hasPermission("obsidian.elevator.use") && !player.hasPermission("obsidian.admin")) return
        val now = System.currentTimeMillis()
        if (now < (elevatorCooldown[player.uniqueId] ?: 0L)) return

        val destBlock = findVerticalBlock(anchor, goUp) { it.type == elevatorBlockMaterial } ?: return
        val targetLoc = Location(
            destBlock.world,
            destBlock.x + 0.5,
            destBlock.y + 1.0,
            destBlock.z + 0.5,
            player.location.yaw,
            player.location.pitch,
        )
        if (!isHeadroomClear(targetLoc)) return
        elevatorCooldown[player.uniqueId] = now + 350L
        teleportElevator(player, targetLoc, goUp)
    }

    private fun trySignElevator(player: Player, signBlock: Block, goUp: Boolean) {
        if (!player.hasPermission("obsidian.elevator.use") && !player.hasPermission("obsidian.admin")) return
        val now = System.currentTimeMillis()
        if (now < (elevatorCooldown[player.uniqueId] ?: 0L)) return

        val destSign = findVerticalBlock(signBlock, goUp) { b ->
            val st = b.state as? Sign ?: return@findVerticalBlock false
            val line0 = PlainTextComponentSerializer.plainText().serialize(st.getSide(Side.FRONT).line(0)).trim()
            line0.equals("[elevator]", ignoreCase = true)
        } ?: return

        val targetLoc = Location(
            destSign.world,
            destSign.x + 0.5,
            destSign.y.toDouble(),
            destSign.z + 0.5,
            player.location.yaw,
            player.location.pitch,
        )
        if (!isHeadroomClear(targetLoc)) return
        elevatorCooldown[player.uniqueId] = now + 350L
        teleportElevator(player, targetLoc, goUp)
    }

    private fun findVerticalBlock(origin: Block, goUp: Boolean, predicate: (Block) -> Boolean): Block? {
        val world = origin.world
        val step = if (goUp) 1 else -1
        for (dy in 2..elevatorMaxDistance) {
            val y = origin.y + dy * step
            if (y < world.minHeight || y >= world.maxHeight) break
            val candidate = world.getBlockAt(origin.x, y, origin.z)
            if (predicate(candidate)) return candidate
        }
        return null
    }

    private fun isHeadroomClear(loc: Location): Boolean {
        val b1 = loc.block
        val b2 = b1.getRelative(0, 1, 0)
        return !b1.type.isSolid && !b2.type.isSolid
    }

    private fun teleportElevator(player: Player, dest: Location, goUp: Boolean) {
        val origin = player.location.clone()
        player.teleportAsync(dest).thenAccept { ok ->
            if (!ok) return@thenAccept
            context.scheduler.runForEntity(player) {
                val pitch = if (goUp) 1.35f else 0.85f
                player.playSound(dest, Sound.ENTITY_ENDERMAN_TELEPORT, 0.7f, pitch)
                dest.world?.spawnParticle(Particle.PORTAL, dest.clone().add(0.0, 1.0, 0.0), 16, 0.3, 0.5, 0.3, 0.05)
                origin.world?.spawnParticle(Particle.PORTAL, origin.clone().add(0.0, 1.0, 0.0), 12, 0.3, 0.5, 0.3, 0.05)
            }
        }
    }

    private fun updateCompassBossBars() {
        for (player in Bukkit.getOnlinePlayers()) {
            val barId = "compass_${player.uniqueId}"
            val holdingCompass = player.inventory.itemInMainHand.type == Material.COMPASS ||
                    player.inventory.itemInOffHand.type == Material.COMPASS
            val enabled = holdingCompass && context.playerOptions.isEnabled(player, PlayerOption.BOSSBAR_COMPASS)
            if (!enabled) {
                context.bossBar.hide(player, barId)
                continue
            }
            val target = player.compassTarget
            val line = formatCompassBar(player.location, target)
            context.bossBar.showStatic(
                player = player,
                id = barId,
                title = TextFormatter.format(line),
                progress = 1.0f,
                color = BossBar.Color.WHITE,
            )
        }
    }

    companion object {
        fun formatCompassBar(from: Location, target: Location?): String {
            val yaw = ((from.yaw % 360f) + 360f) % 360f
            val cardinal = when {
                yaw < 22.5f || yaw >= 337.5f -> "S"
                yaw < 67.5f -> "SW"
                yaw < 112.5f -> "W"
                yaw < 157.5f -> "NW"
                yaw < 202.5f -> "N"
                yaw < 247.5f -> "NE"
                yaw < 292.5f -> "E"
                else -> "SE"
            }
            val targetText = if (target != null && target.world == from.world) {
                val dx = target.x - from.x
                val dy = target.y - from.y
                val dz = target.z - from.z
                val dist = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz).roundToInt()
                val angle = Math.toDegrees(atan2(-dx, dz))
                val rel = (((angle - yaw) + 540.0) % 360.0) - 180.0
                val arrow = when {
                    rel < -135.0 || rel > 135.0 -> "⬇"
                    rel < -45.0 -> "⬅"
                    rel > 45.0 -> "➡"
                    else -> "⬆"
                }
                "<gray>|</gray> <aqua>$arrow ${dist}m</aqua>"
            } else ""
            return "<gold>[$cardinal]</gold> <gray>${from.blockX}, ${from.blockY}, ${from.blockZ}</gray> $targetText".trim()
        }
    }
}
