package obsidian.modules.utility

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import kotlinx.coroutines.launch
import net.kyori.adventure.bossbar.BossBar
import obsidian.core.ObsidianContext
import obsidian.core.database.TimedEffectRecord
import obsidian.core.text.TextFormatter
import obsidian.core.ui.ActionBarPriority
import obsidian.core.user.PlayerOption
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.entity.*
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityResurrectEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerToggleSneakEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.persistence.PersistentDataType
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/**
 * Provides flight, combat, and personal QoL systems:
 * - Temporary flight (`/tfly`) and temporary god mode (`/tgod`)
 * - Flight charge (`/flightcharge`, `/flyc`, `/autorecharge`)
 * - BossBar entity HP indicator (`HpBar`)
 * - Elytra glide boost
 * - Totem of Undying cooldown
 * - Per-player `/options` GUI backed by PDC
 */
class FlightAndCombatService(private val context: ObsidianContext) : Listener {

    companion object {
        private const val UNTIL_RELOG = -1L
        private const val TOTEM_COOLDOWN_MS = 30_000L
        private const val ELYTRA_BOOST_COOLDOWN_MS = 2_000L
    }

    private val chargeKey = NamespacedKey(context.plugin, "obsidian_flight_charge")
    private val autoRechargeKey = NamespacedKey(context.plugin, "obsidian_auto_recharge")
    private val hpBarOptKey = NamespacedKey(context.plugin, "obsidian_opt_hpbar")
    private val elytraOptKey = NamespacedKey(context.plugin, "obsidian_opt_elytra")
    private val chatBubbleOptKey = NamespacedKey(context.plugin, "obsidian_opt_chatbubble")

    // Value: epoch millis when it expires, or UNTIL_RELOG (-1L)
    private val tempFlyExpiry = ConcurrentHashMap<UUID, Long>()
    private val tempGodExpiry = ConcurrentHashMap<UUID, Long>()
    private val freeFallGraceUntil = ConcurrentHashMap<UUID, Long>()
    private val flightChargeActive = ConcurrentHashMap.newKeySet<UUID>()

    private data class ActiveHpBar(val bar: BossBar, @Volatile var hideAtMillis: Long)

    private val activeHpBars = ConcurrentHashMap<UUID, ActiveHpBar>()
    private val totemCooldowns = ConcurrentHashMap<UUID, Long>()
    private val elytraCooldowns = ConcurrentHashMap<UUID, Long>()

    private var tickTask: ScheduledTask? = null

    fun start() {
        tickTask = context.scheduler.runAsyncTimer(1L, 1L) { tickEverySecond() }
    }

    fun stop() {
        tickTask?.cancel()
        tickTask = null
        for ((uuid, active) in activeHpBars) {
            Bukkit.getPlayer(uuid)?.hideBossBar(active.bar)
        }
        activeHpBars.clear()
        tempFlyExpiry.clear()
        tempGodExpiry.clear()
        flightChargeActive.clear()
        totemCooldowns.clear()
        elytraCooldowns.clear()
    }

    fun isTempGodActive(uuid: UUID): Boolean {
        val exp = tempGodExpiry[uuid] ?: return false
        return exp == UNTIL_RELOG || exp > System.currentTimeMillis()
    }

