package obsidian.core.command

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import obsidian.core.ObsidianContext
import obsidian.core.ui.DialogBuilder
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

/**
 * Helpers for building Paper Brigadier commands with unified permission, cooldown, and target checks.
 */
object CommandHelper {

    fun registerWithOptionalAliases(
        registrar: Commands,
        context: ObsidianContext,
        nodeBuilder: (String) -> LiteralArgumentBuilder<CommandSourceStack>,
        primaryName: String,
        description: String,
        aliases: List<String> = emptyList(),
    ) {
        val node = nodeBuilder(primaryName).build()
        registrar.register(
            context.plugin.pluginMeta,
            node,
            description,
            aliases,
        )
    }

    fun requirePlayer(context: ObsidianContext, sender: CommandSender): Player? {
        if (sender is Player) return sender
        context.locale.send(sender, "general.player-only")
        return null
    }

    fun hasPermission(context: ObsidianContext, sender: CommandSender, permission: String): Boolean {
        if (sender.hasPermission(permission) || sender.hasPermission("obsidian.admin")) return true
        context.locale.send(sender, "general.no-permission")
        return false
    }

    /**
     * Checks cooldown for [commandKey]; returns `true` if execution may proceed and records usage when [recordOnPass] is true.
     */
    fun checkCooldown(
        context: ObsidianContext,
        sender: CommandSender,
        commandKey: String,
        recordOnPass: Boolean = true,
    ): Boolean {
        val remaining = context.cooldowns.getRemainingMillis(sender, commandKey)
        if (remaining > 0L) {
            context.locale.send(sender, "general.cooldown-active", "time" to context.locale.formatDuration(remaining))
            return false
        }
        if (recordOnPass) {
            context.cooldowns.recordUsage(sender, commandKey)
        }
        return true
    }

    fun resolveTargetPlayer(
        context: ObsidianContext,
        sender: CommandSender,
        targetName: String?,
        othersPermission: String,
    ): Player? {
        if (targetName == null) {
            return requirePlayer(context, sender)
        }
        if (sender is Player && sender.name.equals(targetName, ignoreCase = true)) {
            return sender
        }
        if (!hasPermission(context, sender, othersPermission)) {
            return null
        }
        val target = Bukkit.getPlayerExact(targetName) ?: Bukkit.getPlayer(targetName)
        if (target == null) {
            context.locale.send(sender, "general.player-not-found", "player" to targetName)
            return null
        }
        return target
    }

    fun suggestOnlinePlayers(sender: CommandSender, prefix: String): List<String> {
        val viewer = sender as? Player
        return Bukkit.getOnlinePlayers().asSequence().filter { viewer == null || viewer.canSee(it) }.map { it.name }
            .filter { it.startsWith(prefix, ignoreCase = true) }.sorted().toList()
    }

    private class AsyncResultBox<T>(val value: T)

