package obsidian.modules.automation

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver
import obsidian.core.ObsidianContext
import obsidian.core.command.CommandHelper
import obsidian.core.text.TextFormatter
import obsidian.integration.PlaceholderService
import obsidian.modules.interaction.SeatAndPoseService
import org.bukkit.entity.Player
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Registers Wave 5 admin diagnostic, placeholder, locale editor, and folder backup tools for [AutomationModule]:
 * `/placeholders`, `/checkcommand`, `/haspermission`, `/editlocale`, `/util`, and `createFilesBackup()`.
 */
internal class AutomationExpandedCommands(private val context: ObsidianContext) {

    fun registerAll(registrar: Commands) {
        registerPlaceholders(registrar)
        registerCheckCommandAndHasPerm(registrar)
        registerEditLocaleAndUtil(registrar)
    }

    private fun registerPlaceholders(registrar: Commands) {
        val node = Commands.literal("placeholders")
            .requires { it.sender.hasPermission("obsidian.command.placeholders") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val ph = context.getService<PlaceholderService>() ?: return@executes 0
                val keys = ph.supportedKeys()
                context.locale.sendRaw(ctx.source.sender, "automation.placeholders-header", "count" to keys.size)
                ctx.source.sender.sendMessage(
                    TextFormatter.format("<gray>${keys.take(40).joinToString(", ") { "%obsidian_$it%" }}</gray>")
                )
                Command.SINGLE_SUCCESS
            }.then(
                Commands.literal("parse").then(
                    Commands.argument("text", StringArgumentType.greedyString()).executes { ctx ->
                        val ph = context.getService<PlaceholderService>() ?: return@executes 0
                        val raw = StringArgumentType.getString(ctx, "text")
                        val player = ctx.source.sender as? Player
                        val out = ph.applyPlaceholders(player, raw)
                        context.locale.sendRaw(ctx.source.sender, "automation.placeholders-parsed", "result" to out)
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, node, "List or test Obsidian placeholders", emptyList())
    }

    private fun registerCheckCommandAndHasPerm(registrar: Commands) {
        // /checkcommand <keyword>
        val checkCmdNode = Commands.literal("checkcommand")
            .requires { it.sender.hasPermission("obsidian.command.checkcommand") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("keyword", StringArgumentType.word()).executes { ctx ->
                    val kw = StringArgumentType.getString(ctx, "keyword").lowercase()
                    val matches = context.commandRegistry.allSubcommands().filter { sub ->
                        sub.name.contains(kw) || sub.description.lowercase().contains(kw) ||
                                sub.aliases.any { it.contains(kw) }
                    }
                    context.locale.sendRaw(
                        ctx.source.sender,
                        "automation.checkcommand-header",
                        "keyword" to kw,
                        "count" to matches.size
                    )
                    for (m in matches.take(15)) {
                        ctx.source.sender.sendMessage(
                            TextFormatter.format("<gray>- <aqua>/${m.name}</aqua>: <white>${m.description}</white></gray>")
                        )
                    }
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(context.plugin.pluginMeta, checkCmdNode, "Search Obsidian commands by keyword", emptyList())

        // /haspermission [player] <node>
        val hasPermNode = Commands.literal("haspermission")
            .requires { it.sender.hasPermission("obsidian.command.checkperm") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("target", ArgumentTypes.player()).then(
                    Commands.argument("node", StringArgumentType.word()).executes { ctx ->
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        val perm = StringArgumentType.getString(ctx, "node")
                        val has = target.hasPermission(perm)
                        context.locale.send(
                            ctx.source.sender,
                            "automation.haspermission-result",
                            "target" to target.name,
                            "node" to perm,
                            "result" to has.toString(),
                        )
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            hasPermNode,
            "Check whether a player has a permission node",
            emptyList()
        )
    }

    private fun registerEditLocaleAndUtil(registrar: Commands) {
        // /editlocale <keyword>
        val editLocaleNode = Commands.literal("editlocale")
            .requires { it.sender.hasPermission("obsidian.command.editlocale") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("keyword", StringArgumentType.word()).executes { ctx ->
                    val kw = StringArgumentType.getString(ctx, "keyword").lowercase()
                    val lang = context.config.language
                    val file = File(context.plugin.dataFolder, "locales/$lang.yml")
                    if (!file.exists()) {
                        context.locale.send(ctx.source.sender, "automation.locale-file-missing", "file" to file.name)
                        return@executes 0
                    }
                    val yml = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(file)
                    val matches = yml.getKeys(true)
                        .filter { !yml.isConfigurationSection(it) }
                        .filter { it.lowercase().contains(kw) || (yml.getString(it) ?: "").lowercase().contains(kw) }
                        .take(12)
                    context.locale.sendRaw(
                        ctx.source.sender,
                        "automation.editlocale-header",
                        "keyword" to kw,
                        "count" to matches.size
                    )
                    for (k in matches) {
                        val v = yml.getString(k) ?: ""
                        ctx.source.sender.sendMessage(TextFormatter.format("<gray>- <aqua>$k</aqua>: <white>$v</white></gray>"))
                    }
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            editLocaleNode,
            "Search active locale keys by keyword",
            emptyList()
        )

        // /util <removeseats|testtarget>
        val utilNode = Commands.literal("util")
            .requires { it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.literal("removeseats").executes { ctx ->
                    val seatService = context.getService<SeatAndPoseService>()
                    seatService?.shutdownAll()
                    context.locale.send(ctx.source.sender, "automation.util-removeseats")
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.literal("testtarget").executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val block = player.getTargetBlockExact(32)
                    val entity = player.rayTraceEntities(32)?.hitEntity
                    context.locale.send(
                        player,
                        "automation.util-testtarget",
                        "block" to (block?.type?.name?.lowercase() ?: "none"),
                        "entity" to (entity?.type?.name?.lowercase() ?: "none"),
                    )
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(context.plugin.pluginMeta, utilNode, "Administrative diagnostic utilities", emptyList())
    }

    companion object {
        fun createPluginFolderBackup(dataFolder: File, backupDir: File = File(dataFolder, "backups")): File {
            if (!backupDir.exists()) backupDir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss").format(Date())
            val outZip = File(backupDir, "obsidian-files-$stamp.zip")
            val backupCanonical = backupDir.canonicalPath
            ZipOutputStream(FileOutputStream(outZip)).use { zos ->
                dataFolder.walkTopDown().forEach { file ->
                    if (file.isDirectory) return@forEach
                    if (file.canonicalPath.startsWith(backupCanonical)) return@forEach
                    val rel = dataFolder.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                    zos.putNextEntry(ZipEntry(rel))
                    file.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            return outZip
        }
    }
}
