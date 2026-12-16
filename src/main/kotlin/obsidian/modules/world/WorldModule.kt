package obsidian.modules.world

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver
import obsidian.core.ObsidianContext
import obsidian.core.command.CommandHelper
import obsidian.core.module.ObsidianModule
import obsidian.core.text.TextFormatter
import org.bukkit.TreeType
import org.bukkit.entity.Player
import org.bukkit.event.Listener

/**
 * Dedicated World & Environment module (`world`) covering per-world limits, damage control,
 * night speedup, elevators, launchpads, BossBar compass, `/preview`, `/tree`, `/blockcycling`,
 * `/endgateway`, and `/servertime`.
 */
class WorldModule(private val context: ObsidianContext) : ObsidianModule {

    override val id: String = "world"
    override val description: String = "Per-world limits, elevators, launchpads, night speedup, and world tools"

    val worldLimitsService = WorldLimitsService(context)
    val elevatorAndLaunchPadService = ElevatorAndLaunchPadService(context)
    val worldOpsService = WorldOperationsService(context)

    override fun listeners(): List<Listener> = listOf(worldLimitsService, elevatorAndLaunchPadService)

    override fun onEnable() {
        context.registerService(worldLimitsService)
        context.registerService(elevatorAndLaunchPadService)
        context.registerService(worldOpsService)
    }

    override fun onReload() {
        worldLimitsService.reload()
        elevatorAndLaunchPadService.reload()
    }

    override fun onDisable() {
        worldLimitsService.shutdown()
        elevatorAndLaunchPadService.shutdown()
    }

    override fun registerCommands(registrar: Commands) {
        // /preview <range> [innerRange]
        val previewNode = Commands.literal("preview")
            .requires { it.sender.hasPermission("obsidian.command.preview") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("range", IntegerArgumentType.integer(1, 32)).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    worldOpsService.previewChunks(player, IntegerArgumentType.getInteger(ctx, "range"))
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.argument("innerRange", IntegerArgumentType.integer(0, 31)).executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        worldOpsService.previewChunks(
                            player,
                            IntegerArgumentType.getInteger(ctx, "range"),
                            IntegerArgumentType.getInteger(ctx, "innerRange"),
                        )
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, previewNode, "Preload chunks in a radius around you", emptyList())

        // /tree [type] [player]
        val treeNode = Commands.literal("tree")
            .requires { it.sender.hasPermission("obsidian.command.tree") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                spawnTree(ctx.source.sender, player, TreeType.TREE)
            }.then(
                Commands.argument("type", StringArgumentType.word()).suggests { _, b ->
                    TreeType.entries.map { it.name.lowercase() }
                        .filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val raw = StringArgumentType.getString(ctx, "type")
                    val type = TreeType.entries.firstOrNull { it.name.equals(raw, true) } ?: run {
                        context.locale.send(player, "world.tree-invalid", "type" to raw)
                        return@executes 0
                    }
                    spawnTree(ctx.source.sender, player, type)
                }.then(
                    Commands.argument("target", ArgumentTypes.player())
                        .requires { it.sender.hasPermission("obsidian.command.tree.others") || it.sender.hasPermission("obsidian.admin") }
                        .executes { ctx ->
                            val raw = StringArgumentType.getString(ctx, "type")
                            val type = TreeType.entries.firstOrNull { it.name.equals(raw, true) } ?: run {
                                context.locale.send(ctx.source.sender, "world.tree-invalid", "type" to raw)
                                return@executes 0
                            }
                            val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                .resolve(ctx.source).firstOrNull() ?: return@executes 0
                            spawnTree(ctx.source.sender, target, type)
                        }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, treeNode, "Generate a tree at your target block", emptyList())

        // /blockcycling
        val blockCycleNode = Commands.literal("blockcycling")
            .requires { it.sender.hasPermission("obsidian.command.blockcycling") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                val block = player.getTargetBlockExact(12) ?: run {
                    context.locale.send(player, "world.no-target-block")
                    return@executes 0
                }
                val result = worldOpsService.cycleBlockState(block)
                if (result == null) {
                    context.locale.send(
                        player,
                        "world.blockcycling-unsupported",
                        "block" to block.type.name.lowercase()
                    )
                } else {
                    context.locale.send(player, "world.blockcycling-cycled", "state" to result)
                }
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            blockCycleNode,
            "Cycle properties on the targeted block",
            emptyList()
        )

        // /endgateway
        val endGatewayNode = Commands.literal("endgateway")
            .requires { it.sender.hasPermission("obsidian.command.endgateway") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                val block = player.getTargetBlockExact(12) ?: run {
                    context.locale.send(player, "world.no-target-block")
                    return@executes 0
                }
                val res = worldOpsService.toggleEndGatewayBeam(block)
                if (res == null) {
                    context.locale.send(player, "world.endgateway-invalid")
                } else {
                    context.locale.send(player, "world.endgateway-toggled", "state" to if (res) "exact" else "normal")
                }
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            endGatewayNode,
            "Toggle targeted end gateway beam and exact teleport",
            emptyList()
        )

        // /servertime
        val serverTimeNode = Commands.literal("servertime")
            .requires { it.sender.hasPermission("obsidian.command.servertime") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val snap = worldOpsService.getServerTimeSnapshot()
                context.locale.send(
                    ctx.source.sender,
                    "world.servertime",
                    "time" to snap.wallClock,
                    "uptime" to TextFormatter.formatDuration(snap.uptimeMillis),
                )
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            serverTimeNode,
            "Display host server wall-clock time and uptime",
            emptyList()
        )
    }

    private fun spawnTree(sender: org.bukkit.command.CommandSender, target: Player, type: TreeType): Int {
        val ok = worldOpsService.generateTreeAtTarget(target, type)
        if (ok) {
            context.locale.send(sender, "world.tree-spawned", "type" to type.name.lowercase())
        } else {
            context.locale.send(sender, "world.tree-failed")
        }
        return Command.SINGLE_SUCCESS
    }
}
