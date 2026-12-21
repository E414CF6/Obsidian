package obsidian.modules.visual

import io.papermc.paper.dialog.DialogResponseView
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.input.DialogInput
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput
import net.kyori.adventure.text.event.ClickEvent
import obsidian.core.ObsidianContext
import obsidian.core.command.SpecializedCommandExecutor
import obsidian.core.config.YamlConfigFile
import obsidian.core.text.TextFormatter
import obsidian.core.ui.DialogBuilder
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads and displays Paper 26.3 native Dialogs defined in `dialogs.yml` (`/dialogs`),
 * exposing [DialogBuilder]'s full feature set: `multi-action`, `confirm`, `form`, `notice`,
 * item previews, typed inputs (`text`, `boolean`, `number-range`, `single-option`),
 * permission-gated buttons, and specialized command / chained-dialog actions.
 */
class DialogService(private val context: ObsidianContext) {

    data class DialogInputSpec(
        val key: String,
        val type: String,
        val label: String,
        val initial: String = "",
        val min: Float = 0f,
        val max: Float = 100f,
        val step: Float = 1f,
        val options: List<String> = emptyList(),
        val width: Int = 200,
    )

    data class DialogItemPreviewSpec(
        val material: String,
        val amount: Int = 1,
        val name: String? = null,
    )

    data class DialogButtonSpec(
        val label: String,
        val tooltip: String?,
        val command: String?,
        val url: String?,
        val width: Int,
        val permission: String? = null,
        val actions: List<String> = emptyList(),
    )

    data class DialogSpec(
        val id: String,
        val title: String,
        val bodyLines: List<String>,
        val buttons: List<DialogButtonSpec>,
        val columns: Int,
        val type: String = "multi-action",
        val inputs: List<DialogInputSpec> = emptyList(),
        val itemPreview: DialogItemPreviewSpec? = null,
        val submitActions: List<String> = emptyList(),
    )

    private val dialogsFile = YamlConfigFile(context.plugin, "dialogs.yml")
    private val dialogs = ConcurrentHashMap<String, DialogSpec>()

    init {
        reload()
    }

    fun reload() {
        dialogsFile.reload()
        dialogs.clear()

        if (dialogsFile.yaml.getConfigurationSection("dialogs") == null) {
            seedDefaultDialogs()
        }

        val root = dialogsFile.yaml.getConfigurationSection("dialogs") ?: return
        for (id in root.getKeys(false)) {
            val sec = root.getConfigurationSection(id) ?: continue
            val spec = parseDialogSection(
                id = id,
                title = sec.getString("title", id) ?: id,
                bodyLines = sec.getStringList("body"),
                columns = sec.getInt("columns", 2),
                type = sec.getString("type", "multi-action") ?: "multi-action",
                rawButtons = sec.getMapList("buttons"),
                rawInputs = sec.getMapList("inputs"),
                previewMat = sec.getString("item-preview.material"),
                previewAmount = sec.getInt("item-preview.amount", 1),
                previewName = sec.getString("item-preview.name"),
                submitActions = sec.getStringList("submit-actions"),
            )
            dialogs[id.lowercase()] = spec
        }
    }

    private fun seedDefaultDialogs() {
        dialogsFile.yaml.set("dialogs.welcome.title", "<gradient:#55FFFF:#FF55FF>Obsidian Server Guide</gradient>")
        dialogsFile.yaml.set("dialogs.welcome.type", "multi-action")
        dialogsFile.yaml.set(
            "dialogs.welcome.body",
            listOf(
                "&7Welcome to the server!",
                "&fUse the quick actions below to explore.",
            ),
        )
        dialogsFile.yaml.set("dialogs.welcome.columns", 2)
        dialogsFile.yaml.set(
            "dialogs.welcome.buttons",
            listOf(
                mapOf(
                    "label" to "&aSpawn",
                    "tooltip" to "&7Teleport to main spawn",
                    "command" to "/spawn",
                    "width" to 140,
                ),
                mapOf(
                    "label" to "&bWarp Menu",
                    "tooltip" to "&7Browse public warps",
                    "command" to "/warps",
                    "width" to 140,
                ),
                mapOf(
                    "label" to "&eDaily Kits",
                    "tooltip" to "&7Open kit selector",
                    "command" to "/kits",
                    "width" to 140,
                ),
                mapOf(
                    "label" to "&dDiscord",
                    "tooltip" to "&7Join our community",
                    "url" to "https://discord.com",
                    "width" to 140,
                ),
            ),
        )
        dialogsFile.save()
    }

