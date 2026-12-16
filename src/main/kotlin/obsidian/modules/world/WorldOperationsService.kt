package obsidian.modules.world

import obsidian.core.ObsidianContext
import org.bukkit.TreeType
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.EndGateway
import org.bukkit.block.data.*
import org.bukkit.entity.Player
import java.lang.management.ManagementFactory
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom

/**
 * Provides world/chunk/block utilities for `WorldModule`:
 * `/preview`, `/tree`, `/blockcycling`, `/endgateway`, and `/servertime`.
 */
class WorldOperationsService(private val context: ObsidianContext) {

    private val activePreviews = ConcurrentHashMap.newKeySet<java.util.UUID>()

    fun previewChunks(player: Player, outerRadius: Int, innerRadius: Int = 0) {
        val uuid = player.uniqueId
        if (!activePreviews.add(uuid)) {
            context.locale.send(player, "world.preview-already-running")
            return
        }
        val clampedOuter = outerRadius.coerceIn(1, 32)
        val clampedInner = innerRadius.coerceIn(0, clampedOuter - 1)
        val center = player.location
        val world = center.world ?: run {
            activePreviews.remove(uuid)
            return
        }
        val cx = center.blockX shr 4
        val cz = center.blockZ shr 4
        val coords = mutableListOf<Pair<Int, Int>>()
        for (dx in -clampedOuter..clampedOuter) {
            for (dz in -clampedOuter..clampedOuter) {
                if (clampedInner > 0 && kotlin.math.abs(dx) <= clampedInner && kotlin.math.abs(dz) <= clampedInner) {
                    continue
                }
                coords.add((cx + dx) to (cz + dz))
            }
        }
        context.locale.send(player, "world.preview-started", "count" to coords.size)

        fun loadNext(index: Int) {
            if (!player.isOnline || index >= coords.size) {
                activePreviews.remove(uuid)
                if (player.isOnline) context.locale.send(player, "world.preview-finished")
                return
            }
            val (tx, tz) = coords[index]
            world.getChunkAtAsync(tx, tz).whenComplete { _, _ ->
                if (index % 10 == 0 || index == coords.lastIndex) {
                    context.actionBar.pushTransientLocale(
                        player,
                        "world.preview-progress",
                        "done" to (index + 1),
                        "total" to coords.size,
                    )
                }
                context.scheduler.runGlobalDelayed(1L) {
                    loadNext(index + 1)
                }
            }
        }
        loadNext(0)
    }

    fun generateTreeAtTarget(player: Player, treeType: TreeType): Boolean {
        val target = player.getTargetBlockExact(32) ?: return false
        val placeLoc = target.getRelative(BlockFace.UP).location
        return target.world.generateTree(placeLoc, ThreadLocalRandom.current(), treeType)
    }

    fun cycleBlockState(block: Block): String? {
        val data = block.blockData
        var changedDesc: String? = null
        when (data) {
            is Directional -> {
                val faces = data.faces.toList()
                if (faces.size > 1) {
                    val next = faces[(faces.indexOf(data.facing) + 1) % faces.size]
                    data.facing = next
                    changedDesc = "facing=${next.name.lowercase()}"
                }
            }

            is Orientable -> {
                val axes = data.axes.toList()
                if (axes.size > 1) {
                    val next = axes[(axes.indexOf(data.axis) + 1) % axes.size]
                    data.axis = next
                    changedDesc = "axis=${next.name.lowercase()}"
                }
            }

            is Bisected -> {
                val next = if (data.half == Bisected.Half.TOP) Bisected.Half.BOTTOM else Bisected.Half.TOP
                data.half = next
                changedDesc = "half=${next.name.lowercase()}"
            }

            is Openable -> {
                data.isOpen = !data.isOpen
                changedDesc = "open=${data.isOpen}"
            }

            is Lightable -> {
                data.isLit = !data.isLit
                changedDesc = "lit=${data.isLit}"
            }

            is Powerable -> {
                data.isPowered = !data.isPowered
                changedDesc = "powered=${data.isPowered}"
            }

            is Ageable -> {
                val next = if (data.age >= data.maximumAge) 0 else data.age + 1
                data.age = next
                changedDesc = "age=$next/${data.maximumAge}"
            }

            is Waterlogged -> {
                data.isWaterlogged = !data.isWaterlogged
                changedDesc = "waterlogged=${data.isWaterlogged}"
            }
        }
        if (changedDesc != null) {
            block.setBlockData(data, false)
        }
        return changedDesc
    }

    fun toggleEndGatewayBeam(block: Block): Boolean? {
        val state = block.state as? EndGateway ?: return null
        val active = state.age <= 0L
        state.age = if (active) 200L else 0L
        state.isExactTeleport = !state.isExactTeleport
        state.update(true, false)
        return state.isExactTeleport
    }

    fun getServerTimeSnapshot(): ServerTimeSnapshot {
        val now = ZonedDateTime.now()
        val formatted = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z"))
        val uptimeMs = ManagementFactory.getRuntimeMXBean().uptime
        return ServerTimeSnapshot(formatted, uptimeMs)
    }

    data class ServerTimeSnapshot(val wallClock: String, val uptimeMillis: Long)
}
