package obsidian.modules.chat

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver
import obsidian.core.ObsidianContext
import obsidian.core.command.CommandHelper
import obsidian.core.text.TextFormatter
import obsidian.integration.PlaceholderService
import org.bukkit.Bukkit
import org.bukkit.entity.Player

/**
 * Registers Wave 4 chat commands (`/chat`, `/ctellraw`, `/editctext`, `/unmutechat`, `/tablistupdate`).
 */
internal class ChatExpandedCommands(
    private val context: ObsidianContext,
    private val chatService: ChatService,
    private val chatRoomService: ChatRoomService,
    private val customTextService: CustomTextService,
    private val tabListService: TabListService,
) {

    fun registerAll(registrar: Commands) {
        registerChatRooms(registrar)
        registerCtellrawAndEditCtext(registrar)
        registerUnmuteAndTablistUpdate(registrar)
    }

    private fun registerChatRooms(registrar: Commands) {
        val chatNode = Commands.literal("chat")
            .requires { it.sender.hasPermission("obsidian.command.chat") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.literal("listrooms").executes { ctx ->
                    val rooms = chatRoomService.getAllRooms()
                    context.locale.sendRaw(ctx.source.sender, "chat.room-list-header", "count" to rooms.size)
                    for (r in rooms) {
                        val flags = buildList {
                            if (r.isPrivate) add("private")
                            if (r.isLocked) add("locked")
                            if (r.isPersistent) add("persistent")
                        }.joinToString(",").ifEmpty { "public" }
                        ctx.source.sender.sendMessage(
                            TextFormatter.format("<gray>- <aqua>${r.name}</aqua> <dark_gray>($flags, ${r.members.size})</dark_gray></gray>")
                        )
                    }
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.literal("list").executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val room = chatRoomService.getPlayerRoom(player.uniqueId) ?: run {
                        context.locale.send(player, "chat.room-not-in")
                        return@executes 0
                    }
                    val names = room.members.mapNotNull { Bukkit.getOfflinePlayer(it).name }.sorted().joinToString(", ")
                    context.locale.send(player, "chat.room-members", "room" to room.name, "members" to names)
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.literal("leave").executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val left = chatRoomService.leaveRoom(player.uniqueId) ?: run {
                        context.locale.send(player, "chat.room-not-in")
                        return@executes 0
                    }
                    context.locale.send(player, "chat.room-left", "room" to left.name)
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.literal("create").then(
                    Commands.argument("name", StringArgumentType.word()).executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        handleCreateRoom(player, StringArgumentType.getString(ctx, "name"), "")
                    }.then(
                        Commands.argument("flags", StringArgumentType.greedyString()).executes { ctx ->
                            val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                            handleCreateRoom(
                                player,
                                StringArgumentType.getString(ctx, "name"),
                                StringArgumentType.getString(ctx, "flags"),
                            )
                        }
                    )
                )
            ).then(
                Commands.literal("join").then(
                    Commands.argument("name", StringArgumentType.word()).suggests { _, b ->
                        chatRoomService.getAllRooms().map { it.name }.filter { it.startsWith(b.remaining, true) }
                            .forEach(b::suggest)
                        b.buildFuture()
                    }.executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        val name = StringArgumentType.getString(ctx, "name")
                        when (chatRoomService.joinRoom(player, name)) {
                            ChatRoomService.JoinResult.JOINED -> context.locale.send(
                                player,
                                "chat.room-joined",
                                "room" to name
                            )

                            ChatRoomService.JoinResult.NOT_FOUND -> context.locale.send(
                                player,
                                "chat.room-not-found",
                                "room" to name
                            )

                            ChatRoomService.JoinResult.LOCKED -> context.locale.send(
                                player,
                                "chat.room-locked",
                                "room" to name
                            )

                            ChatRoomService.JoinResult.PRIVATE_NO_INVITE -> context.locale.send(
                                player,
                                "chat.room-private",
                                "room" to name
                            )
                        }
                        Command.SINGLE_SUCCESS
                    }
                )
            ).then(
                Commands.literal("invite").then(
                    Commands.argument("target", ArgumentTypes.player()).executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        val room = chatRoomService.getPlayerRoom(player.uniqueId) ?: run {
                            context.locale.send(player, "chat.room-not-in")
                            return@executes 0
                        }
                        if (room.ownerUuid != player.uniqueId && !player.hasPermission("obsidian.admin")) {
                            context.locale.send(player, "general.no-permission")
                            return@executes 0
                        }
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        chatRoomService.invitePlayer(room, target.uniqueId)
                        context.locale.send(player, "chat.room-invited", "target" to target.name, "room" to room.name)
                        context.locale.send(
                            target,
                            "chat.room-invite-received",
                            "sender" to player.name,
                            "room" to room.name
                        )
                        Command.SINGLE_SUCCESS
                    }
                )
            ).then(
                Commands.literal("kick").then(
                    Commands.argument("target", ArgumentTypes.player()).executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        val room = chatRoomService.getPlayerRoom(player.uniqueId) ?: run {
                            context.locale.send(player, "chat.room-not-in")
                            return@executes 0
                        }
                        if (room.ownerUuid != player.uniqueId && !player.hasPermission("obsidian.admin")) {
                            context.locale.send(player, "general.no-permission")
                            return@executes 0
                        }
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        if (chatRoomService.kickPlayer(room, target.uniqueId)) {
                            context.locale.send(
                                player,
                                "chat.room-kicked",
                                "target" to target.name,
                                "room" to room.name
                            )
                            context.locale.send(target, "chat.room-kicked-self", "room" to room.name)
                        } else {
                            context.locale.send(player, "general.player-not-found", "player" to target.name)
                        }
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, chatNode, "Create and manage chat rooms", emptyList())
    }

    private fun handleCreateRoom(player: Player, name: String, flags: String): Int {
        val room = chatRoomService.createRoom(
            owner = player,
            name = name,
            isPrivate = flags.contains("-private", true),
            isLocked = flags.contains("-locked", true),
            isPersistent = flags.contains("-persistent", true),
        )
        if (room == null) {
            context.locale.send(player, "chat.room-exists", "room" to name)
            return 0
        }
        context.locale.send(player, "chat.room-created", "room" to room.name)
        return Command.SINGLE_SUCCESS
    }

    private fun registerCtellrawAndEditCtext(registrar: Commands) {
        // /ctellraw <target|all> <message>
        val ctellrawNode = Commands.literal("ctellraw")
            .requires { it.sender.hasPermission("obsidian.command.ctellraw") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("target", StringArgumentType.word()).suggests { ctx, b ->
                    listOf("all").plus(CommandHelper.suggestOnlinePlayers(ctx.source.sender, b.remaining))
                        .filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                    b.buildFuture()
                }.then(
                    Commands.argument("message", StringArgumentType.greedyString()).executes { ctx ->
                        val targetStr = StringArgumentType.getString(ctx, "target")
                        val raw = StringArgumentType.getString(ctx, "message")
                        val ph = context.getService<PlaceholderService>()
                        if (targetStr.equals("all", true)) {
                            for (p in Bukkit.getOnlinePlayers()) {
                                val resolved = ph?.applyPlaceholders(p, raw) ?: raw
                                p.sendMessage(TextFormatter.format(resolved))
                            }
                        } else {
                            val target = Bukkit.getPlayerExact(targetStr) ?: Bukkit.getPlayer(targetStr) ?: run {
                                context.locale.send(
                                    ctx.source.sender,
                                    "general.player-not-found",
                                    "player" to targetStr
                                )
                                return@executes 0
                            }
                            val resolved = ph?.applyPlaceholders(target, raw) ?: raw
                            target.sendMessage(TextFormatter.format(resolved))
                        }
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            ctellrawNode,
            "Send raw formatted MiniMessage text to players",
            emptyList()
        )

        // /editctext <section> <list|add <line>|set <idx> <line>|remove <idx>>
        val editCtextNode = Commands.literal("editctext")
            .requires { it.sender.hasPermission("obsidian.command.editctext") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("section", StringArgumentType.word()).suggests { _, b ->
                    customTextService.getSectionNames().filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                    b.buildFuture()
                }.then(
                    Commands.literal("list").executes { ctx ->
                        val name = StringArgumentType.getString(ctx, "section")
                        val lines = customTextService.getLines(name) ?: run {
                            context.locale.send(ctx.source.sender, "chat.ctext-not-found", "name" to name)
                            return@executes 0
                        }
                        context.locale.sendRaw(
                            ctx.source.sender,
                            "chat.editctext-list",
                            "name" to name,
                            "count" to lines.size
                        )
                        lines.forEachIndexed { idx, line ->
                            ctx.source.sender.sendMessage(TextFormatter.format("<gray>[${idx + 1}]</gray> $line"))
                        }
                        Command.SINGLE_SUCCESS
                    }
                ).then(
                    Commands.literal("add").then(
                        Commands.argument("line", StringArgumentType.greedyString()).executes { ctx ->
                            val name = StringArgumentType.getString(ctx, "section")
                            val line = StringArgumentType.getString(ctx, "line")
                            val count = customTextService.addLine(name, line)
                            context.locale.send(
                                ctx.source.sender,
                                "chat.editctext-added",
                                "name" to name,
                                "count" to count
                            )
                            Command.SINGLE_SUCCESS
                        }
                    )
                ).then(
                    Commands.literal("set").then(
                        Commands.argument("index", IntegerArgumentType.integer(1)).then(
                            Commands.argument("line", StringArgumentType.greedyString()).executes { ctx ->
                                val name = StringArgumentType.getString(ctx, "section")
                                val idx = IntegerArgumentType.getInteger(ctx, "index") - 1
                                val line = StringArgumentType.getString(ctx, "line")
                                if (customTextService.setLine(name, idx, line)) {
                                    context.locale.send(
                                        ctx.source.sender,
                                        "chat.editctext-updated",
                                        "name" to name,
                                        "index" to (idx + 1)
                                    )
                                } else {
                                    context.locale.send(ctx.source.sender, "chat.ctext-not-found", "name" to name)
                                }
                                Command.SINGLE_SUCCESS
                            }
                        )
                    )
                ).then(
                    Commands.literal("remove").then(
                        Commands.argument("index", IntegerArgumentType.integer(1)).executes { ctx ->
                            val name = StringArgumentType.getString(ctx, "section")
                            val idx = IntegerArgumentType.getInteger(ctx, "index") - 1
                            if (customTextService.removeLine(name, idx)) {
                                context.locale.send(
                                    ctx.source.sender,
                                    "chat.editctext-removed",
                                    "name" to name,
                                    "index" to (idx + 1)
                                )
                            } else {
                                context.locale.send(ctx.source.sender, "chat.ctext-not-found", "name" to name)
                            }
                            Command.SINGLE_SUCCESS
                        }
                    )
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, editCtextNode, "Edit customtext.yml entries in-game", emptyList())
    }

    private fun registerUnmuteAndTablistUpdate(registrar: Commands) {
        // /unmutechat
        val unmuteChatNode = Commands.literal("unmutechat")
            .requires { it.sender.hasPermission("obsidian.command.mutechat") || it.sender.hasPermission("obsidian.admin") }
            .executes { _ ->
                chatService.globalChatMuted = false
                Bukkit.broadcast(context.locale.prefixedComponent("chat.global-unmuted"))
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(context.plugin.pluginMeta, unmuteChatNode, "Unmute global public chat", emptyList())

        // /tablistupdate [player]
        val tabUpdateNode = Commands.literal("tablistupdate")
            .requires { it.sender.hasPermission("obsidian.command.tablistupdate") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                tabListService.updateAll()
                context.locale.send(ctx.source.sender, "chat.tablist-updated", "target" to "ALL")
                Command.SINGLE_SUCCESS
            }.then(
                Commands.argument("target", ArgumentTypes.player()).executes { ctx ->
                    val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                        .resolve(ctx.source).firstOrNull() ?: return@executes 0
                    tabListService.updatePlayer(target)
                    context.locale.send(ctx.source.sender, "chat.tablist-updated", "target" to target.name)
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            tabUpdateNode,
            "Force update TabList header, footer, and player names",
            emptyList()
        )
    }
}
