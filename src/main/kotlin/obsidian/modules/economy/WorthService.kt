package obsidian.modules.economy

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import obsidian.core.ObsidianContext
import obsidian.core.config.YamlConfigFile
import obsidian.core.database.WorthRecord
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages item sell prices (`worth.yml` defaults + DB overrides), enchantment worth,
 * recipe cost propagation (`/generateworth`), and `/worth` / `/sell`.
 */
class WorthService(
    private val context: ObsidianContext,
    private val economyService: EconomyService,
) {

    private val worthFile = YamlConfigFile(context.plugin, "worth.yml")
    private val prices = ConcurrentHashMap<Material, WorthRecord>()
    private val enchantPrices = ConcurrentHashMap<String, Double>()

    init {
        reload()
    }

    fun reload() {
        worthFile.reload()
        prices.clear()
        enchantPrices.clear()
        val useDefaults = context.config.raw.getBoolean("worth.use-defaults", true)
        if (useDefaults) {
            val sec = worthFile.yaml.getConfigurationSection("materials")
            sec?.getKeys(false)?.forEach { key ->
                val mat = Material.matchMaterial(key) ?: return@forEach
                val price = sec.getDouble(key, 0.0)
                if (price > 0.0) {
                    prices[mat] = WorthRecord(mat.name, price)
                }
            }
            worthFile.yaml.getConfigurationSection("enchantments")?.let { eSec ->
                for (key in eSec.getKeys(false)) {
                    val price = eSec.getDouble(key, 0.0)
                    if (price > 0.0) enchantPrices[key.lowercase()] = price
                }
            }
        }
        val dbRecords = runBlocking { context.economyRepository.findAllWorth() }
        for (rec in dbRecords) {
            val mat = Material.matchMaterial(rec.material) ?: continue
            if (rec.sellPrice <= 0.0) {
                prices.remove(mat)
            } else {
                prices[mat] = rec
            }
        }
    }

    fun getSellPrice(material: Material): Double? = prices[material]?.sellPrice

    fun getItemSellPrice(item: ItemStack): Double? {
        val base = getSellPrice(item.type) ?: return null
        val enchMap = item.enchantments.entries.associate { (ench, level) -> ench.key.value().lowercase() to level }
        return calculateItemSellPrice(base, enchMap, enchantPrices)
    }

    fun getEnchantWorth(enchantKey: String): Double? = enchantPrices[enchantKey.lowercase()]

    fun setEnchantWorth(enchantKey: String, price: Double) {
        val clean = enchantKey.lowercase()
        val rounded = EconomyService.roundMoney(price)
        if (rounded <= 0.0) {
            enchantPrices.remove(clean)
            worthFile.yaml.set("enchantments.$clean", null)
        } else {
            enchantPrices[clean] = rounded
            worthFile.yaml.set("enchantments.$clean", rounded)
        }
        worthFile.save()
    }

    fun getPricedMaterials(): List<Pair<Material, Double>> =
        prices.entries.map { it.key to it.value.sellPrice }.sortedBy { it.first.name }

    fun getUnpricedMaterials(): List<Material> =
        Material.entries.filter { it.isItem && !it.isAir && !prices.containsKey(it) }.sortedBy { it.name }

    fun generateWorthFromRecipes(): Int {
        var added = 0
        val computed = HashMap<Material, Double>()
        prices.forEach { (mat, rec) -> computed[mat] = rec.sellPrice }

        val recipes = Bukkit.recipeIterator().asSequence().toList()
        repeat(6) {
            var changed = false
            for (recipe in recipes) {
                val result = recipe.result
                val outMat = result.type
                if (outMat.isAir || result.amount <= 0 || computed.containsKey(outMat)) continue
                val ingChoices: List<RecipeChoice?> = when (recipe) {
                    is ShapedRecipe -> recipe.shape.flatMap { row ->
                        row.map { ch -> recipe.choiceMap[ch] }
                    }

                    is ShapelessRecipe -> recipe.choiceList
                    is CookingRecipe<*> -> listOf(recipe.inputChoice)
                    else -> emptyList()
                }
                if (ingChoices.isEmpty()) continue
                var sum = 0.0
                var valid = true
                for (choice in ingChoices) {
                    if (choice == null) continue
                    val matPrice = when (choice) {
                        is RecipeChoice.MaterialChoice -> choice.choices.mapNotNull { computed[it] }.minOrNull()
                        is RecipeChoice.ExactChoice -> choice.choices.mapNotNull { computed[it.type] }.minOrNull()
                        else -> null
                    }
                    if (matPrice == null) {
                        valid = false
                        break
                    }
                    sum += matPrice
                }
                if (valid && sum > 0.0) {
                    val unit = EconomyService.roundMoney((sum * 0.95) / result.amount)
                    if (unit > 0.0) {
                        computed[outMat] = unit
                        setSellPrice(outMat, unit, saveYaml = false)
                        worthFile.yaml.set("materials.${outMat.name}", unit)
                        added++
                        changed = true
                    }
                }
            }
            if (!changed) return@repeat
        }
        if (added > 0) worthFile.save()
        return added
    }

    fun setSellPrice(material: Material, price: Double, saveYaml: Boolean = true) {
        val rounded = EconomyService.roundMoney(price)
        if (rounded <= 0.0) {
            prices.remove(material)
            if (saveYaml) {
                worthFile.yaml.set("materials.${material.name}", null)
                worthFile.save()
            }
            context.scheduler.asyncScope.launch {
                context.economyRepository.deleteWorth(material.name)
            }
            return
        }
        val record = WorthRecord(material.name, rounded, null)
        prices[material] = record
        if (saveYaml) {
            worthFile.yaml.set("materials.${material.name}", rounded)
            worthFile.save()
        }
        context.scheduler.asyncScope.launch {
            context.economyRepository.upsertWorth(record)
        }
    }

    fun sellHand(player: Player): SellResult {
        val item = player.inventory.itemInMainHand
        if (item.type.isAir) return SellResult(0, 0.0)
        val unitPrice = getItemSellPrice(item) ?: return SellResult(0, 0.0)
        val count = item.amount
        val total = EconomyService.roundMoney(unitPrice * count)
        player.inventory.setItemInMainHand(null)
        economyService.deposit(player.uniqueId, total, player.name)
        return SellResult(count, total)
    }

    fun sellAll(player: Player): SellResult {
        var totalCount = 0
        var totalEarned = 0.0
        val contents = player.inventory.storageContents
        for (i in contents.indices) {
            val item: ItemStack = contents[i] ?: continue
            if (item.type.isAir) continue
            val unitPrice = getItemSellPrice(item) ?: continue
            totalCount += item.amount
            totalEarned += unitPrice * item.amount
            contents[i] = null
        }
        if (totalCount == 0) return SellResult(0, 0.0)
        player.inventory.storageContents = contents
        val rounded = EconomyService.roundMoney(totalEarned)
        economyService.deposit(player.uniqueId, rounded, player.name)
        return SellResult(totalCount, rounded)
    }

    data class SellResult(val itemCount: Int, val totalEarned: Double)

    companion object {
        fun calculateItemSellPrice(
            basePrice: Double,
            enchantments: Map<String, Int>,
            enchantPrices: Map<String, Double>,
        ): Double {
            var total = basePrice
            for ((key, level) in enchantments) {
                val perLevel = enchantPrices[key.lowercase()] ?: 0.0
                if (level > 0 && perLevel > 0.0) {
                    total += perLevel * level
                }
            }
            return EconomyService.roundMoney(total)
        }
    }
}
