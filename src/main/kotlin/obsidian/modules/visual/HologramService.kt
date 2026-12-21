package obsidian.modules.visual

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.text.Component
import obsidian.core.ObsidianContext
import obsidian.core.command.SpecializedCommandExecutor
import obsidian.core.config.YamlConfigFile
import obsidian.core.database.StoredLocation
import obsidian.core.text.TextFormatter
import obsidian.integration.PlaceholderService
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.*
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.util.Transformation
import org.joml.AxisAngle4f
import org.joml.Vector3f
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class HologramDefinition(
    val id: String,
    var location: StoredLocation,
    val lines: MutableList<String>,
    val pages: MutableList<MutableList<String>> = mutableListOf(),
    var billboard: Display.Billboard = Display.Billboard.CENTER,
    var lineWidth: Int = 240,
    var seeThrough: Boolean = false,
    var shadowed: Boolean = true,
    var backgroundArgb: Int? = 0x55000000,
    var alignment: TextDisplay.TextAlignment = TextDisplay.TextAlignment.CENTER,
    var scale: Float = 1.0f,
    var viewRange: Float = 1.0f,
    var permission: String? = null,
    val animations: MutableList<List<String>> = mutableListOf(),
    val clickCommands: MutableList<String> = mutableListOf(),
)

/**
 * Manages Paper native [TextDisplay]-backed holograms (`holograms.yml`) with live placeholder refresh,
 * persisted multi-page text, optional [ItemDisplay] icon lines, frame animations, viewer permissions,
 * [Interaction] click actions, and duplicate-safe chunk cleanup.
 */
class HologramService(private val context: ObsidianContext) : Listener {

    private val hologramsFile = YamlConfigFile(context.plugin, "holograms.yml")
    private val hologramKey = NamespacedKey(context.plugin, "hologram_id")
    private val hologramRoleKey = NamespacedKey(context.plugin, "hologram_role")
    private val definitions = LinkedHashMap<String, HologramDefinition>()
    private val spawnedEntityIds = ConcurrentHashMap<String, UUID>()
    private val spawnedAuxIds = ConcurrentHashMap<String, MutableList<UUID>>()
    private val currentPages = ConcurrentHashMap<String, Int>()
    private val animTicks = AtomicInteger(0)
    private var refreshTask: ScheduledTask? = null

    init {
        reload()
    }

    fun reload() {
        despawnAll()
        hologramsFile.reload()
        definitions.clear()

        val sec = hologramsFile.yaml.getConfigurationSection("holograms")
        sec?.getKeys(false)?.forEach { key ->
            val node = sec.getConfigurationSection(key) ?: return@forEach
            val loc = StoredLocation.deserialize(node.getString("location")) ?: return@forEach
            val lines = node.getStringList("lines").toMutableList()
            val billboard = runCatching {
                Display.Billboard.valueOf((node.getString("billboard") ?: "CENTER").uppercase())
            }.getOrDefault(Display.Billboard.CENTER)
            val alignment = runCatching {
                TextDisplay.TextAlignment.valueOf((node.getString("alignment") ?: "CENTER").uppercase())
            }.getOrDefault(TextDisplay.TextAlignment.CENTER)
            val bg = if (node.contains("background-argb")) node.getInt("background-argb") else 0x55000000
            val extraPages = mutableListOf<MutableList<String>>()
            node.getConfigurationSection("pages")?.let { pSec ->
                for (pKey in pSec.getKeys(false).sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }) {
                    val pLines = pSec.getStringList(pKey)
                    if (pLines.isNotEmpty()) extraPages.add(pLines.toMutableList())
                }
            }
            val animations = mutableListOf<List<String>>()
            val rawAnims = node.getList("animations")
            rawAnims?.forEach { entry ->
                val frame = (entry as? List<*>)?.map { it.toString() }?.takeIf { it.isNotEmpty() }
                if (frame != null) animations.add(frame)
            }
            definitions[key.lowercase()] = HologramDefinition(
                id = key,
                location = loc,
                lines = lines,
                pages = extraPages,
                billboard = billboard,
                lineWidth = node.getInt("line-width", 240).coerceIn(40, 1024),
                seeThrough = node.getBoolean("see-through", false),
                shadowed = node.getBoolean("shadowed", true),
                backgroundArgb = bg,
                alignment = alignment,
                scale = node.getDouble("scale", 1.0).toFloat().coerceIn(0.1f, 8.0f),
                viewRange = node.getDouble("view-range", 1.0).toFloat().coerceIn(0.1f, 10.0f),
                permission = node.getString("permission")?.takeIf { it.isNotBlank() },
                animations = animations,
                clickCommands = node.getStringList("click-commands").toMutableList(),
            )
        }