    fun getDialogIds(): List<String> = dialogs.keys.sorted()

    fun getDialogSpec(id: String): DialogSpec? = dialogs[id.lowercase()]

    fun openDialog(player: Player, id: String): Boolean {
        val spec = dialogs[id.lowercase()] ?: return false
        val titleComp = TextFormatter.format(spec.title)
        val bodyComps = spec.bodyLines.map { TextFormatter.format(it) }
        val previewItem = buildPreviewItem(spec.itemPreview)
        val builtInputs = spec.inputs.map(::buildDialogInput)
        val closeLabel = context.locale.component("visual.dialog-close")

        val visibleButtons = spec.buttons.filter { btn ->
            btn.permission.isNullOrBlank() ||
                    player.hasPermission(btn.permission) ||
                    player.hasPermission("obsidian.admin")
        }

        when (spec.type.lowercase()) {
            "notice" -> DialogBuilder.notice(
                context = context,
                player = player,
                title = titleComp,
                bodyLines = bodyComps,
                closeLabel = closeLabel,
                itemPreview = previewItem,
            )

            "confirm" -> {
                val yesSpec = visibleButtons.getOrNull(0)
                val noSpec = visibleButtons.getOrNull(1)
                DialogBuilder.confirm(
                    context = context,
                    player = player,
                    title = titleComp,
                    bodyLines = bodyComps,
                    confirmLabel = yesSpec?.let { TextFormatter.format(it.label) }
                        ?: context.locale.component("general.dialog-confirm"),
                    cancelLabel = noSpec?.let { TextFormatter.format(it.label) } ?: closeLabel,
                    itemPreview = previewItem,
                    onConfirm = { p ->
                        val actions = yesSpec?.actions?.takeIf { it.isNotEmpty() } ?: spec.submitActions
                        executeDialogActions(p, actions, yesSpec?.command, emptyMap())
                    },
                    onCancel = if (noSpec != null) {
                        { p -> executeDialogActions(p, noSpec.actions, noSpec.command, emptyMap()) }
                    } else null,
                )
            }

            "form" -> DialogBuilder.form(
                context = context,
                player = player,
                title = titleComp,
                bodyLines = bodyComps,
                inputs = builtInputs,
                submitLabel = visibleButtons.firstOrNull()?.let { TextFormatter.format(it.label) }
                    ?: context.locale.component("general.dialog-confirm"),
                cancelLabel = closeLabel,
                itemPreview = previewItem,
                onSubmit = { p, response ->
                    val values = extractInputValues(spec.inputs, response)
                    val actions = spec.submitActions.ifEmpty {
                        visibleButtons.firstOrNull()?.actions.orEmpty()
                    }
                    executeDialogActions(p, actions, visibleButtons.firstOrNull()?.command, values)
                },
            )

            else -> {
                val actions = visibleButtons.map { btn ->
                    when {
                        btn.actions.isNotEmpty() -> DialogBuilder.actionButton(
                            context = context,
                            player = player,
                            label = TextFormatter.format(btn.label),
                            tooltip = btn.tooltip?.takeIf { it.isNotBlank() }?.let { TextFormatter.format(it) },
                            width = btn.width,
                        ) { p, response ->
                            val values = extractInputValues(spec.inputs, response)
                            executeDialogActions(p, btn.actions, btn.command, values)
                        }

                        !btn.url.isNullOrBlank() -> ActionButton.builder(TextFormatter.format(btn.label))
                            .width(btn.width)
                            .apply {
                                if (!btn.tooltip.isNullOrBlank()) tooltip(TextFormatter.format(btn.tooltip))
                                action(DialogAction.staticAction(ClickEvent.openUrl(btn.url)))
                            }
                            .build()

                        !btn.command.isNullOrBlank() && builtInputs.isEmpty() ->
                            ActionButton.builder(TextFormatter.format(btn.label))
                                .width(btn.width)
                                .apply {
                                    if (!btn.tooltip.isNullOrBlank()) tooltip(TextFormatter.format(btn.tooltip))
                                    action(DialogAction.commandTemplate(btn.command))
                                }
                                .build()

                        !btn.command.isNullOrBlank() -> DialogBuilder.actionButton(
                            context = context,
                            player = player,
                            label = TextFormatter.format(btn.label),
                            tooltip = btn.tooltip?.takeIf { it.isNotBlank() }?.let { TextFormatter.format(it) },
                            width = btn.width,
                        ) { p, response ->
                            val values = extractInputValues(spec.inputs, response)
                            executeDialogActions(p, emptyList(), btn.command, values)
                        }

                        else -> ActionButton.builder(TextFormatter.format(btn.label))
                            .width(btn.width)
                            .apply {
                                if (!btn.tooltip.isNullOrBlank()) tooltip(TextFormatter.format(btn.tooltip))
                            }
                            .build()
                    }
                }

                DialogBuilder.multiAction(
                    context = context,
                    player = player,
                    title = titleComp,
                    bodyLines = bodyComps,
                    actions = actions,
                    exitLabel = closeLabel,
                    columns = spec.columns,
                    inputs = builtInputs,
                    itemPreview = previewItem,
                )
            }
        }
        return true
    }

