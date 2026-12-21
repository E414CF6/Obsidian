package obsidian.modules.moderation

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver
import obsidian.core.ObsidianContext
import obsidian.core.command.CommandHelper
import obsidian.core.text.DurationParser
import obsidian.core.text.TextFormatter
import obsidian.core.user.UserProfile
import obsidian.modules.automation.AfkService
import org.bukkit.Bukkit
import org.bukkit.Statistic
import org.bukkit.command.CommandSender
import java.io.File
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Registers Wave 5 moderation & player-data maintenance commands for [ModerationModule]:
 * `/tempipban`, `/editwarnings`, `/invremoveall`, `/afkcheck`, `/statsedit`,
 * `/removeuser`, `/switchplayerdata`, `/resetdbfields`, `/importoldusers`, `/purge`.
 */
internal class ModerationExpandedCommands(
    private val context: ObsidianContext,
    private val moderationService: ModerationService,
    private val executeBan: (CommandSender, String, String?, Boolean) -> Unit,
) {

    private val purgeCancelled = AtomicBoolean(false)

    fun registerAll(registrar: Commands) {
        registerTempIpBanAndEditWarnings(registrar)
        registerInvRemoveAllAndAfkCheck(registrar)
        registerStatsEdit(registrar)
        registerDbMaintenanceCommands(registrar)
    }

    private fun registerTempIpBanAndEditWarnings(registrar: Commands) {
        // /tempipban <target|ip> <duration> [reason]
        val tempIpBanNode = Commands.literal("tempipban")
            .requires { it.sender.hasPermission("obsidian.command.ipban") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("target", StringArgumentType.word()).suggests { ctx, b ->
                    CommandHelper.suggestOnlinePlayers(ctx.source.sender, b.remaining).forEach(b::suggest)
                    b.buildFuture()
                }.then(
                    Commands.argument("duration", StringArgumentType.word()).executes { ctx ->
                        val target = StringArgumentType.getString(ctx, "target")
                        val dur = StringArgumentType.getString(ctx, "duration")
                        if (DurationParser.parseMillis(dur) == null) {
                            context.locale.send(ctx.source.sender, "general.invalid-duration", "input" to dur)
                            return@executes 0
                        }
                        executeBan(ctx.source.sender, target, dur, true)
                        Command.SINGLE_SUCCESS
                    }.then(
                        Commands.argument("reason", StringArgumentType.greedyString()).executes { ctx ->
                            val target = StringArgumentType.getString(ctx, "target")
                            val dur = StringArgumentType.getString(ctx, "duration")
                            val reason = StringArgumentType.getString(ctx, "reason")
                            if (DurationParser.parseMillis(dur) == null) {
                                context.locale.send(ctx.source.sender, "general.invalid-duration", "input" to dur)
                                return@executes 0
                            }
                            executeBan(ctx.source.sender, target, "$dur $reason", true)
                            Command.SINGLE_SUCCESS
                        }
                    )
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            tempIpBanNode,
            "Temporarily ban an IP address or player IP",
            emptyList()
        )

        // /editwarnings <player> [clear]
        val editWarningsNode = Commands.literal("editwarnings")
            .requires { it.sender.hasPermission("obsidian.command.warnings") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("target", StringArgumentType.word()).suggests { ctx, b ->
                    CommandHelper.suggestOnlinePlayers(ctx.source.sender, b.remaining).forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val targetName = StringArgumentType.getString(ctx, "target")
                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                        val id = moderationService.resolveTarget(targetName) ?: return@dispatchAsync null
                        val uuid = id.uuid ?: return@dispatchAsync null
                        id.name to moderationService.getActiveWarnings(uuid)
                    }) { pair ->
                        if (pair == null) {
                            context.locale.send(ctx.source.sender, "general.player-not-found", "player" to targetName)
                        } else {
                            context.locale.sendRaw(
                                ctx.source.sender,
                                "moderation.warnings-header",
                                "target" to pair.first,
                                "count" to pair.second.size
                            )
                            pair.second.forEachIndexed { idx, rec ->
                                ctx.source.sender.sendMessage(
                                    TextFormatter.format("<gray>[${idx + 1}] <white>${rec.reason}</white> (${rec.actorName})</gray>")
                                )
                            }
                        }
                    }
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.literal("clear").executes { ctx ->
                        val targetName = StringArgumentType.getString(ctx, "target")
                        CommandHelper.dispatchAsync(context, ctx.source.sender, {
                            val id = moderationService.resolveTarget(targetName) ?: return@dispatchAsync -1
                            val uuid = id.uuid ?: return@dispatchAsync -1
                            moderationService.clearWarnings(uuid)
                        }) { cleared ->
                            if (cleared < 0) context.locale.send(
                                ctx.source.sender,
                                "general.player-not-found",
                                "player" to targetName
                            )
                            else context.locale.send(
                                ctx.source.sender,
                                "moderation.warnings-cleared",
                                "target" to targetName,
                                "count" to cleared
                            )
                        }
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, editWarningsNode, "Inspect or clear player warnings", emptyList())
    }

    private fun registerInvRemoveAllAndAfkCheck(registrar: Commands) {
        // /invremoveall confirmed
        val invRemoveAllNode = Commands.literal("invremoveall")
            .requires { it.sender.hasPermission("obsidian.command.invremove") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                context.locale.send(ctx.source.sender, "moderation.invremoveall-confirm")
                Command.SINGLE_SUCCESS
            }.then(
                Commands.literal("confirmed").executes { ctx ->
                    val table = context.database.table("saved_inventories")
                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                        context.database.query { conn ->
                            conn.createStatement().use { it.executeUpdate("DELETE FROM `$table`;") }
                        }
                    }) { count ->
                        context.locale.send(ctx.source.sender, "moderation.invremoveall-done", "count" to count)
                    }
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            invRemoveAllNode,
            "Delete all saved inventory snapshots",
            emptyList()
        )

        // /afkcheck <player|all>
        val afkCheckNode = Commands.literal("afkcheck")
            .requires { it.sender.hasPermission("obsidian.command.afk") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx -> showAllAfk(ctx.source.sender) }
            .then(
                Commands.argument("target", StringArgumentType.word()).suggests { ctx, b ->
                    listOf("all").plus(CommandHelper.suggestOnlinePlayers(ctx.source.sender, b.remaining))
                        .filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val q = StringArgumentType.getString(ctx, "target")
                    if (q.equals("all", true)) {
                        showAllAfk(ctx.source.sender)
                    } else {
                        val target = Bukkit.getPlayerExact(q) ?: Bukkit.getPlayer(q) ?: run {
                            context.locale.send(ctx.source.sender, "general.player-not-found", "player" to q)
                            return@executes 0
                        }
                        val afk = context.getService<AfkService>()
                        val isAfk = afk?.isAfk(target.uniqueId) == true
                        val dur = if (isAfk) {
                            context.locale.formatDuration(afk.getAfkForMillis(target.uniqueId) ?: 0L)
                        } else {
                            context.locale.formatDuration(0L)
                        }
                        context.locale.send(
                            ctx.source.sender,
                            "moderation.afkcheck-single",
                            "player" to target.name,
                            "state" to context.locale.raw(if (isAfk) "moderation.state-afk" else "moderation.state-active"),
                            "time" to dur,
                        )
                        Command.SINGLE_SUCCESS
                    }
                }
            ).build()
        registrar.register(context.plugin.pluginMeta, afkCheckNode, "Check AFK status of players", emptyList())
    }

    private fun showAllAfk(sender: CommandSender): Int {
        val afk = context.getService<AfkService>()
        val afkPlayers = Bukkit.getOnlinePlayers().filter { afk?.isAfk(it.uniqueId) == true }
        context.locale.sendRaw(sender, "moderation.afkcheck-all-header", "count" to afkPlayers.size)
        for (p in afkPlayers) {
            val dur = context.locale.formatDuration(afk!!.getAfkForMillis(p.uniqueId))
            sender.sendMessage(TextFormatter.format("<gray>- <white>${p.name}</white>: <yellow>$dur</yellow></gray>"))
        }
        return Command.SINGLE_SUCCESS
    }

    private fun registerStatsEdit(registrar: Commands) {
        // /statsedit <player> <add|take|set> <statistic> <amount>
        val statsEditNode = Commands.literal("statsedit")
            .requires { it.sender.hasPermission("obsidian.command.statsedit") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("target", ArgumentTypes.player()).then(
                    Commands.argument("action", StringArgumentType.word()).suggests { _, b ->
                        listOf("add", "take", "set").filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                        b.buildFuture()
                    }.then(
                        Commands.argument("statistic", StringArgumentType.word()).suggests { _, b ->
                            Statistic.entries.filter { it.type == Statistic.Type.UNTYPED }
                                .map { it.name.lowercase() }
                                .filter { it.startsWith(b.remaining, true) }
                                .take(30).forEach(b::suggest)
                            b.buildFuture()
                        }.then(
                            Commands.argument("amount", IntegerArgumentType.integer(0)).executes { ctx ->
                                val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                    .resolve(ctx.source).firstOrNull() ?: return@executes 0
                                val action = StringArgumentType.getString(ctx, "action").lowercase()
                                val statRaw = StringArgumentType.getString(ctx, "statistic")
                                val amount = IntegerArgumentType.getInteger(ctx, "amount")
                                val stat = Statistic.entries.firstOrNull {
                                    it.type == Statistic.Type.UNTYPED && it.name.equals(statRaw, true)
                                } ?: run {
                                    context.locale.send(
                                        ctx.source.sender,
                                        "moderation.statsedit-invalid",
                                        "stat" to statRaw
                                    )
                                    return@executes 0
                                }
                                context.scheduler.runForEntity(target) {
                                    val cur = target.getStatistic(stat)
                                    val next = when (action) {
                                        "add" -> cur + amount
                                        "take" -> (cur - amount).coerceAtLeast(0)
                                        else -> amount
                                    }
                                    target.setStatistic(stat, next)
                                    context.locale.send(
                                        ctx.source.sender,
                                        "moderation.statsedit-done",
                                        "target" to target.name,
                                        "stat" to stat.name.lowercase(),
                                        "value" to next,
                                    )
                                }
                                Command.SINGLE_SUCCESS
                            }
                        )
                    )
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            statsEditNode,
            "Modify a player's vanilla statistics",
            emptyList()
        )
    }

    private fun registerDbMaintenanceCommands(registrar: Commands) {
        // /removeuser <uuid|duplicates>
        val removeUserNode = Commands.literal("removeuser")
            .requires { it.sender.hasPermission("obsidian.command.removeuser") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.literal("duplicates").executes { ctx ->
                    val usersTable = context.database.table("users")
                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                        context.database.query { conn ->
                            conn.createStatement().use { st ->
                                st.executeUpdate(
                                    """
                                    DELETE FROM `$usersTable`
                                    WHERE `uuid` NOT IN (
                                        SELECT `uuid` FROM (
                                            SELECT `uuid`, MAX(`last_login`) AS mx
                                            FROM `$usersTable`
                                            GROUP BY LOWER(`username`)
                                        )
                                    );
                                    """.trimIndent()
                                )
                            }
                        }
                    }) { deleted ->
                        context.locale.send(ctx.source.sender, "moderation.removeuser-duplicates", "count" to deleted)
                    }
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.argument("uuid", StringArgumentType.word()).executes { ctx ->
                    val raw = StringArgumentType.getString(ctx, "uuid")
                    val uuid = runCatching { UUID.fromString(raw) }.getOrNull() ?: run {
                        context.locale.send(ctx.source.sender, "general.player-not-found", "player" to raw)
                        return@executes 0
                    }
                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                        context.database.query { conn ->
                            var total = 0
                            for ((tbl, col) in listOf(
                                "users" to "uuid",
                                "homes" to "owner_uuid",
                                "economy" to "uuid",
                                "playtime" to "uuid",
                                "chat_profiles" to "uuid",
                                "player_meta" to "uuid",
                                "player_options" to "uuid",
                            )) {
                                conn.prepareStatement("DELETE FROM `${context.database.table(tbl)}` WHERE `$col` = ?;")
                                    .use { ps ->
                                        ps.setString(1, uuid.toString())
                                        total += ps.executeUpdate()
                                    }
                            }
                            total
                        }
                    }) { rows ->
                        context.locale.send(
                            ctx.source.sender,
                            "moderation.removeuser-done",
                            "uuid" to uuid.toString(),
                            "rows" to rows
                        )
                    }
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            removeUserNode,
            "Remove a user's stored records or duplicate usernames",
            emptyList()
        )

        // /switchplayerdata <srcUuidOrName> <dstUuidOrName>
        val switchDataNode = Commands.literal("switchplayerdata")
            .requires { it.sender.hasPermission("obsidian.command.switchplayerdata") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("source", StringArgumentType.word()).then(
                    Commands.argument("target", StringArgumentType.word()).executes { ctx ->
                        val srcQuery = StringArgumentType.getString(ctx, "source")
                        val dstQuery = StringArgumentType.getString(ctx, "target")
                        CommandHelper.dispatchAsync(context, ctx.source.sender, {
                            val srcId = moderationService.resolveTarget(srcQuery) ?: return@dispatchAsync -1
                            val dstId = moderationService.resolveTarget(dstQuery) ?: return@dispatchAsync -2
                            val srcUuid = srcId.uuid ?: return@dispatchAsync -1
                            val dstUuid = dstId.uuid ?: return@dispatchAsync -2
                            context.database.query { conn ->
                                var moved = 0
                                val tmp = "TEMP_${UUID.randomUUID()}"
                                val pairs = listOf(
                                    "homes" to "owner_uuid",
                                    "economy" to "uuid",
                                    "playtime" to "uuid",
                                    "player_meta" to "uuid",
                                )
                                for ((tbl, col) in pairs) {
                                    val physical = context.database.table(tbl)
                                    conn.prepareStatement("UPDATE `$physical` SET `$col` = ? WHERE `$col` = ?;")
                                        .use { ps ->
                                            ps.setString(1, tmp)
                                            ps.setString(2, srcUuid.toString())
                                            moved += ps.executeUpdate()
                                        }
                                    conn.prepareStatement("UPDATE `$physical` SET `$col` = ? WHERE `$col` = ?;")
                                        .use { ps ->
                                            ps.setString(1, srcUuid.toString())
                                            ps.setString(2, dstUuid.toString())
                                            moved += ps.executeUpdate()
                                        }
                                    conn.prepareStatement("UPDATE `$physical` SET `$col` = ? WHERE `$col` = ?;")
                                        .use { ps ->
                                            ps.setString(1, dstUuid.toString())
                                            ps.setString(2, tmp)
                                            moved += ps.executeUpdate()
                                        }
                                }
                                moved
                            }
                        }) { res ->
                            when (res) {
                                -1 -> context.locale.send(
                                    ctx.source.sender,
                                    "general.player-not-found",
                                    "player" to srcQuery
                                )

                                -2 -> context.locale.send(
                                    ctx.source.sender,
                                    "general.player-not-found",
                                    "player" to dstQuery
                                )

                                else -> context.locale.send(
                                    ctx.source.sender,
                                    "moderation.switchdata-done",
                                    "source" to srcQuery,
                                    "target" to dstQuery,
                                    "rows" to res,
                                )
                            }
                        }
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            switchDataNode,
            "Swap persisted player data between two players",
            emptyList()
        )

        // /resetdbfields <back_location|death_location|god_mode|fly_mode>
        val resetFieldsNode = Commands.literal("resetdbfields")
            .requires { it.sender.hasPermission("obsidian.command.resetdbfields") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("column", StringArgumentType.word()).suggests { _, b ->
                    listOf("back_location", "death_location", "god_mode", "fly_mode")
                        .filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val col = StringArgumentType.getString(ctx, "column").lowercase()
                    val sqlExpr = when (col) {
                        "back_location" -> "`back_location` = NULL"
                        "death_location" -> "`death_location` = NULL"
                        "god_mode" -> "`god_mode` = FALSE"
                        "fly_mode" -> "`fly_mode` = FALSE"
                        else -> null
                    } ?: run {
                        context.locale.send(ctx.source.sender, "moderation.resetdbfields-invalid", "column" to col)
                        return@executes 0
                    }
                    val table = context.database.table("users")
                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                        context.database.query { conn ->
                            conn.createStatement().use { it.executeUpdate("UPDATE `$table` SET $sqlExpr;") }
                        }
                    }) { rows ->
                        context.locale.send(
                            ctx.source.sender,
                            "moderation.resetdbfields-done",
                            "column" to col,
                            "rows" to rows
                        )
                    }
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            resetFieldsNode,
            "Reset a specific column on the users table",
            emptyList()
        )

        // /importoldusers
        val importOldUsersNode = Commands.literal("importoldusers")
            .requires { it.sender.hasPermission("obsidian.command.importoldusers") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val mainWorld = Bukkit.getWorlds().firstOrNull() ?: return@executes 0
                val playerDataDir = File(mainWorld.worldFolder, "playerdata")
                CommandHelper.dispatchAsync(context, ctx.source.sender, {
                    val files = playerDataDir.listFiles { f -> f.extension.equals("dat", true) } ?: emptyArray()
                    val batch = mutableListOf<UserProfile>()
                    for (file in files) {
                        val uuid = runCatching { UUID.fromString(file.nameWithoutExtension) }.getOrNull() ?: continue
                        if (context.userRepository.findByUuid(uuid) != null) continue
                        val off = Bukkit.getOfflinePlayer(uuid)
                        val name = off.name ?: uuid.toString().take(8)
                        batch.add(UserProfile(uuid = uuid, username = name, lastLogin = off.lastSeen))
                    }
                    if (batch.isNotEmpty()) context.userRepository.upsertAll(batch)
                    batch.size
                }) { imported ->
                    context.locale.send(ctx.source.sender, "moderation.importoldusers-done", "count" to imported)
                }
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            importOldUsersNode,
            "Seed users table from world playerdata/*.dat files",
            emptyList()
        )

        // /purge [days|stop]
        val purgeNode = Commands.literal("purge")
            .requires { it.sender.hasPermission("obsidian.command.purge") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.literal("stop").executes { ctx ->
                    purgeCancelled.set(true)
                    context.locale.send(ctx.source.sender, "moderation.purge-stopped")
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.argument("days", IntegerArgumentType.integer(7, 3650)).executes { ctx ->
                    val days = IntegerArgumentType.getInteger(ctx, "days")
                    val cutoff = System.currentTimeMillis() - days * 86_400_000L
                    purgeCancelled.set(false)
                    val usersTable = context.database.table("users")
                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                        if (purgeCancelled.get()) return@dispatchAsync 0
                        context.database.query { conn ->
                            conn.prepareStatement("DELETE FROM `$usersTable` WHERE `last_login` > 0 AND `last_login` < ?;")
                                .use { ps ->
                                    ps.setLong(1, cutoff)
                                    ps.executeUpdate()
                                }
                        }
                    }) { deleted ->
                        context.locale.send(
                            ctx.source.sender,
                            "moderation.purge-done",
                            "days" to days,
                            "count" to deleted
                        )
                    }
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            purgeNode,
            "Purge inactive user records older than N days",
            emptyList()
        )
    }
}