    fun setTempFly(target: Player, durationMillis: Long?) {
        val barId = "tfly_${target.uniqueId}"
        when {
            durationMillis == null -> {
                tempFlyExpiry.remove(target.uniqueId)
                context.scheduler.asyncScope.launch {
                    runCatching { context.timedEffectRepository.delete(target.uniqueId, "TFLY") }
                }
                context.bossBar.hide(target, barId)
                context.scheduler.runForEntity(target) {
                    if (target.isOnline) {
                        target.isFlying = false
                        target.allowFlight = false
                    }
                }
            }

            durationMillis == 0L -> {
                tempFlyExpiry[target.uniqueId] = UNTIL_RELOG
                context.scheduler.asyncScope.launch {
                    runCatching { context.timedEffectRepository.delete(target.uniqueId, "TFLY") }
                }
                context.bossBar.showStatic(
                    player = target,
                    id = barId,
                    title = context.locale.component("utility.tfly-bossbar-relog"),
                    color = BossBar.Color.BLUE,
                )
                context.scheduler.runForEntity(target) {
                    if (target.isOnline) target.allowFlight = true
                }
            }

            else -> {
                val expiresAt = System.currentTimeMillis() + durationMillis
                tempFlyExpiry[target.uniqueId] = expiresAt
                context.scheduler.asyncScope.launch {
                    runCatching {
                        context.timedEffectRepository.upsert(TimedEffectRecord(target.uniqueId, "TFLY", expiresAt))
                    }
                }
                context.bossBar.showTimed(
                    player = target,
                    id = barId,
                    title = context.locale.component(
                        "utility.tfly-bossbar",
                        mapOf("time" to context.locale.formatDuration(durationMillis)),
                    ),
                    durationMillis = durationMillis,
                    color = BossBar.Color.BLUE,
                )
                context.scheduler.runForEntity(target) {
                    if (target.isOnline) target.allowFlight = true
                }
            }
        }
    }

    fun getTempFlyRemainingMillis(uuid: UUID): Long? {
        val exp = tempFlyExpiry[uuid] ?: return null
        if (exp == UNTIL_RELOG) return UNTIL_RELOG
        val rem = exp - System.currentTimeMillis()
        return if (rem > 0) rem else null
    }

    fun setTempGod(target: Player, durationMillis: Long?) {
        val barId = "tgod_${target.uniqueId}"
        when {
            durationMillis == null -> {
                tempGodExpiry.remove(target.uniqueId)
                context.scheduler.asyncScope.launch {
                    runCatching { context.timedEffectRepository.delete(target.uniqueId, "TGOD") }
                }
                context.bossBar.hide(target, barId)
            }

            durationMillis == 0L -> {
                tempGodExpiry[target.uniqueId] = UNTIL_RELOG
                context.scheduler.asyncScope.launch {
                    runCatching { context.timedEffectRepository.delete(target.uniqueId, "TGOD") }
                }
                context.bossBar.showStatic(
                    player = target,
                    id = barId,
                    title = context.locale.component("utility.tgod-bossbar-relog"),
                    color = BossBar.Color.YELLOW,
                )
            }

            else -> {
                val expiresAt = System.currentTimeMillis() + durationMillis
                tempGodExpiry[target.uniqueId] = expiresAt
                context.scheduler.asyncScope.launch {
                    runCatching {
                        context.timedEffectRepository.upsert(TimedEffectRecord(target.uniqueId, "TGOD", expiresAt))
                    }
                }
                context.bossBar.showTimed(
                    player = target,
                    id = barId,
                    title = context.locale.component(
                        "utility.tgod-bossbar",
                        mapOf("time" to context.locale.formatDuration(durationMillis)),
                    ),
                    durationMillis = durationMillis,
                    color = BossBar.Color.YELLOW,
                )
            }
        }
    }

    fun getTempGodRemainingMillis(uuid: UUID): Long? {
        val exp = tempGodExpiry[uuid] ?: return null
        if (exp == UNTIL_RELOG) return UNTIL_RELOG
        val rem = exp - System.currentTimeMillis()
        return if (rem > 0) rem else null
    }

    fun getFlightCharge(player: Player): Double {
        return player.persistentDataContainer.get(chargeKey, PersistentDataType.DOUBLE) ?: 0.0
    }

    fun setFlightCharge(player: Player, amount: Double) {
        player.persistentDataContainer.set(chargeKey, PersistentDataType.DOUBLE, amount.coerceAtLeast(0.0))
    }

    fun isAutoRecharge(player: Player): Boolean {
        return context.playerOptions.isEnabled(player, PlayerOption.AUTO_RECHARGE)
    }

    fun setAutoRecharge(player: Player, enabled: Boolean) {
        context.playerOptions.setOption(player, PlayerOption.AUTO_RECHARGE, enabled)
    }