    /**
     * Executes [asyncWork] on IO and invokes [onResult] synchronously before return for Console/RCON callers
     * (so RCON captures command responses), or non-blockingly on global thread for online players.
     */
    fun <T> dispatchAsync(
        context: ObsidianContext,
        sender: CommandSender,
        asyncWork: suspend () -> T,
        onResult: (T) -> Unit,
    ) {
        if (sender !is Player) {
            val box = runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(5000L) { AsyncResultBox(asyncWork()) }
            }
            if (box != null) {
                onResult(box.value)
            } else {
                context.locale.send(sender, "general.db-timeout")
            }
            return
        }
        context.scheduler.asyncScope.launch {
            val result = asyncWork()
            context.scheduler.runGlobal {
                onResult(result)
            }
        }
    }

    /**
     * Builds the `/obsidian` root command (`help`, `menu`, `info`, `version`, `reload`, `modules`, `aliases`).
     */
    fun buildRootCommand(context: ObsidianContext): LiteralArgumentBuilder<CommandSourceStack> {
        val sendInfo: (CommandSender) -> Int = { sender ->
            val active = context.modules.activeModules().joinToString(", ") { it.id }
            context.locale.send(
                sender,
                "general.info",
                "version" to context.plugin.pluginMeta.version,
                "dialect" to context.database.dialect,
                "language" to context.config.language,
                "modules" to active,
            )
            Command.SINGLE_SUCCESS
        }
        val sendVersion: (CommandSender) -> Int = { sender ->
            context.locale.send(
                sender,
                "general.version",
                "version" to context.plugin.pluginMeta.version,
            )
            Command.SINGLE_SUCCESS
        }

        return Commands.literal("obsidian").requires { it.sender.hasPermission("obsidian.command") }
            .executes { ctx ->
                CommandHelpService.sendHelp(context, ctx.source.sender, page = 1)
                Command.SINGLE_SUCCESS
            }
            .then(
                Commands.literal("help")
                    .executes { ctx ->
                        CommandHelpService.sendHelp(context, ctx.source.sender, page = 1)
                        Command.SINGLE_SUCCESS
                    }
                    .then(
                        Commands.argument("query", StringArgumentType.greedyString())
                            .suggests { ctx, builder ->
                                val raw = builder.remaining
                                val suggestions = CommandHelpService.suggestHelpArgs(context, ctx.source.sender, raw)
                                val lastSpace = raw.lastIndexOf(' ')
                                val offset = if (lastSpace >= 0) builder.start + lastSpace + 1 else builder.start
                                val sub = builder.createOffset(offset)
                                suggestions.forEach { sub.suggest(it) }
                                sub.buildFuture()
                            }
                            .executes { ctx ->
                                val raw = StringArgumentType.getString(ctx, "query")
                                val (query, page) = CommandHelpService.parseQueryAndPage(raw)
                                CommandHelpService.sendHelp(context, ctx.source.sender, query = query, page = page)
                                Command.SINGLE_SUCCESS
                            }
                    )
            )
            .then(Commands.literal("menu").requires { it.sender.hasPermission("obsidian.admin") }.executes { ctx ->
                val player = requirePlayer(context, ctx.source.sender) ?: return@executes 0
                openAdminDashboardDialog(context, player)
                Command.SINGLE_SUCCESS
            })
            .then(
                Commands.literal("info").executes { ctx ->
                    val sender = ctx.source.sender
                    if (sender.hasPermission("obsidian.admin")) {
                        sendInfo(sender)
                    } else {
                        sendVersion(sender)
                    }
                }
            )
            .then(Commands.literal("version").executes { ctx -> sendVersion(ctx.source.sender) })
            .then(Commands.literal("reload").requires { it.sender.hasPermission("obsidian.admin") }.executes { ctx ->
                val startNanos = System.nanoTime()
                context.reloadAll()
                val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
                context.locale.send(
                    ctx.source.sender,
                    "general.reloaded-detail",
                    "modules" to context.modules.activeModules().size,
                    "ms" to elapsedMs,
                )
                Command.SINGLE_SUCCESS
            })
            .then(Commands.literal("modules").requires { it.sender.hasPermission("obsidian.admin") }.executes { ctx ->
                CommandHelpService.sendModules(context, ctx.source.sender)
                Command.SINGLE_SUCCESS
            })
            .then(
                Commands.literal("aliases")
                    .requires { it.sender.hasPermission("obsidian.admin") }
                    .executes { ctx ->
                        CommandHelpService.sendAliases(context, ctx.source.sender, page = 1)
                        Command.SINGLE_SUCCESS
                    }
                    .then(
                        Commands.argument("query", StringArgumentType.greedyString())
                            .executes { ctx ->
                                val raw = StringArgumentType.getString(ctx, "query")
                                val (query, page) = CommandHelpService.parseQueryAndPage(raw)
                                CommandHelpService.sendAliases(context, ctx.source.sender, query = query, page = page)
                                Command.SINGLE_SUCCESS
                            }
                    )
            )
    }

    /**
     * Registers `/obsidian` root management command and `/obs` alias.
     */
    fun registerRootCommand(registrar: Commands, context: ObsidianContext) {
        registrar.register(
            context.plugin.pluginMeta,
            buildRootCommand(context).build(),
            "Obsidian core management command",
            listOf("obs"),
        )
    }

    private fun openAdminDashboardDialog(context: ObsidianContext, player: Player) {
        val activeCount = context.modules.activeModules().size
        val actions = buildList {
            add(
                DialogBuilder.actionButton(
                    context,
                    player,
                    context.locale.component("general.dashboard-help")
                ) { p, _ ->
                    p.performCommand("obsidian help")
                }
            )
            if (context.modules.isActive("automation")) {
                add(
                    DialogBuilder.actionButton(
                        context,
                        player,
                        context.locale.component("general.dashboard-status"),
                    ) { p, _ ->
                        p.performCommand("obsidian status")
                    }
                )
                add(
                    DialogBuilder.actionButton(
                        context,
                        player,
                        context.locale.component("general.dashboard-schedules"),
                    ) { p, _ ->
                        p.performCommand("obsidian schedule gui")
                    }
                )
            }
            if (context.modules.isActive("mobfarm")) {
                add(
                    DialogBuilder.actionButton(
                        context,
                        player,
                        context.locale.component("general.dashboard-mobreport"),
                    ) { p, _ ->
                        p.performCommand("obsidian mobreport")
                    }
                )
            }
            add(
                DialogBuilder.actionButton(
                    context,
                    player,
                    context.locale.component("general.dashboard-options"),
                ) { p, _ ->
                    p.performCommand("options")
                }
            )
            add(
                DialogBuilder.actionButton(
                    context,
                    player,
                    context.locale.component("general.dashboard-modules"),
                ) { p, _ ->
                    p.performCommand("obsidian modules")
                }
            )
            add(
                DialogBuilder.actionButton(
                    context,
                    player,
                    context.locale.component("general.dashboard-reload"),
                ) { p, _ ->
                    DialogBuilder.confirm(
                        context = context,
                        player = p,
                        title = context.locale.component("general.dashboard-reload-confirm-title"),
                        bodyLines = listOf(context.locale.component("general.dashboard-reload-confirm-body")),
                        confirmLabel = context.locale.component("general.dialog-confirm"),
                        cancelLabel = context.locale.component("general.dialog-cancel"),
                        onConfirm = { cp ->
                            val startNanos = System.nanoTime()
                            context.reloadAll()
                            val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
                            val modCount = context.modules.activeModules().size
                            context.locale.send(
                                cp,
                                "general.reloaded-detail",
                                "modules" to modCount,
                                "ms" to elapsedMs,
                            )
                            context.actionBar.pushTransientLocale(
                                cp,
                                "general.reloaded-detail",
                                "modules" to modCount,
                                "ms" to elapsedMs,
                            )
                        },
                    )
                }
            )
        }
        DialogBuilder.multiAction(
            context = context,
            player = player,
            title = context.locale.component("general.dashboard-title"),
            bodyLines = listOf(
                context.locale.component(
                    "general.dashboard-summary",
                    mapOf(
                        "version" to context.plugin.pluginMeta.version,
                        "modules" to activeCount.toString(),
                        "online" to Bukkit.getOnlinePlayers().size.toString(),
                        "max" to Bukkit.getMaxPlayers().toString(),
                    ),
                ),
            ),
            actions = actions,
            exitLabel = context.locale.component("visual.dialog-close"),
            columns = 2,
        )
    }

    /**
     * Helper to build a simple literal command with an optional trailing greedy `args` string.
     */
    fun simpleArgsCommand(
        name: String,
        permission: String,
        executor: (CommandContext<CommandSourceStack>, Array<String>) -> Int,
        tabSuggester: ((CommandSender, Array<String>) -> List<String>)? = null,
    ): LiteralArgumentBuilder<CommandSourceStack> {
        return Commands.literal(name)
            .requires { it.sender.hasPermission(permission) || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx -> executor(ctx, emptyArray()) }
            .then(Commands.argument("args", StringArgumentType.greedyString()).suggests { ctx, builder ->
                if (tabSuggester != null) {
                    val raw = builder.remaining
                    val parts = if (raw.isEmpty()) arrayOf("") else raw.split(" ").toTypedArray()
                    val lastPrefix = parts.lastOrNull() ?: ""
                    val startOffset = builder.start + raw.length - lastPrefix.length
                    val sub = builder.createOffset(startOffset)
                    tabSuggester(ctx.source.sender, parts).forEach { sub.suggest(it) }
                    return@suggests sub.buildFuture()
                }
                builder.buildFuture()
            }.executes { ctx ->
                val raw = StringArgumentType.getString(ctx, "args").trim()
                val parts = if (raw.isEmpty()) emptyArray() else raw.split(Regex("\\s+")).toTypedArray()
                executor(ctx, parts)
            })
    }

    fun playerArg(name: String = "target") = Commands.argument(name, ArgumentTypes.player())
}
