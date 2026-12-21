package obsidian.modules.moderation

import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Container
import org.bukkit.entity.Player
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

data class ScanResult(
    val material: Material,
    val playerMatches: List<Pair<String, Int>>,
    val containerMatches: List<ContainerScanEntry>,
    val totalCount: Long,
)

data class ContainerScanEntry(
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    val count: Int,
)

/**
 * Scans online player inventories, ender chests, shulker contents, and loaded containers
 * for specific materials, multi-criteria [ItemSearchCriteria], or [EntitySearchCriteria] density.
 */
class ScanService(private val context: ObsidianContext) {

    fun scan(material: Material, minAmount: Int = 1): CompletableFuture<ScanResult> {
        return scanByCriteria(ItemSearchCriteria(material = material, minAmount = minAmount))
    }

    fun scanByCriteria(criteria: ItemSearchCriteria): CompletableFuture<ScanResult> {
        val playerMatches = ConcurrentLinkedQueue<Pair<String, Int>>()
        val containerMatches = ConcurrentLinkedQueue<ContainerScanEntry>()
        val total = AtomicLong(0L)
        val tasks = mutableListOf<CompletableFuture<Void>>()

        for (p in Bukkit.getOnlinePlayers().toList()) {
            val f = CompletableFuture<Void>()
            tasks += f
            context.scheduler.runForEntity(p) {
                try {
                    var pCount = 0
                    for (item in p.inventory.contents) {
                        pCount += criteria.countMatches(item)
                    }
                    for (item in p.enderChest.contents) {
                        pCount += criteria.countMatches(item)
                    }
                    if (pCount >= criteria.minAmount) {
                        playerMatches += p.name to pCount
                    }
                    total.addAndGet(pCount.toLong())
                } finally {
                    f.complete(null)
                }
            }
        }

        for (world in Bukkit.getWorlds()) {
            val seaY = world.seaLevel.toDouble()
            for (chunk in world.loadedChunks) {
                val cx = chunk.x
                val cz = chunk.z
                val center = Location(world, (cx shl 4) + 8.0, seaY, (cz shl 4) + 8.0)
                val f = CompletableFuture<Void>()
                tasks += f
                context.scheduler.runAtLocation(center) {
                    try {
                        if (!world.isChunkLoaded(cx, cz)) return@runAtLocation
                        val loadedChunk = world.getChunkAt(cx, cz)
                        for (tile in loadedChunk.tileEntities) {
                            if (tile is Container) {
                                var cCount = 0
                                for (item in tile.inventory.contents) {
                                    cCount += criteria.countMatches(item)
                                }
                                if (cCount >= criteria.minAmount) {
                                    val loc = tile.location
                                    containerMatches += ContainerScanEntry(
                                        world = world.name,
                                        x = loc.blockX,
                                        y = loc.blockY,
                                        z = loc.blockZ,
                                        count = cCount,
                                    )
                                }
                                total.addAndGet(cCount.toLong())
                            }
                        }
                    } finally {
                        f.complete(null)
                    }
                }
            }
        }

        if (tasks.isEmpty()) {
            return CompletableFuture.completedFuture(
                ScanResult(criteria.material ?: Material.AIR, emptyList(), emptyList(), 0L)
            )
        }
        return CompletableFuture.allOf(*tasks.toTypedArray()).thenApply {
            ScanResult(
                material = criteria.material ?: Material.AIR,
                playerMatches = playerMatches.sortedByDescending { it.second },
                containerMatches = containerMatches.sortedByDescending { it.count },
                totalCount = total.get(),
            )
        }
    }

    fun scanEntities(criteria: EntitySearchCriteria): CompletableFuture<List<EntityChunkMatch>> {
        val matches = ConcurrentLinkedQueue<EntityChunkMatch>()
        val tasks = mutableListOf<CompletableFuture<Void>>()

        for (world in Bukkit.getWorlds()) {
            val seaY = world.seaLevel
            for (chunk in world.loadedChunks) {
                val cx = chunk.x
                val cz = chunk.z
                val center = Location(world, (cx shl 4) + 8.0, seaY.toDouble(), (cz shl 4) + 8.0)
                val f = CompletableFuture<Void>()
                tasks += f
                context.scheduler.runAtLocation(center) {
                    try {
                        if (!world.isChunkLoaded(cx, cz)) return@runAtLocation
                        val loadedChunk = world.getChunkAt(cx, cz)
                        var count = 0
                        var sampleY = seaY
                        for (entity in loadedChunk.entities) {
                            if (criteria.entityType != null && entity.type != criteria.entityType) continue
                            if (!criteria.customNameContains.isNullOrBlank()) {
                                val name = entity.customName()?.let {
                                    PlainTextComponentSerializer.plainText().serialize(it)
                                } ?: continue
                                if (!name.contains(criteria.customNameContains, ignoreCase = true)) continue
                            }
                            if (count == 0) sampleY = entity.location.blockY
                            count++
                        }
                        if (count >= criteria.minPerChunk) {
                            matches += EntityChunkMatch(
                                world = world.name,
                                chunkX = cx,
                                chunkZ = cz,
                                centerX = (cx shl 4) + 8,
                                centerY = sampleY,
                                centerZ = (cz shl 4) + 8,
                                count = count,
                            )
                        }
                    } finally {
                        f.complete(null)
                    }
                }
            }
        }

        if (tasks.isEmpty()) {
            return CompletableFuture.completedFuture(emptyList())
        }
        return CompletableFuture.allOf(*tasks.toTypedArray()).thenApply {
            matches.sortedByDescending { it.count }
        }
    }

    fun sendClickableContainerLinks(viewer: Player, entries: List<ContainerScanEntry>, limit: Int = 10) {
        val tpLabel = context.locale.raw("moderation.scan-tp-label")
        entries.take(limit).forEach { entry ->
            val label = TextFormatter.format(
                "<gray>• <aqua>${entry.world}</aqua> <white>${entry.x}, ${entry.y}, ${entry.z}</white> <yellow>(x${entry.count})</yellow> $tpLabel</gray>"
            )
                .hoverEvent(HoverEvent.showText(TextFormatter.format("<yellow>/tppos ${entry.x} ${entry.y} ${entry.z} ${entry.world}</yellow>")))
                .clickEvent(ClickEvent.runCommand("/tppos ${entry.x} ${entry.y} ${entry.z} ${entry.world}"))
            viewer.sendMessage(label)
        }
        if (entries.size > limit) {
            viewer.sendMessage(
                context.locale.component("moderation.scan-more", mapOf("count" to (entries.size - limit).toString()))
            )
        }
    }
}
