package obsidian.modules.economy

import kotlinx.coroutines.launch
import net.kyori.adventure.text.Component
import obsidian.core.ObsidianContext
import obsidian.core.database.DeliveryRecord
import obsidian.core.gui.MenuWindow
import obsidian.core.text.TextFormatter
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.inventory.ItemStack
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * Offline/online item, money, and COD (cash-on-delivery) package mailbox service
 * with expiration return-to-sender handling.
 */
class DeliveryService(private val context: ObsidianContext) : Listener {

    private val claimingGuard = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var defaultExpireDays: Int = 30
        private set

    @Volatile
    var returnExpiredToSender: Boolean = true
        private set

    init {
        reload()
    }

    fun reload() {
        defaultExpireDays = context.config.raw.getInt("delivery.expire-days", 30).coerceAtLeast(0)
        returnExpiredToSender = context.config.raw.getBoolean("delivery.return-expired-to-sender", true)
        context.scheduler.asyncScope.launch {
            runCatching { processExpiredDeliveries() }
        }
    }

    private suspend fun processExpiredDeliveries() {
        val expired = context.deliveryRepository.findExpiredPending()
        if (expired.isEmpty()) return
        val eco = context.getService<EconomyService>()
        for (rec in expired) {
            val senderUuid = rec.senderUuid
            if (returnExpiredToSender && senderUuid != null && (rec.itemBase64 != null || rec.moneyPayload > 0.0)) {
                context.deliveryRepository.markStatus(rec.id, "RETURNED")
                if (rec.itemBase64 != null) {
                    val returnRecord = DeliveryRecord(
                        id = UUID.randomUUID().toString(),
                        targetUuid = senderUuid,
                        senderName = "SYSTEM",
                        itemBase64 = rec.itemBase64,
                        message = context.locale.raw("economy.delivery-returned-expired"),
                        createdAt = System.currentTimeMillis(),
                        expiresAt = null,
                        status = "PENDING",
                    )
                    context.deliveryRepository.insert(returnRecord)
                }
                if (rec.moneyPayload > 0.0 && eco != null) {
                    eco.deposit(senderUuid, rec.moneyPayload, rec.senderName)
                }
            } else {
                context.deliveryRepository.markStatus(rec.id, "EXPIRED")
            }
        }
    }

    fun encodeItem(item: ItemStack): String =
        Base64.getEncoder().encodeToString(item.serializeAsBytes())

    fun decodeItem(base64: String?): ItemStack? {
        if (base64.isNullOrBlank()) return null
        return runCatching {
            ItemStack.deserializeBytes(Base64.getDecoder().decode(base64))
        }.getOrNull()?.takeUnless { it.type.isAir }
    }

    fun sendDelivery(
        senderName: String,
        targetUuid: UUID,
        item: ItemStack?,
        message: String = "",
        expireDays: Int = defaultExpireDays,
        senderUuid: UUID? = null,
        codAmount: Double = 0.0,
        moneyPayload: Double = 0.0,
    ): DeliveryRecord {
        val now = System.currentTimeMillis()
        val expiresAt = if (expireDays > 0) now + expireDays * 86_400_000L else null
        val record = DeliveryRecord(
            id = UUID.randomUUID().toString(),
            targetUuid = targetUuid,
            senderName = senderName,
            itemBase64 = item?.takeUnless { it.type.isAir }?.let(::encodeItem),
            message = message,
            createdAt = now,
            expiresAt = expiresAt,
            senderUuid = senderUuid,
            codAmount = codAmount.coerceAtLeast(0.0),
            moneyPayload = moneyPayload.coerceAtLeast(0.0),
            status = "PENDING",
        )
        context.scheduler.asyncScope.launch {
            context.deliveryRepository.insert(record)
            val online = Bukkit.getPlayer(targetUuid)
            if (online != null && online.isOnline) {
                context.scheduler.runForEntity(online) {
                    if (online.isOnline) {
                        context.locale.send(online, "economy.delivery-received", "sender" to senderName)
                        context.actionBar.pushTransientLocale(
                            online,
                            "economy.delivery-received",
                            "sender" to senderName
                        )
                    }
                }
            }
        }
        return record
    }

    fun openGui(player: Player, requestedPage: Int = 1) {
        context.scheduler.asyncScope.launch {
            val pending = context.deliveryRepository.findPending(player.uniqueId)
            context.scheduler.runForEntity(player) {
                if (!player.isOnline) return@runForEntity
                if (pending.isEmpty()) {
                    context.locale.send(player, "economy.delivery-empty")
                    return@runForEntity
                }
                renderGui(player, pending, requestedPage)
            }
        }
    }

