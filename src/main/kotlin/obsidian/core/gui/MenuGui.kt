package obsidian.core.gui

import net.kyori.adventure.text.Component
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.SkullMeta
import java.util.*

data class MenuClickContext(
    val player: Player,
    val slot: Int,
    val clickType: ClickType,
    val event: InventoryClickEvent,
)

class MenuButton(
    val item: ItemStack,
    val onClick: (MenuClickContext) -> Unit = {},
)

/**
 * [InventoryHolder]-backed menu window guaranteeing safe click routing, optional editable slots,
 * close callbacks, and item-extraction protection.
 */
class MenuWindow(
    val title: Component,
    val rows: Int,
) : InventoryHolder {

    private val buttons = HashMap<Int, MenuButton>()
    private val backing: Inventory = Bukkit.createInventory(this, rows.coerceIn(1, 6) * 9, title)

    val editableSlots: MutableSet<Int> = HashSet()
    var allowBottomInventoryClick: Boolean = false
    var onClose: ((InventoryCloseEvent) -> Unit)? = null
    var onEditableChanged: ((Player) -> Unit)? = null

    override fun getInventory(): Inventory = backing

    fun hasButton(slot: Int): Boolean = buttons.containsKey(slot)

    fun set(slot: Int, item: ItemStack, onClick: (MenuClickContext) -> Unit = {}) {
        if (slot !in 0 until backing.size) return
        buttons[slot] = MenuButton(item, onClick)
        backing.setItem(slot, item)
    }

    fun clearSlot(slot: Int) {
        if (slot !in 0 until backing.size) return
        buttons.remove(slot)
        backing.setItem(slot, null)
    }

    fun fillBorder(item: ItemStack) {
        val total = backing.size
        val cols = 9
        for (slot in 0 until total) {
            val row = slot / cols
            val col = slot % cols
            if (row == 0 || row == rows - 1 || col == 0 || col == cols - 1) {
                if (!buttons.containsKey(slot) && slot !in editableSlots) {
                    set(slot, item)
                }
            }
        }
    }

    fun fillRow(row: Int, item: ItemStack) {
        if (row !in 0 until rows) return
        val start = row * 9
        for (slot in start until start + 9) {
            if (!buttons.containsKey(slot) && slot !in editableSlots) {
                set(slot, item)
            }
        }
    }

    fun fillEmpty(item: ItemStack) {
        for (slot in 0 until backing.size) {
            if (!buttons.containsKey(slot) && slot !in editableSlots && backing.getItem(slot) == null) {
                set(slot, item)
            }
        }
    }

    fun setFooterNav(
        context: ObsidianContext,
        page: Int,
        totalPages: Int,
        prevSlot: Int = (rows - 1) * 9 + 3,
        nextSlot: Int = (rows - 1) * 9 + 5,
        onPrev: () -> Unit,
        onNext: () -> Unit,
        showClose: Boolean = false,
        closeSlot: Int = (rows - 1) * 9 + 4,
        closeAction: ((Player) -> Unit)? = null,
    ) {
        if (page > 1) {
            set(prevSlot, MenuItems.item(Material.ARROW, context.locale.raw("general.gui-prev-page"))) {
                onPrev()
            }
        }
        if (showClose) {
            set(closeSlot, MenuItems.closeButton(context)) { click ->
                if (closeAction != null) {
                    closeAction(click.player)
                } else {
                    click.player.closeInventory()
                }
            }
        }
        if (page < totalPages) {
            set(nextSlot, MenuItems.item(Material.ARROW, context.locale.raw("general.gui-next-page"))) {
                onNext()
            }
        }
    }

    fun open(player: Player) {
        player.openInventory(backing)
    }

    internal fun handleClick(event: InventoryClickEvent) {
        val player = event.whoClicked as? Player ?: return
        val raw = event.rawSlot
        val topSize = event.view.topInventory.size

        if (editableSlots.isNotEmpty()) {
            if (raw >= topSize) {
                if (!allowBottomInventoryClick) {
                    event.isCancelled = true
                } else if (event.isShiftClick) {
                    scheduleEditableChanged(player)
                }
                return
            }
            if (raw in editableSlots) {
                scheduleEditableChanged(player)
                return
            }
            event.isCancelled = true
            buttons[raw]?.onClick?.invoke(MenuClickContext(player, raw, event.click, event))
            return
        }

        event.isCancelled = true
        val button = buttons[raw] ?: return
        button.onClick(MenuClickContext(player, raw, event.click, event))
    }

    internal fun handleDrag(event: InventoryDragEvent) {
        if (editableSlots.isEmpty()) {
            event.isCancelled = true
            return
        }
        val topSize = event.view.topInventory.size
        val touchesProtectedTop = event.rawSlots.any { it < topSize && it !in editableSlots }
        if (touchesProtectedTop) {
            event.isCancelled = true
            return
        }
        val player = event.whoClicked as? Player ?: return
        scheduleEditableChanged(player)
    }

    private fun obsidianPlugin() =
        Bukkit.getPluginManager().getPlugin("Obsidian")
            ?: Bukkit.getPluginManager().plugins.firstOrNull { it.name.equals("Obsidian", true) }

    private fun scheduleEditableChanged(player: Player) {
        val cb = onEditableChanged ?: return
        val plugin = obsidianPlugin() ?: return
        player.scheduler.run(plugin, { cb(player) }, null)
    }

    internal fun handleClose(event: InventoryCloseEvent) {
        onClose?.invoke(event)
    }
}

