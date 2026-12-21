package obsidian.modules.warp

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import io.papermc.paper.command.brigadier.Commands
import obsidian.core.ObsidianContext
import obsidian.core.command.CommandHelper
import obsidian.core.module.ObsidianModule
import obsidian.core.text.TextFormatter
import obsidian.modules.teleport.TeleportModule
import org.bukkit.entity.Player

/**
 * Warps module providing `/warp`, `/warps`, `/setwarp`, and `/removewarp` (`/delwarp`).
 */
class WarpModule(
    private val context: ObsidianContext,
    private val teleportModule: TeleportModule,
) : ObsidianModule {

    override val id: String = "warp"
    override val description: String = "Server warps with permission checks and GUI"

    val warpService = WarpService(context, teleportModule.teleportService)

    override fun onEnable() {
        warpService.loadAllBlocking()
    }

    override fun onReload() {
        warpService.reload()
    }

    override fun registerCommands(registrar: Commands) {
        registerWarp(registrar)
        registerWarps(registrar)
        registerWarpGroups(registrar)
        registerSetWarp(registrar)
        registerSetWarpGroup(registrar)
        registerEditWarp(registrar)
        registerRemoveWarp(registrar)
    }

    private fun registerWarp(registrar: Commands) {
        val node = Commands.literal("warp")
            .requires { it.sender.hasPermission("obsidian.command.warp") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                showWarpList(player)
            }.then(Commands.argument("name", StringArgumentType.word()).suggests { ctx, builder ->
                warpService.getAccessibleWarps(ctx.source.sender).map { it.name }
                    .filter { it.startsWith(builder.remaining, ignoreCase = true) }.forEach { builder.suggest(it) }
                builder.buildFuture()
            }.executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                val name = StringArgumentType.getString(ctx, "name")
                val warp = warpService.getWarp(name)
                if (warp == null) {
                    context.locale.send(player, "warp.not-found", "warp" to name)
                    return@executes 0
                }
                warpService.teleportToWarp(player, warp)
                Command.SINGLE_SUCCESS
            }).build()
        registrar.register(context.plugin.pluginMeta, node, "Teleport to a server warp", emptyList())
    }

    private fun registerWarps(registrar: Commands) {
        val node = Commands.literal("warps")
            .requires { it.sender.hasPermission("obsidian.command.warp.showlist") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                showWarpList(player)
            }.then(
                Commands.argument("group", StringArgumentType.word()).suggests { ctx, builder ->
                    warpService.getWarpGroups(ctx.source.sender)
                        .filter { it.startsWith(builder.remaining, ignoreCase = true) }
                        .forEach { builder.suggest(it) }
                    builder.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val group = StringArgumentType.getString(ctx, "group")
                    showWarpList(player, group)
                }
            ).build()
        registrar.register(context.plugin.pluginMeta, node, "Browse available server warps", emptyList())
    }

    private fun registerWarpGroups(registrar: Commands) {
        val node = Commands.literal("warpgroups")
            .requires { it.sender.hasPermission("obsidian.command.warp.showlist") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val sender = ctx.source.sender
                val groups = warpService.getWarpGroups(sender)
                if (groups.isEmpty()) {
                    context.locale.send(sender, "warp.no-groups")
                    return@executes 0
                }
                if (sender is Player) {
                    warpService.openWarpGroupsGui(sender)
                    return@executes Command.SINGLE_SUCCESS
                }
                context.locale.send(sender, "warp.groups-header")
                for (group in groups) {
                    val count = warpService.getAccessibleWarps(sender, group).size
                    context.locale.send(sender, "warp.groups-entry", "group" to group, "count" to count)
                }
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            node,
            "List available warp groups",
            listOf("warpgroup"),
        )
    }

    private fun registerSetWarp(registrar: Commands) {
        val node = Commands.literal("setwarp")
            .requires { it.sender.hasPermission("obsidian.command.setwarp") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("name", StringArgumentType.word()).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val name = StringArgumentType.getString(ctx, "name")
                    if (warpService.setWarp(player, name) == null) {
                        context.locale.send(player, "teleport.unsafe-location")
                        return@executes 0
                    }
                    context.locale.send(player, "warp.set", "warp" to name)
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.argument("group", StringArgumentType.word()).suggests { ctx, builder ->
                        warpService.getWarpGroups(ctx.source.sender)
                            .filter { it.startsWith(builder.remaining, ignoreCase = true) }
                            .forEach { builder.suggest(it) }
                        builder.buildFuture()
                    }.executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        val name = StringArgumentType.getString(ctx, "name")
                        val group = StringArgumentType.getString(ctx, "group")
                        if (warpService.setWarp(player, name, group = group) == null) {
                            context.locale.send(player, "teleport.unsafe-location")
                            return@executes 0
                        }
                        context.locale.send(player, "warp.set", "warp" to name)
                        Command.SINGLE_SUCCESS
                    })
            ).build()
        registrar.register(context.plugin.pluginMeta, node, "Create or update a server warp", emptyList())
    }

    private fun registerSetWarpGroup(registrar: Commands) {
        val node = Commands.literal("setwarpgroup")
            .requires { it.sender.hasPermission("obsidian.command.setwarp") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("name", StringArgumentType.word()).suggests { ctx, builder ->
                    warpService.getAccessibleWarps(ctx.source.sender).map { it.name }
                        .filter { it.startsWith(builder.remaining, ignoreCase = true) }
                        .forEach { builder.suggest(it) }
                    builder.buildFuture()
                }.then(
                    Commands.argument("group", StringArgumentType.word()).suggests { ctx, builder ->
                        warpService.getWarpGroups(ctx.source.sender)
                            .filter { it.startsWith(builder.remaining, ignoreCase = true) }
                            .forEach { builder.suggest(it) }
                        builder.buildFuture()
                    }.executes { ctx ->
                        val sender = ctx.source.sender
                        val name = StringArgumentType.getString(ctx, "name")
                        val group = StringArgumentType.getString(ctx, "group")
                        if (warpService.setWarpGroup(name, group)) {
                            context.locale.send(sender, "warp.group-set", "warp" to name, "group" to group)
                            Command.SINGLE_SUCCESS
                        } else {
                            context.locale.send(sender, "warp.not-found", "warp" to name)
                            0
                        }
                    }
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            node,
            "Change the group of an existing warp",
            emptyList(),
        )
    }

    private fun registerEditWarp(registrar: Commands) {
        val node = Commands.literal("editwarp")
            .requires { it.sender.hasPermission("obsidian.command.setwarp") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("name", StringArgumentType.word()).suggests { ctx, builder ->
                    warpService.getAccessibleWarps(ctx.source.sender).map { it.name }
                        .filter { it.startsWith(builder.remaining, ignoreCase = true) }.forEach { builder.suggest(it) }
                    builder.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val name = StringArgumentType.getString(ctx, "name")
                    val warp = warpService.getWarp(name) ?: run {
                        context.locale.send(player, "warp.not-found", "warp" to name)
                        return@executes 0
                    }
                    warpService.openWarpEditorDialog(player, warp)
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.argument("newName", StringArgumentType.word()).executes { ctx ->
                        val sender = ctx.source.sender
                        val oldName = StringArgumentType.getString(ctx, "name")
                        val newName = StringArgumentType.getString(ctx, "newName")
                        if (warpService.renameWarp(oldName, newName)) {
                            context.locale.send(sender, "warp.renamed", "old" to oldName, "new" to newName)
                        } else {
                            context.locale.send(sender, "warp.rename-failed", "old" to oldName, "new" to newName)
                        }
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, node, "Edit or rename an existing warp", emptyList())
    }

    private fun registerRemoveWarp(registrar: Commands) {
        val node = Commands.literal("removewarp")
            .requires { it.sender.hasPermission("obsidian.command.removewarp") || it.sender.hasPermission("obsidian.admin") }
            .then(Commands.argument("name", StringArgumentType.word()).suggests { ctx, builder ->
                warpService.getAccessibleWarps(ctx.source.sender).map { it.name }
                    .filter { it.startsWith(builder.remaining, ignoreCase = true) }.forEach { builder.suggest(it) }
                builder.buildFuture()
            }.executes { ctx ->
                val sender = ctx.source.sender
                val name = StringArgumentType.getString(ctx, "name")
                if (warpService.deleteWarp(name)) {
                    context.locale.send(sender, "warp.removed", "warp" to name)
                } else {
                    context.locale.send(sender, "warp.not-found", "warp" to name)
                }
                Command.SINGLE_SUCCESS
            }).build()

        registrar.register(
            context.plugin.pluginMeta,
            node,
            "Delete a server warp",
            listOf("delwarp"),
        )
    }

    private fun showWarpList(player: Player, group: String? = null): Int {
        val list = warpService.getAccessibleWarps(player, group)
        if (list.isEmpty()) {
            if (group != null) {
                context.locale.send(player, "warp.none-group", "group" to group)
            } else {
                context.locale.send(player, "warp.none")
            }
            return 0
        }
        if (warpService.useGui) {
            warpService.openWarpsGui(player, group = group)
        } else {
            val links = list.joinToString("<gray>, </gray>") { w ->
                context.locale.raw("warp.list-entry", "name" to w.name)
            }
            player.sendMessage(context.locale.prefix().append(TextFormatter.format(links)))
        }
        return Command.SINGLE_SUCCESS
    }
}