    fun toggleFlightChargeMode(player: Player): Boolean {
        return if (flightChargeActive.remove(player.uniqueId)) {
            context.actionBar.clearState(player.uniqueId, "flightcharge")
            freeFallGraceUntil[player.uniqueId] = System.currentTimeMillis() + 6_000L
            context.scheduler.runForEntity(player) {
                player.isFlying = false
                player.allowFlight = false
            }
            false
        } else {
            if (getFlightCharge(player) <= 0.0) return false
            flightChargeActive.add(player.uniqueId)
            context.scheduler.runForEntity(player) {
                player.allowFlight = true
            }
            true
        }
    }

    fun isFlightChargeMode(uuid: UUID): Boolean = flightChargeActive.contains(uuid)

    fun isHpBarEnabled(player: Player): Boolean {
        return context.playerOptions.isEnabled(player, PlayerOption.HP_BAR)
    }

    fun setHpBarEnabled(player: Player, enabled: Boolean) {
        context.playerOptions.setOption(player, PlayerOption.HP_BAR, enabled)
    }

    fun isElytraBoostEnabled(player: Player): Boolean {
        return context.playerOptions.isEnabled(player, PlayerOption.ELYTRA_BOOST)
    }

    fun setElytraBoostEnabled(player: Player, enabled: Boolean) {
        context.playerOptions.setOption(player, PlayerOption.ELYTRA_BOOST, enabled)
    }

    fun isChatBubbleEnabled(player: Player): Boolean {
        return context.playerOptions.isEnabled(player, PlayerOption.CHAT_BUBBLE)
    }

    fun setChatBubbleEnabled(player: Player, enabled: Boolean) {
        context.playerOptions.setOption(player, PlayerOption.CHAT_BUBBLE, enabled)
    }

    fun openOptionsGui(player: Player) {
        context.playerOptions.openOptionsGui(player)
    }