        spawnAll()
        startRefreshTimer()
    }

    fun startRefreshTimer() {
        refreshTask?.cancel()
        val interval = context.config.raw.getLong("visual.hologram-refresh-seconds", 5L).coerceAtLeast(1L)
        refreshTask = context.scheduler.runGlobalTimer(interval, interval) {
            animTicks.incrementAndGet()
            refreshAllDisplays()
        }
    }

    fun shutdown() {
        refreshTask?.cancel()
        refreshTask = null
        despawnAll()
    }

    fun getAllHolograms(): List<HologramDefinition> = definitions.values.toList()

    fun getHologram(id: String): HologramDefinition? = definitions[id.lowercase()]

    fun createHologram(id: String, location: StoredLocation, initialLines: List<String>): HologramDefinition {
        despawnSingle(id.lowercase())
        val def = HologramDefinition(
            id = id,
            location = location,
            lines = initialLines.toMutableList(),
        )
        definitions[id.lowercase()] = def
        saveDefinition(def)
        spawnSingle(def)
        return def
    }

    fun deleteHologram(id: String): Boolean {
        val key = id.lowercase()
        val removed = definitions.remove(key) ?: return false
        currentPages.remove(key)
        despawnSingle(key)
        hologramsFile.yaml.set("holograms.${removed.id}", null)
        hologramsFile.save()
        return true
    }

    fun moveHologram(def: HologramDefinition, newLoc: StoredLocation) {
        def.location = newLoc
        saveDefinition(def)
        despawnSingle(def.id.lowercase())
        spawnSingle(def)
    }

    fun saveAndRefresh(def: HologramDefinition) {
        saveDefinition(def)
        updateDisplayText(def)
    }

    private fun saveDefinition(def: HologramDefinition) {
        val base = "holograms.${def.id}"
        hologramsFile.yaml.set("$base.location", def.location.serialize())
        hologramsFile.yaml.set("$base.lines", def.lines)
        hologramsFile.yaml.set("$base.billboard", def.billboard.name)
        hologramsFile.yaml.set("$base.line-width", def.lineWidth)
        hologramsFile.yaml.set("$base.see-through", def.seeThrough)
        hologramsFile.yaml.set("$base.shadowed", def.shadowed)
        hologramsFile.yaml.set("$base.background-argb", def.backgroundArgb)
        hologramsFile.yaml.set("$base.alignment", def.alignment.name)
        hologramsFile.yaml.set("$base.scale", def.scale.toDouble())
        hologramsFile.yaml.set("$base.view-range", def.viewRange.toDouble())
        hologramsFile.yaml.set("$base.permission", def.permission)
        hologramsFile.yaml.set("$base.click-commands", def.clickCommands.takeIf { it.isNotEmpty() })
        hologramsFile.yaml.set("$base.animations", def.animations.takeIf { it.isNotEmpty() })

        // Persist pages cleanly (fixes previous bug where pages were loaded but never saved).
        hologramsFile.yaml.set("$base.pages", null)
        def.pages.forEachIndexed { idx, pLines ->
            hologramsFile.yaml.set("$base.pages.${idx + 1}", pLines)
        }
        hologramsFile.save()
    }

    private fun spawnAll() {
        definitions.values.forEach { spawnSingle(it) }
    }

    private fun spawnSingle(def: HologramDefinition) {
        val loc = def.location.toBukkitLocation() ?: return
        val world = loc.world ?: return
        if (!world.isChunkLoaded(loc.blockX shr 4, loc.blockZ shr 4)) return

        val key = def.id.lowercase()
        context.scheduler.runAtLocation(loc) {
            cleanupChunkDuplicates(loc.chunk.entities.asList(), def.id)
            val iconMaterial = extractIconMaterial(resolveActiveLines(def))
            val display = world.spawn(loc, TextDisplay::class.java) { td ->
                td.isPersistent = false
                td.billboard = def.billboard
                td.lineWidth = def.lineWidth
                td.isSeeThrough = def.seeThrough
                td.isShadowed = def.shadowed
                td.alignment = def.alignment
                td.viewRange = def.viewRange
                td.transformation = Transformation(
                    Vector3f(0f, 0f, 0f),
                    AxisAngle4f(),
                    Vector3f(def.scale, def.scale, def.scale),
                    AxisAngle4f(),
                )
                def.backgroundArgb?.let { td.backgroundColor = Color.fromARGB(it) }
                td.persistentDataContainer.set(hologramKey, PersistentDataType.STRING, key)
                td.persistentDataContainer.set(hologramRoleKey, PersistentDataType.STRING, "text")
                td.text(renderComponent(def))
            }
            spawnedEntityIds[key] = display.uniqueId
            applyVisibility(def, display)

            val aux = mutableListOf<UUID>()
            if (iconMaterial != null) {
                val iconLoc = loc.clone().add(0.0, 0.55 * def.scale, 0.0)
                val itemDisplay = world.spawn(iconLoc, ItemDisplay::class.java) { id ->
                    id.isPersistent = false
                    id.billboard = def.billboard
                    id.viewRange = def.viewRange
                    id.setItemStack(ItemStack(iconMaterial))
                    id.transformation = Transformation(
                        Vector3f(0f, 0f, 0f),
                        AxisAngle4f(),
                        Vector3f(0.5f * def.scale, 0.5f * def.scale, 0.5f * def.scale),
                        AxisAngle4f(),
                    )
                    id.persistentDataContainer.set(hologramKey, PersistentDataType.STRING, key)
                    id.persistentDataContainer.set(hologramRoleKey, PersistentDataType.STRING, "icon")
                }
                aux.add(itemDisplay.uniqueId)
                applyVisibility(def, itemDisplay)
            }
            if (def.clickCommands.isNotEmpty()) {
                val interaction = world.spawn(loc, Interaction::class.java) { inter ->
                    inter.isPersistent = false
                    inter.interactionWidth = 1.6f * def.scale
                    inter.interactionHeight = 1.2f * def.scale
                    inter.persistentDataContainer.set(hologramKey, PersistentDataType.STRING, key)
                    inter.persistentDataContainer.set(hologramRoleKey, PersistentDataType.STRING, "interaction")
                }
                aux.add(interaction.uniqueId)
            }
            if (aux.isNotEmpty()) {
                spawnedAuxIds[key] = aux
            } else {
                spawnedAuxIds.remove(key)
            }
        }
    }

    private fun applyVisibility(def: HologramDefinition, entity: Entity) {
        val perm = def.permission ?: return
        for (viewer in Bukkit.getOnlinePlayers()) {
            val allowed = viewer.hasPermission(perm) || viewer.hasPermission("obsidian.admin")
            context.scheduler.runForEntity(viewer) {
                if (!viewer.isOnline || !entity.isValid) return@runForEntity
                if (allowed) {
                    viewer.showEntity(context.plugin, entity)
                } else {
                    viewer.hideEntity(context.plugin, entity)
                }
            }
        }
    }

    private fun despawnSingle(key: String) {
        spawnedEntityIds.remove(key)?.let { entityId ->
            val entity = Bukkit.getEntity(entityId) ?: return@let
            context.scheduler.runForEntity(entity) { entity.remove() }
        }
        spawnedAuxIds.remove(key)?.forEach { auxId ->
            val entity = Bukkit.getEntity(auxId) ?: return@forEach
            context.scheduler.runForEntity(entity) { entity.remove() }
        }
    }

    private fun despawnAll() {
        for (entityId in spawnedEntityIds.values) {
            val entity = Bukkit.getEntity(entityId) ?: continue
            context.scheduler.runForEntity(entity) { entity.remove() }
        }
        spawnedEntityIds.clear()
        for (list in spawnedAuxIds.values) {
            for (auxId in list) {
                val entity = Bukkit.getEntity(auxId) ?: continue
                context.scheduler.runForEntity(entity) { entity.remove() }
            }
        }
        spawnedAuxIds.clear()
    }

    private fun refreshAllDisplays() {
        for ((key, def) in definitions) {
            val entityId = spawnedEntityIds[key]
            val entity = entityId?.let { Bukkit.getEntity(it) as? TextDisplay }
            if (entity == null || !entity.isValid) {
                spawnSingle(def)
                continue
            }
            val component = renderComponent(def)
            context.scheduler.runForEntity(entity) {
                entity.text(component)
            }
        }
    }

    private fun updateDisplayText(def: HologramDefinition) {
        val entityId = spawnedEntityIds[def.id.lowercase()] ?: run {
            spawnSingle(def)
            return
        }
        val entity = Bukkit.getEntity(entityId) as? TextDisplay ?: run {
            spawnSingle(def)
            return
        }
        val component = renderComponent(def)
        context.scheduler.runForEntity(entity) {
            entity.text(component)
        }
    }

    fun getPageCount(def: HologramDefinition): Int = 1 + def.pages.size

    fun getCurrentPage(id: String): Int = currentPages[id.lowercase()] ?: 1

    fun setPage(id: String, requested: Int): Int? {
        val def = getHologram(id) ?: return null
        val total = getPageCount(def)
        val clamped = requested.coerceIn(1, total)
        currentPages[def.id.lowercase()] = clamped
        updateDisplayText(def)
        return clamped
    }

    fun stepPage(id: String, delta: Int): Int? {
        val def = getHologram(id) ?: return null
        val total = getPageCount(def)
        val cur = getCurrentPage(def.id)
        val next = (((cur - 1 + delta) % total) + total) % total + 1
        currentPages[def.id.lowercase()] = next
        updateDisplayText(def)
        return next
    }

    private fun resolveActiveLines(def: HologramDefinition): List<String> {
        val pageIdx = getCurrentPage(def.id)
        if (pageIdx <= 1 && def.animations.isNotEmpty()) {
            return def.animations[animTicks.get() % def.animations.size]
        }
        return if (pageIdx <= 1 || pageIdx - 2 !in def.pages.indices) {
            def.lines
        } else {
            def.pages[pageIdx - 2]
        }
    }

    internal fun renderComponent(def: HologramDefinition): Component {
        val ph = context.getService<PlaceholderService>()
        val activeLines = resolveActiveLines(def).filterNot { isIconDirective(it) }
        val renderedLines = activeLines.map { line ->
            val withPlaceholders = ph?.applyPlaceholders(null, line) ?: line
            TextFormatter.format(withPlaceholders)
        }
        var combined: Component = Component.empty()
        renderedLines.forEachIndexed { idx, lineComp ->
            if (idx > 0) combined = combined.append(Component.newline())
            combined = combined.append(lineComp)
        }
        return combined
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onInteractEntity(event: PlayerInteractEntityEvent) {
        val entity = event.rightClicked
        if (entity !is Interaction) return
        val id = entity.persistentDataContainer.get(hologramKey, PersistentDataType.STRING) ?: return
        val def = definitions[id] ?: return
        if (def.clickCommands.isEmpty()) return
        val perm = def.permission
        if (!perm.isNullOrBlank() && !event.player.hasPermission(perm) && !event.player.hasPermission("obsidian.admin")) {
            return
        }
        event.isCancelled = true
        SpecializedCommandExecutor.executeAll(
            context,
            def.clickCommands,
            event.player,
            mapOf("hologram" to def.id),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val viewer = event.player
        context.scheduler.runForEntityDelayed(viewer, 20L) {
            if (!viewer.isOnline) return@runForEntityDelayed
            for ((key, def) in definitions) {
                val perm = def.permission ?: continue
                if (viewer.hasPermission(perm) || viewer.hasPermission("obsidian.admin")) continue
                spawnedEntityIds[key]?.let { id ->
                    Bukkit.getEntity(id)?.let { viewer.hideEntity(context.plugin, it) }
                }
                spawnedAuxIds[key]?.forEach { auxId ->
                    Bukkit.getEntity(auxId)?.let { viewer.hideEntity(context.plugin, it) }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: ChunkLoadEvent) {
        if (definitions.isEmpty()) return
        val chunk = event.chunk
        val entities = chunk.entities
        for (entity in entities) {
            val id = entity.persistentDataContainer.get(hologramKey, PersistentDataType.STRING) ?: continue
            val trackedMain = spawnedEntityIds[id]
            val trackedAux = spawnedAuxIds[id]
            val isTracked = (trackedMain != null && trackedMain == entity.uniqueId) ||
                    (trackedAux != null && entity.uniqueId in trackedAux)
            if (!isTracked || !definitions.containsKey(id)) {
                entity.remove()
            }
        }
        for (def in definitions.values) {
            val loc = def.location
            if (!loc.world.equals(chunk.world.name, ignoreCase = true)) continue
            val cx = kotlin.math.floor(loc.x).toInt() shr 4
            val cz = kotlin.math.floor(loc.z).toInt() shr 4
            if (cx == chunk.x && cz == chunk.z) {
                val existing = spawnedEntityIds[def.id.lowercase()]?.let { Bukkit.getEntity(it) }
                if (existing == null || !existing.isValid) {
                    spawnSingle(def)
                }
            }
        }
    }

    private fun cleanupChunkDuplicates(entities: List<Entity>, id: String) {
        val key = id.lowercase()
        for (entity in entities) {
            val tag = entity.persistentDataContainer.get(hologramKey, PersistentDataType.STRING) ?: continue
            if (tag == key) entity.remove()
        }
    }

    companion object {
        internal fun isIconDirective(line: String): Boolean {
            val trimmed = line.trim().lowercase()
            return trimmed.startsWith("item:") || trimmed.startsWith("icon:")
        }

        internal fun extractIconMaterialName(lines: List<String>): String? {
            for (line in lines) {
                val trimmed = line.trim()
                val raw = when {
                    trimmed.startsWith("item:", ignoreCase = true) -> trimmed.substring(5).trim()
                    trimmed.startsWith("icon:", ignoreCase = true) -> trimmed.substring(5).trim()
                    else -> null
                } ?: continue
                if (raw.isNotEmpty() && !raw.equals("AIR", ignoreCase = true)) {
                    return raw.uppercase()
                }
            }
            return null
        }

        internal fun extractIconMaterial(lines: List<String>): Material? {
            val raw = extractIconMaterialName(lines) ?: return null
            val mat = Material.matchMaterial(raw)
            return if (mat != null && !mat.isAir) mat else null
        }
    }
}
