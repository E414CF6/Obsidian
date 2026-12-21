package obsidian.modules.chat

import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Projectile
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent.DamageCause
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.inventory.ItemStack
import kotlin.random.Random

/**
 * Customizes player death broadcasts using single or randomized multi-variant MiniMessage templates
 * from `config.yml`, with rich damage cause coverage, mob killers, and hoverable killer weapons.
 */
class DeathMessageService(private val context: ObsidianContext) : Listener {

    var enabled: Boolean = true
        private set

    private val templates = LinkedHashMap<String, List<String>>()

    init {
        reload()
    }

    fun reload() {
        val raw = context.config.raw
        enabled = raw.getBoolean("death-messages.enabled", true)
        templates.clear()

        loadCategory(
            "pvp",
            listOf("<red>☠ <white>{victim}</white> was slain by <white>{killer}</white> using <aqua>{weapon}</aqua>.</red>"),
        )
        loadCategory(
            "mob",
            listOf("<red>☠ <white>{victim}</white> was slain by <gold>{killer}</gold>.</red>"),
        )
        loadCategory(
            "projectile",
            listOf("<gold>☠ <white>{victim}</white> was shot by <white>{killer}</white>.</gold>"),
        )
        loadCategory(
            "explosion",
            listOf("<red>☠ <white>{victim}</white> blew up.</red>"),
        )
        loadCategory(
            "void",
            listOf("<dark_purple>☠ <white>{victim}</white> fell out of the world.</dark_purple>"),
        )
        loadCategory(
            "magic",
            listOf("<light_purple>☠ <white>{victim}</white> was killed by magic.</light_purple>"),
        )
        loadCategory(
            "wither",
            listOf("<dark_gray>☠ <white>{victim}</white> withered away.</dark_gray>"),
        )
        loadCategory(
            "anvil",
            listOf("<gray>☠ <white>{victim}</white> was squashed by a falling anvil.</gray>"),
        )
        loadCategory(
            "cactus",
            listOf("<green>☠ <white>{victim}</white> was pricked to death.</green>"),
        )
        loadCategory(
            "suffocation",
            listOf("<gray>☠ <white>{victim}</white> suffocated in a wall.</gray>"),
        )
        loadCategory(
            "starvation",
            listOf("<gold>☠ <white>{victim}</white> starved to death.</gold>"),
        )
        loadCategory(
            "fall",
            listOf("<yellow>☠ <white>{victim}</white> fell from a high place.</yellow>"),
        )
        loadCategory(
            "lava",
            listOf("<gold>☠ <white>{victim}</white> tried to swim in lava.</gold>"),
        )
        loadCategory(
            "drown",
            listOf("<blue>☠ <white>{victim}</white> forgot to breathe underwater.</blue>"),
        )
        loadCategory(
            "generic",
            listOf("<gray>☠ <white>{victim}</white> died.</gray>"),
        )
    }

    private fun loadCategory(key: String, defaults: List<String>) {
        val raw = context.config.raw
        val path = "death-messages.$key"
        val list = raw.getStringList(path).filter { it.isNotBlank() }
        templates[key] = when {
            list.isNotEmpty() -> list
            raw.isString(path) -> listOfNotNull(raw.getString(path)?.takeIf { it.isNotBlank() }).ifEmpty { defaults }
            else -> defaults
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDeath(event: PlayerDeathEvent) {
        if (!enabled) return
        val victim = event.player
        val killer = victim.killer
        val lastDamage = victim.lastDamageCause
        val cause = lastDamage?.cause

        val component = if (killer != null) {
            val weaponItem: ItemStack? = killer.inventory.itemInMainHand.takeUnless { it.type.isAir }
            val weaponName = weaponItem?.type?.name?.lowercase()?.replace('_', ' ') ?: "Fist"
            val tpl = pickTemplate("pvp")
            val base = TextFormatter.format(
                tpl,
                mapOf("victim" to victim.name, "killer" to killer.name, "weapon" to weaponName),
            )
            if (weaponItem != null) {
                base.hoverEvent(weaponItem.asHoverEvent())
            } else {
                base
            }
        } else {
            val damager = (lastDamage as? EntityDamageByEntityEvent)?.damager
            val (category, killerName) = resolveCategoryAndKiller(cause, damager)
            val tpl = pickTemplate(category)
            TextFormatter.format(
                tpl,
                mapOf("victim" to victim.name, "killer" to (killerName ?: "Unknown")),
            )
        }
        event.deathMessage(component)
    }

    private fun resolveCategoryAndKiller(cause: DamageCause?, damager: Entity?): Pair<String, String?> {
        if (damager is Projectile) {
            val shooterName = (damager.shooter as? LivingEntity)?.let { living ->
                living.name
            } ?: damager.type.name.lowercase().replace('_', ' ')
            return "projectile" to shooterName
        }
        val causeKey = mapCauseToCategory(cause)
        val killerName = damager?.let { it.name.ifBlank { it.type.name.lowercase().replace('_', ' ') } }
        return if (damager != null && causeKey == "generic") {
            "mob" to killerName
        } else {
            causeKey to killerName
        }
    }

    private fun pickTemplate(category: String): String {
        val options = templates[category] ?: templates["generic"] ?: return "<gray>☠ {victim} died.</gray>"
        return if (options.size == 1) options[0] else options[Random.nextInt(options.size)]
    }

    companion object {
        fun mapCauseToCategory(cause: DamageCause?): String = when (cause) {
            DamageCause.FALL -> "fall"
            DamageCause.LAVA, DamageCause.FIRE, DamageCause.FIRE_TICK, DamageCause.HOT_FLOOR -> "lava"
            DamageCause.DROWNING -> "drown"
            DamageCause.VOID -> "void"
            DamageCause.ENTITY_EXPLOSION, DamageCause.BLOCK_EXPLOSION -> "explosion"
            DamageCause.PROJECTILE -> "projectile"
            DamageCause.MAGIC, DamageCause.DRAGON_BREATH -> "magic"
            DamageCause.WITHER -> "wither"
            DamageCause.FALLING_BLOCK -> "anvil"
            DamageCause.CONTACT -> "cactus"
            DamageCause.SUFFOCATION -> "suffocation"
            DamageCause.STARVATION -> "starvation"
            else -> "generic"
        }
    }
}