    private fun executeDialogActions(
        player: Player,
        actions: List<String>,
        fallbackCommand: String?,
        inputValues: Map<String, String>,
    ) {
        val list = if (actions.isNotEmpty()) actions else listOfNotNull(fallbackCommand?.takeIf { it.isNotBlank() })
        val normalCommands = mutableListOf<String>()
        for (raw in list) {
            val resolved = applyInputValues(raw, inputValues)
            if (resolved.startsWith("dialog:", ignoreCase = true)) {
                val nextId = resolved.substring(7).trim()
                if (nextId.isNotEmpty()) openDialog(player, nextId)
            } else {
                normalCommands.add(resolved)
            }
        }
        if (normalCommands.isNotEmpty()) {
            SpecializedCommandExecutor.executeAll(context, normalCommands, player, inputValues)
        }
    }

    private fun extractInputValues(specs: List<DialogInputSpec>, response: DialogResponseView): Map<String, String> {
        if (specs.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (spec in specs) {
            val value = when (spec.type.lowercase()) {
                "boolean", "bool" -> response.getBoolean(spec.key)?.toString() ?: spec.initial
                "number", "number-range", "slider" -> response.getFloat(spec.key)?.toString() ?: spec.initial
                else -> response.getText(spec.key) ?: spec.initial
            }
            out[spec.key] = value
        }
        return out
    }

    private fun buildDialogInput(spec: DialogInputSpec): DialogInput {
        val label = TextFormatter.format(spec.label)
        return when (spec.type.lowercase()) {
            "boolean", "bool" -> DialogInput.bool(spec.key, label)
                .initial(spec.initial.equals("true", ignoreCase = true))
                .build()

            "number", "number-range", "slider" -> DialogInput.numberRange(spec.key, label, spec.min, spec.max)
                .width(spec.width)
                .initial(spec.initial.toFloatOrNull()?.coerceIn(spec.min, spec.max) ?: spec.min)
                .step(spec.step.coerceAtLeast(0.1f))
                .build()

            "single-option", "select" -> {
                val entries = spec.options.mapIndexed { idx, opt ->
                    SingleOptionDialogInput.OptionEntry.create(
                        opt,
                        TextFormatter.format(opt),
                        opt.equals(spec.initial, ignoreCase = true) || (spec.initial.isBlank() && idx == 0),
                    )
                }.ifEmpty {
                    listOf(SingleOptionDialogInput.OptionEntry.create("default", TextFormatter.format("default"), true))
                }
                DialogInput.singleOption(spec.key, label, entries).width(spec.width).build()
            }

            else -> DialogInput.text(spec.key, label)
                .width(spec.width)
                .initial(spec.initial)
                .build()
        }
    }

    private fun buildPreviewItem(spec: DialogItemPreviewSpec?): ItemStack? {
        spec ?: return null
        val mat = Material.matchMaterial(spec.material) ?: return null
        if (mat.isAir) return null
        return ItemStack(mat, spec.amount.coerceIn(1, 64)).apply {
            spec.name?.takeIf { it.isNotBlank() }?.let { display ->
                val meta = itemMeta
                meta.displayName(TextFormatter.format(display))
                itemMeta = meta
            }
        }
    }

    companion object {
        internal fun applyInputValues(template: String, values: Map<String, String>): String {
            var result = template
            for ((key, value) in values) {
                result = result.replace("{$key}", value)
            }
            return result
        }

        internal fun parseDialogSection(
            id: String,
            title: String,
            bodyLines: List<String>,
            columns: Int,
            type: String,
            rawButtons: List<Map<*, *>>,
            rawInputs: List<Map<*, *>>,
            previewMat: String?,
            previewAmount: Int = 1,
            previewName: String? = null,
            submitActions: List<String> = emptyList(),
        ): DialogSpec {
            val buttons = rawButtons.mapNotNull { rawBtn ->
                val label = rawBtn["label"]?.toString() ?: return@mapNotNull null
                val tooltip = rawBtn["tooltip"]?.toString()
                val command = rawBtn["command"]?.toString()
                val url = rawBtn["url"]?.toString()
                val width = (rawBtn["width"] as? Number)?.toInt()?.coerceIn(60, 300) ?: 150
                val permission = rawBtn["permission"]?.toString()?.takeIf { it.isNotBlank() }
                val actions = (rawBtn["actions"] as? List<*>)?.map { it.toString() }.orEmpty()
                DialogButtonSpec(label, tooltip, command, url, width, permission, actions)
            }
            val inputs = rawInputs.mapNotNull { rawIn ->
                val key = rawIn["key"]?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val inType = rawIn["type"]?.toString() ?: "text"
                val label = rawIn["label"]?.toString() ?: key
                val initial = rawIn["initial"]?.toString() ?: ""
                val min = (rawIn["min"] as? Number)?.toFloat() ?: 0f
                val max = (rawIn["max"] as? Number)?.toFloat() ?: 100f
                val step = (rawIn["step"] as? Number)?.toFloat() ?: 1f
                val width = (rawIn["width"] as? Number)?.toInt()?.coerceIn(80, 320) ?: 200
                val options = (rawIn["options"] as? List<*>)?.map { it.toString() }.orEmpty()
                DialogInputSpec(key, inType, label, initial, min, max, step, options, width)
            }
            val preview = previewMat?.takeIf { it.isNotBlank() }?.let {
                DialogItemPreviewSpec(it, previewAmount, previewName)
            }
            return DialogSpec(
                id = id.lowercase(),
                title = title,
                bodyLines = bodyLines,
                buttons = buttons,
                columns = columns.coerceIn(1, 4),
                type = type.lowercase(),
                inputs = inputs,
                itemPreview = preview,
                submitActions = submitActions,
            )
        }
    }
}
