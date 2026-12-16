package obsidian.modules.chat

import obsidian.core.ObsidianContext
import obsidian.core.config.YamlConfigFile
import obsidian.core.text.TextFormatter
import obsidian.core.ui.DialogBuilder
import obsidian.integration.PlaceholderService
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import kotlin.math.ceil

/**
 * Serves paginated MiniMessage custom text sections from `customtext.yml` (`/ctext <section> [page]`).
 */
class CustomTextService(private val context: ObsidianContext) {

    private val file = YamlConfigFile(context.plugin, "customtext.yml")

    data class TextSection(
        val name: String,
        val title: String,
        val linesPerPage: Int,
        val lines: List<String>,
    )

    private val sections = LinkedHashMap<String, TextSection>()

    init {
        reload()
    }

    fun reload() {
        file.reload()
        sections.clear()
        val root = file.yaml.getConfigurationSection("sections") ?: return
        for (key in root.getKeys(false)) {
            val sec = root.getConfigurationSection(key) ?: continue
            sections[key.lowercase()] = TextSection(
                name = key,
                title = sec.getString("title", "<aqua>$key</aqua>") ?: "<aqua>$key</aqua>",
                linesPerPage = sec.getInt("lines-per-page", 8).coerceAtLeast(1),
                lines = sec.getStringList("lines"),
            )
        }
    }

    fun getSectionNames(): List<String> = sections.values.map { it.name }

    fun getLines(name: String): List<String>? = sections[name.lowercase()]?.lines

    fun addLine(name: String, line: String): Int {
        val key = name.lowercase()
        val existing = sections[key]
        val nextLines = (existing?.lines ?: emptyList()) + line
        val updated = existing?.copy(lines = nextLines) ?: TextSection(name, "<aqua>$name</aqua>", 8, nextLines)
        sections[key] = updated
        saveSection(updated)
        return nextLines.size
    }

    fun setLine(name: String, indexZeroBased: Int, line: String): Boolean {
        val key = name.lowercase()
        val existing = sections[key] ?: return false
        if (indexZeroBased !in existing.lines.indices) return false
        val nextLines = existing.lines.toMutableList()
        nextLines[indexZeroBased] = line
        val updated = existing.copy(lines = nextLines)
        sections[key] = updated
        saveSection(updated)
        return true
    }

    fun removeLine(name: String, indexZeroBased: Int): Boolean {
        val key = name.lowercase()
        val existing = sections[key] ?: return false
        if (indexZeroBased !in existing.lines.indices) return false
        val nextLines = existing.lines.toMutableList()
        nextLines.removeAt(indexZeroBased)
        val updated = existing.copy(lines = nextLines)
        sections[key] = updated
        saveSection(updated)
        return true
    }

    private fun saveSection(sec: TextSection) {
        val base = "sections.${sec.name}"
        file.yaml.set("$base.title", sec.title)
        file.yaml.set("$base.lines-per-page", sec.linesPerPage)
        file.yaml.set("$base.lines", sec.lines)
        file.save()
    }

    fun sendSection(sender: CommandSender, name: String, requestedPage: Int): Boolean {
        val sec = sections[name.lowercase()] ?: return false
        val placeholders = context.getService<PlaceholderService>()
        val player = sender as? Player
        val totalPages = ceil(sec.lines.size.toDouble() / sec.linesPerPage).toInt().coerceAtLeast(1)
        val page = requestedPage.coerceIn(1, totalPages)
        val from = (page - 1) * sec.linesPerPage
        val to = minOf(from + sec.linesPerPage, sec.lines.size)

        if (player != null && context.config.uiDialogsEnabled) {
            val bodyLines = (from until to).map { i ->
                val line = placeholders?.applyPlaceholders(player, sec.lines[i]) ?: sec.lines[i]
                TextFormatter.format(line)
            }
            val buttons = buildList {
                if (page > 1) {
                    add(
                        DialogBuilder.actionButton(
                            context,
                            player,
                            context.locale.component("general.gui-prev-page")
                        ) { p, _ ->
                            sendSection(p, name, page - 1)
                        },
                    )
                }
                if (page < totalPages) {
                    add(
                        DialogBuilder.actionButton(
                            context,
                            player,
                            context.locale.component("general.gui-next-page")
                        ) { p, _ ->
                            sendSection(p, name, page + 1)
                        },
                    )
                }
            }
            DialogBuilder.multiAction(
                context = context,
                player = player,
                title = context.locale.component(
                    "chat.ctext-header",
                    mapOf("title" to sec.title, "page" to page.toString(), "total" to totalPages.toString()),
                ),
                bodyLines = bodyLines,
                actions = buttons,
                exitLabel = context.locale.component("visual.dialog-close"),
                columns = 2,
            )
            return true
        }

        context.locale.sendRaw(
            sender,
            "chat.ctext-header",
            "title" to sec.title,
            "page" to page,
            "total" to totalPages,
        )
        for (i in from until to) {
            val line = placeholders?.applyPlaceholders(player, sec.lines[i]) ?: sec.lines[i]
            sender.sendMessage(TextFormatter.format(line))
        }
        return true
    }
}