    private fun tickEverySecond() {
        val now = System.currentTimeMillis()

        // Expire tfly
        for ((uuid, exp) in tempFlyExpiry.entries) {
            if (exp != UNTIL_RELOG && now >= exp) {
                tempFlyExpiry.remove(uuid)
                freeFallGraceUntil[uuid] = now + 6_000L
                context.scheduler.asyncScope.launch {
                    runCatching { context.timedEffectRepository.delete(uuid, "TFLY") }
                }
                val player = Bukkit.getPlayer(uuid) ?: continue
                context.scheduler.runForEntity(player) {
                    if (player.isOnline) {
                        player.isFlying = false
                        player.allowFlight = false
                        context.locale.send(player, "utility.tfly-expired")
                    }
                }
            }
        }

        // Expire tgod
        for ((uuid, exp) in tempGodExpiry.entries) {
            if (exp != UNTIL_RELOG && now >= exp) {
                tempGodExpiry.remove(uuid)
                context.scheduler.asyncScope.launch {
                    runCatching { context.timedEffectRepository.delete(uuid, "TGOD") }
                }
                val player = Bukkit.getPlayer(uuid) ?: continue
                context.scheduler.runForEntity(player) {
                    if (player.isOnline) {
                        context.locale.send(player, "utility.tgod-expired")
                    }
                }
            }
        }

        // Drain flight charge on owning entity thread (Folia-safe PDC & isFlying access)
        for (uuid in flightChargeActive.toList()) {
            val player = Bukkit.getPlayer(uuid)
            if (player == null || !player.isOnline) {
                flightChargeActive.remove(uuid)
                continue
            }
            context.scheduler.runForEntity(player) {
                if (!player.isOnline || !flightChargeActive.contains(uuid)) return@runForEntity
                if (!player.isFlying) {
                    context.actionBar.clearState(uuid, "flightcharge")
                    return@runForEntity
                }
                val current = getFlightCharge(player)
                val next = max(0.0, current - 1.0)
                setFlightCharge(player, next)
                if (next <= 0.0) {
                    flightChargeActive.remove(uuid)
                    context.actionBar.clearState(uuid, "flightcharge")
                    player.isFlying = false
                    player.allowFlight = false
                    context.locale.send(player, "utility.flightcharge-empty")
                } else if (next <= 10.0) {
                    context.actionBar.setLocaleState(
                        player,
                        "flightcharge",
                        ActionBarPriority.FLIGHT_CHARGE,
                        "utility.flightcharge-low",
                        "seconds" to next.toInt(),
                    )
                } else {
                    context.actionBar.setLocaleState(
                        player,
                        "flightcharge",
                        ActionBarPriority.FLIGHT_CHARGE,
                        "utility.flightcharge-actionbar",
                        "seconds" to next.toInt(),
                    )
                }
            }
        }

        // Hide expired HP bars
        for ((uuid, active) in activeHpBars.entries) {
            if (now >= active.hideAtMillis) {
                activeHpBars.remove(uuid)
                val player = Bukkit.getPlayer(uuid) ?: continue
                context.scheduler.runForEntity(player) {
                    if (player.isOnline) player.hideBossBar(active.bar)
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDamageEntity(event: EntityDamageByEntityEvent) {
        val target = event.entity as? LivingEntity ?: return
        val attacker = when (val damager = event.damager) {
            is Player -> damager
            is Projectile -> damager.shooter as? Player
            else -> null
        } ?: return
        if (attacker == target) return
        if (!attacker.hasPermission("obsidian.bossbar.hpbar") && !attacker.hasPermission("obsidian.admin")) return
        if (!isHpBarEnabled(attacker)) return

        val maxHp = target.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
        val remaining = max(0.0, target.health - event.finalDamage)
        val ratio = (remaining / maxHp).toFloat().coerceIn(0.0f, 1.0f)

        val color = when {
            ratio > 0.5f -> BossBar.Color.GREEN
            ratio > 0.25f -> BossBar.Color.YELLOW
            else -> BossBar.Color.RED
        }
        val title = TextFormatter.format(
            "<white>${target.name}</white> <gray>(</gray><red>${"%.1f".format(remaining)}</red><gray>/</gray><green>${
                "%.1f".format(
                    maxHp
                )
            }</green><gray>)</gray>"
        )

        val existing = activeHpBars[attacker.uniqueId]
        if (existing != null) {
            existing.bar.name(title)
            existing.bar.progress(ratio)
            existing.bar.color(color)
            existing.hideAtMillis = System.currentTimeMillis() + 4_000L
        } else {
            val bar = BossBar.bossBar(title, ratio, color, BossBar.Overlay.PROGRESS)
            activeHpBars[attacker.uniqueId] = ActiveHpBar(bar, System.currentTimeMillis() + 4_000L)
            attacker.showBossBar(bar)
        }

        val showDamageNumber = if (target is Player) {
            context.playerOptions.isEnabled(attacker, PlayerOption.PVP_DAMAGE_NUMBERS)
        } else {
            context.playerOptions.isEnabled(attacker, PlayerOption.PVE_DAMAGE_NUMBERS)
        }
        if (showDamageNumber && event.finalDamage > 0.0) {
            spawnDamageNumber(attacker, target, event.finalDamage)
        }
    }

    private fun spawnDamageNumber(viewer: Player, target: LivingEntity, damage: Double) {
        val loc = target.location.clone().add(
            (Math.random() - 0.5) * 0.6,
            target.height * 0.85,
            (Math.random() - 0.5) * 0.6,
        )
        val world = loc.world ?: return
        context.scheduler.runAtLocation(loc) {
            val display = world.spawn(loc, TextDisplay::class.java) { td ->
                td.text(TextFormatter.format("<red>-${"%.1f".format(damage)}❤</red>"))
                td.billboard = Display.Billboard.CENTER
                td.backgroundColor = Color.fromARGB(0, 0, 0, 0)
                td.isShadowed = true
                td.isVisibleByDefault = false
            }
            viewer.showEntity(context.plugin, display)
            context.scheduler.runForEntityDelayed(display, 24L) {
                if (display.isValid) display.remove()
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onFreeFallDamage(event: EntityDamageEvent) {
        if (event.cause != EntityDamageEvent.DamageCause.FALL) return
        val player = event.entity as? Player ?: return
        val grace = freeFallGraceUntil[player.uniqueId] ?: return
        if (System.currentTimeMillis() <= grace) {
            event.isCancelled = true
            freeFallGraceUntil.remove(player.uniqueId)
        } else {
            freeFallGraceUntil.remove(player.uniqueId)
        }
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onElytraSneak(event: PlayerToggleSneakEvent) {
        if (!event.isSneaking) return
        val player = event.player
        if (!player.isGliding) return
        tryElytraBoost(player)
    }

    @EventHandler(priority = EventPriority.NORMAL)
    fun onElytraFeatherClick(event: PlayerInteractEvent) {
        if (event.hand != EquipmentSlot.HAND) return
        if (event.action != Action.RIGHT_CLICK_AIR) return
        val player = event.player
        if (!player.isGliding) return
        if (player.inventory.itemInMainHand.type != Material.FEATHER) return
        tryElytraBoost(player)
    }

    private fun tryElytraBoost(player: Player) {
        if (!player.hasPermission("obsidian.elytra.boost") && !player.hasPermission("obsidian.admin")) return
        if (!isElytraBoostEnabled(player)) return
        val now = System.currentTimeMillis()
        val readyAt = elytraCooldowns[player.uniqueId] ?: 0L
        if (now < readyAt) return
        elytraCooldowns[player.uniqueId] = now + ELYTRA_BOOST_COOLDOWN_MS

        val dir = player.location.direction.normalize().multiply(1.35)
        player.velocity = dir
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onTotemResurrect(event: EntityResurrectEvent) {
        val player = event.entity as? Player ?: return
        if (player.hasPermission("obsidian.totem.bypass") || player.hasPermission("obsidian.admin")) return
        val now = System.currentTimeMillis()
        val readyAt = totemCooldowns[player.uniqueId] ?: 0L
        if (now < readyAt) {
            event.isCancelled = true
            val remSec = ((readyAt - now) / 1000L) + 1L
            context.actionBar.pushTransientLocale(player, "utility.totem-cooldown", "seconds" to remSec)
            return
        }
        totemCooldowns[player.uniqueId] = now + TOTEM_COOLDOWN_MS
        if (context.playerOptions.isEnabled(player, PlayerOption.TOTEM_BOSSBAR)) {
            context.bossBar.showTimed(
                player = player,
                id = "totem_${player.uniqueId}",
                title = context.locale.component(
                    "utility.totem-cooldown",
                    mapOf("seconds" to (TOTEM_COOLDOWN_MS / 1000L).toString()),
                ),
                durationMillis = TOTEM_COOLDOWN_MS,
                color = BossBar.Color.YELLOW,
            )
        }
    }

    @EventHandler(priority = EventPriority.LOW)
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        context.scheduler.asyncScope.launch {
            val effects = runCatching { context.timedEffectRepository.findByUuid(player.uniqueId) }.getOrNull()
                ?: return@launch
            val now = System.currentTimeMillis()
            for (eff in effects) {
                val rem = eff.expiresAt - now
                if (rem <= 0L) {
                    runCatching { context.timedEffectRepository.delete(player.uniqueId, eff.effectType) }
                    continue
                }
                context.scheduler.runForEntity(player) {
                    if (!player.isOnline) return@runForEntity
                    when (eff.effectType) {
                        "TFLY" -> setTempFly(player, rem)
                        "TGOD" -> setTempGod(player, rem)
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val uuid = event.player.uniqueId
        if (tempFlyExpiry[uuid] == UNTIL_RELOG) {
            tempFlyExpiry.remove(uuid)
            event.player.isFlying = false
            event.player.allowFlight = false
        }
        if (tempGodExpiry[uuid] == UNTIL_RELOG) {
            tempGodExpiry.remove(uuid)
        }
        freeFallGraceUntil.remove(uuid)
        flightChargeActive.remove(uuid)
        totemCooldowns.remove(uuid)
        elytraCooldowns.remove(uuid)
        context.actionBar.clearState(uuid, "flightcharge")
        activeHpBars.remove(uuid)?.let { event.player.hideBossBar(it.bar) }
    }
}