    private fun renderGui(player: Player, pending: List<DeliveryRecord>, requestedPage: Int) {
        val perPage = 28
        val totalPages = ceil(pending.size.toDouble() / perPage).toInt().coerceAtLeast(1)
        val page = requestedPage.coerceIn(1, totalPages)
        val eco = context.getService<EconomyService>()
        val window = MenuWindow(
            context.locale.component(
                "economy.delivery-gui-title",
                mapOf("page" to page.toString(), "pages" to totalPages.toString())
            ),
            6,
        )
        val filler = ItemStack(Material.GRAY_STAINED_GLASS_PANE).apply {
            itemMeta = itemMeta.apply { displayName(Component.text(" ")) }
        }
        window.fillBorder(filler)

        val slots = buildList {
            for (row in 1..4) {
                for (col in 1..7) add(row * 9 + col)
            }
        }
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm")
        val slice = pending.drop((page - 1) * perPage).take(perPage)
        slice.forEachIndexed { idx, rec ->
            val slot = slots.getOrNull(idx) ?: return@forEachIndexed
            val baseItem = decodeItem(rec.itemBase64)
                ?: if (rec.moneyPayload > 0.0) ItemStack(Material.GOLD_INGOT) else ItemStack(Material.CHEST)
            val display = baseItem.clone().apply {
                val meta = itemMeta
                val lore = mutableListOf<Component>()
                meta.lore()?.let { lore.addAll(it) }
                lore += TextFormatter.format("<dark_gray>────────────────</dark_gray>")
                lore += context.locale.component("economy.delivery-lore-sender", mapOf("sender" to rec.senderName))
                if (rec.moneyPayload > 0.0) {
                    val moneyStr = eco?.formatMoney(rec.moneyPayload) ?: "%.2f".format(rec.moneyPayload)
                    lore += context.locale.component("economy.delivery-lore-money", mapOf("amount" to moneyStr))
                }
                if (rec.codAmount > 0.0) {
                    val codStr = eco?.formatMoney(rec.codAmount) ?: "%.2f".format(rec.codAmount)
                    lore += context.locale.component("economy.delivery-lore-cod", mapOf("amount" to codStr))
                }
                if (rec.message.isNotBlank()) {
                    lore += context.locale.component("economy.delivery-lore-message", mapOf("message" to rec.message))
                }
                lore += context.locale.component(
                    "economy.delivery-lore-date",
                    mapOf("date" to dateFormat.format(Date(rec.createdAt))),
                )
                lore += context.locale.component("economy.delivery-lore-claim")
                meta.lore(lore)
                itemMeta = meta
            }
            window.set(slot, display) { ctx ->
                claimDelivery(ctx.player, rec, page)
            }
        }

        window.setFooterNav(
            context = context,
            page = page,
            totalPages = totalPages,
            prevSlot = 45,
            nextSlot = 53,
            onPrev = { openGui(player, page - 1) },
            onNext = { openGui(player, page + 1) },
            showClose = true,
        )
        window.open(player)
    }

    private fun claimDelivery(player: Player, rec: DeliveryRecord, currentPage: Int) {
        if (!claimingGuard.add(rec.id)) return
        val eco = context.getService<EconomyService>()

        // Charge COD before marking claimed to prevent free pickups.
        if (rec.codAmount > 0.0) {
            if (eco == null || !eco.withdraw(player.uniqueId, rec.codAmount, player.name)) {
                claimingGuard.remove(rec.id)
                val codStr = eco?.formatMoney(rec.codAmount) ?: "%.2f".format(rec.codAmount)
                context.locale.send(player, "economy.delivery-cod-insufficient", "amount" to codStr)
                return
            }
        }

        val buyerUuid = player.uniqueId
        val buyerName = player.name
        fun rollbackClaim(revertStatus: Boolean) {
            context.scheduler.asyncScope.launch {
                if (revertStatus) {
                    runCatching { context.deliveryRepository.markStatus(rec.id, "PENDING") }
                        .onFailure { context.plugin.logger.warning("Failed to revert delivery ${rec.id}: ${it.message}") }
                }
                if (rec.codAmount > 0.0 && eco != null) {
                    eco.deposit(buyerUuid, rec.codAmount, buyerName)
                }
                claimingGuard.remove(rec.id)
            }
        }

        context.scheduler.asyncScope.launch {
            val claimed = runCatching { context.deliveryRepository.markClaimed(rec.id) }.getOrDefault(false)
            if (!claimed) {
                rollbackClaim(revertStatus = false)
                return@launch
            }
            if (!player.isOnline) {
                rollbackClaim(revertStatus = true)
                return@launch
            }
            context.scheduler.runForEntity(
                player,
                retired = { rollbackClaim(revertStatus = true) },
            ) {
                if (!player.isOnline) {
                    rollbackClaim(revertStatus = true)
                    return@runForEntity
                }
                claimingGuard.remove(rec.id)

                if (rec.codAmount > 0.0 && rec.senderUuid != null && eco != null) {
                    eco.deposit(rec.senderUuid, rec.codAmount, rec.senderName)
                }
                if (rec.moneyPayload > 0.0 && eco != null) {
                    eco.deposit(buyerUuid, rec.moneyPayload, buyerName)
                }

                val item = decodeItem(rec.itemBase64)
                if (item != null) {
                    val leftover = player.inventory.addItem(item)
                    if (leftover.isNotEmpty()) {
                        leftover.values.forEach { drop ->
                            player.world.dropItemNaturally(player.location, drop)
                        }
                    }
                }
                if (rec.message.isNotBlank()) {
                    context.locale.send(
                        player,
                        "economy.delivery-claimed-msg",
                        "sender" to rec.senderName,
                        "message" to rec.message,
                    )
                } else {
                    context.locale.send(player, "economy.delivery-claimed", "sender" to rec.senderName)
                }
                openGui(player, currentPage)
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        context.scheduler.asyncScope.launch {
            val pending = context.deliveryRepository.findPending(player.uniqueId)
            if (pending.isNotEmpty()) {
                context.scheduler.runForEntityDelayed(player, 40L) {
                    if (player.isOnline) {
                        context.locale.send(player, "economy.delivery-pending-notify", "count" to pending.size)
                        context.actionBar.pushTransientLocale(
                            player,
                            "economy.delivery-pending-notify",
                            "count" to pending.size
                        )
                    }
                }
            }
        }
    }
}
