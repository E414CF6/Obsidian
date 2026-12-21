package obsidian.modules.moderation

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.ShulkerBox
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.EntityType
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.EnchantmentStorageMeta

/**
 * Multi-criteria item search specification used by [ScanService] and `/scan`.
 */
data class ItemSearchCriteria(
    val material: Material? = null,
    val minAmount: Int = 1,
    val nameContains: String? = null,
    val loreContains: String? = null,
    val customModelData: Int? = null,
    val enchantmentKey: String? = null,
    val minEnchantLevel: Int = 1,
    val illegalStackOnly: Boolean = false,
    val includeShulkerContents: Boolean = true,
) {
    /**
     * Counts matching items inside [item], optionally descending into shulker box contents.
     */
    fun countMatches(item: ItemStack?): Int {
        if (item == null || item.type.isAir) return 0
        var matched = if (matchesSingle(item)) item.amount else 0
        if (includeShulkerContents) {
            val meta = item.itemMeta as? BlockStateMeta
            val shulker = meta?.blockState as? ShulkerBox
            if (shulker != null) {
                for (inner in shulker.inventory.contents) {
                    if (inner != null && !inner.type.isAir && matchesSingle(inner)) {
                        matched += inner.amount
                    }
                }
            }
        }
        return matched
    }

    internal fun matchesSingle(item: ItemStack): Boolean {
        if (material != null && item.type != material) return false
        if (illegalStackOnly && item.amount <= item.type.maxStackSize) return false

        val meta = item.itemMeta
        if (!nameContains.isNullOrBlank()) {
            val plainName = meta?.displayName()?.let { PlainTextComponentSerializer.plainText().serialize(it) }
                ?: item.type.name
            if (!plainName.contains(nameContains, ignoreCase = true)) return false
        }
        if (!loreContains.isNullOrBlank()) {
            val loreLines = meta?.lore()?.map { PlainTextComponentSerializer.plainText().serialize(it) }.orEmpty()
            if (loreLines.none { it.contains(loreContains, ignoreCase = true) }) return false
        }
        if (customModelData != null) {
            if (meta == null || !meta.hasCustomModelData() || meta.customModelData != customModelData) {
                return false
            }
        }
        if (!enchantmentKey.isNullOrBlank()) {
            val level = resolveEnchantLevel(item, enchantmentKey)
            if (level < minEnchantLevel) return false
        }
        return true
    }

    companion object {
        fun resolveEnchantLevel(item: ItemStack, rawKey: String): Int {
            val target = rawKey.lowercase().removePrefix("minecraft:")
            var best = 0
            for ((ench, lvl) in item.enchantments) {
                if (matchesEnchantment(ench, target)) best = maxOf(best, lvl)
            }
            val bookMeta = item.itemMeta as? EnchantmentStorageMeta
            if (bookMeta != null) {
                for ((ench, lvl) in bookMeta.storedEnchants) {
                    if (matchesEnchantment(ench, target)) best = maxOf(best, lvl)
                }
            }
            return best
        }

        private fun matchesEnchantment(ench: Enchantment, target: String): Boolean {
            val key: NamespacedKey = ench.key
            return key.key.equals(target, ignoreCase = true) || key.toString().equals(target, ignoreCase = true)
        }

        /**
         * Pure metadata matcher usable in unit tests without live Bukkit ItemStack construction.
         */
        fun matchesTextMetadata(
            displayName: String?,
            lore: List<String>,
            stackAmount: Int,
            maxStackSize: Int,
            enchantLevels: Map<String, Int>,
            customModelData: Int?,
            criteria: ItemSearchCriteria,
        ): Boolean {
            if (criteria.illegalStackOnly && stackAmount <= maxStackSize) return false
            if (!criteria.nameContains.isNullOrBlank()) {
                if (displayName == null || !displayName.contains(criteria.nameContains, ignoreCase = true)) {
                    return false
                }
            }
            if (!criteria.loreContains.isNullOrBlank()) {
                if (lore.none { it.contains(criteria.loreContains, ignoreCase = true) }) {
                    return false
                }
            }
            if (criteria.customModelData != null && customModelData != criteria.customModelData) {
                return false
            }
            if (!criteria.enchantmentKey.isNullOrBlank()) {
                val target = criteria.enchantmentKey.lowercase().removePrefix("minecraft:")
                val level = enchantLevels.entries.firstOrNull {
                    it.key.lowercase().removePrefix("minecraft:") == target
                }?.value ?: 0
                if (level < criteria.minEnchantLevel) return false
            }
            return true
        }
    }
}

/**
 * Entity density search specification across loaded chunks.
 */
data class EntitySearchCriteria(
    val entityType: EntityType? = null,
    val customNameContains: String? = null,
    val minPerChunk: Int = 1,
)

data class EntityChunkMatch(
    val world: String,
    val chunkX: Int,
    val chunkZ: Int,
    val centerX: Int,
    val centerY: Int,
    val centerZ: Int,
    val count: Int,
)