/**
 * Global listener dispatching clicks, drags, and close events on [MenuWindow] inventories.
 */
class MenuListener : Listener {

    @EventHandler(priority = EventPriority.HIGH)
    fun onInventoryClick(event: InventoryClickEvent) {
        val holder = event.view.topInventory.holder as? MenuWindow ?: return
        if (holder.editableSlots.isNotEmpty() || event.rawSlot < event.view.topInventory.size || event.isShiftClick) {
            holder.handleClick(event)
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onInventoryDrag(event: InventoryDragEvent) {
        val holder = event.view.topInventory.holder as? MenuWindow ?: return
        holder.handleDrag(event)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onInventoryClose(event: InventoryCloseEvent) {
        val holder = event.view.topInventory.holder as? MenuWindow ?: return
        holder.handleClose(event)
    }
}

object MenuItems {
    fun item(
        material: Material,
        name: String,
        lore: List<String> = emptyList(),
        amount: Int = 1,
    ): ItemStack {
        val stack = ItemStack(material, amount.coerceIn(1, material.maxStackSize))
        val meta = stack.itemMeta ?: return stack
        meta.displayName(TextFormatter.format("<!italic>$name"))
        if (lore.isNotEmpty()) {
            meta.lore(lore.map { TextFormatter.format("<!italic>$it") })
        }
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES)
        stack.itemMeta = meta
        return stack
    }

    fun playerHead(
        uuid: UUID?,
        nameHint: String?,
        displayName: String,
        lore: List<String> = emptyList(),
    ): ItemStack {
        val stack = ItemStack(Material.PLAYER_HEAD)
        val meta = stack.itemMeta as? SkullMeta ?: return stack
        if (uuid != null) {
            meta.owningPlayer = Bukkit.getOfflinePlayer(uuid)
        } else if (!nameHint.isNullOrBlank()) {
            @Suppress("DEPRECATION")
            meta.owningPlayer = Bukkit.getOfflinePlayer(nameHint)
        }
        meta.displayName(TextFormatter.format("<!italic>$displayName"))
        if (lore.isNotEmpty()) {
            meta.lore(lore.map { TextFormatter.format("<!italic>$it") })
        }
        stack.itemMeta = meta
        return stack
    }

    fun toggle(
        material: Material,
        label: String,
        enabled: Boolean,
        context: ObsidianContext,
        extraLore: List<String> = emptyList(),
    ): ItemStack {
        val stateText = context.locale.raw(if (enabled) "general.state-on" else "general.state-off")
        val lore = buildList {
            addAll(extraLore)
            add(context.locale.raw("utility.options-click-toggle"))
        }
        return item(
            material = material,
            name = context.locale.raw("utility.options-item-name", "name" to label, "state" to stateText),
            lore = lore,
        )
    }

    fun backButton(context: ObsidianContext): ItemStack =
        item(Material.ARROW, context.locale.raw("general.gui-back"))

    fun closeButton(context: ObsidianContext): ItemStack =
        item(Material.BARRIER, context.locale.raw("general.gui-close"))
}
