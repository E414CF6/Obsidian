package obsidian.modules.utility

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.FloatArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.command.brigadier.argument.ArgumentTypes
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver
import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import net.kyori.adventure.text.Component
import obsidian.core.ObsidianContext
import obsidian.core.command.CommandHelper
import obsidian.core.text.TextFormatter
import obsidian.core.user.PlayerOption
import obsidian.modules.chat.CustomTextService
import obsidian.modules.moderation.ModerationService
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.command.CommandSender
import org.bukkit.entity.*
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.MerchantRecipe
import org.bukkit.inventory.meta.BookMeta

/**
 * Registers Wave 3 utility, entity, NBT/PDC, skin, pet, and usermeta commands for [UtilityModule].
 */
internal class UtilityExpandedCommands(
    private val context: ObsidianContext,
    private val skinService: SkinService,
    private val playerMetaService: PlayerMetaService,
) {

    fun registerAll(registrar: Commands) {
        registerAirAndFallDistance(registrar)
        registerKillAndClearEnder(registrar)
        registerServerPlayerListsAndPing(registrar)
        registerShootSpawnMerchant(registrar)
        registerPetsAndItemFrames(registrar)
        registerNbtAndBook(registrar)
        registerSkinAndUserMeta(registrar)
    }

    private fun registerAirAndFallDistance(registrar: Commands) {
        // /air <amount> [player]
        val airNode = Commands.literal("air")
            .requires { it.sender.hasPermission("obsidian.command.air") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("amount", IntegerArgumentType.integer(0, 600)).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val amt = IntegerArgumentType.getInteger(ctx, "amount")
                    context.scheduler.runForEntity(player) { player.remainingAir = amt }
                    context.locale.send(player, "utility.air-set", "target" to player.name, "amount" to amt)
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.argument("target", ArgumentTypes.player())
                        .requires { it.sender.hasPermission("obsidian.command.air.others") || it.sender.hasPermission("obsidian.admin") }
                        .executes { ctx ->
                            val amt = IntegerArgumentType.getInteger(ctx, "amount")
                            val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                .resolve(ctx.source).firstOrNull() ?: return@executes 0
                            context.scheduler.runForEntity(target) { target.remainingAir = amt }
                            context.locale.send(
                                ctx.source.sender,
                                "utility.air-set",
                                "target" to target.name,
                                "amount" to amt
                            )
                            Command.SINGLE_SUCCESS
                        }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, airNode, "Set player remaining air ticks", emptyList())

        // /falldistance <amount> [player]
        val fallNode = Commands.literal("falldistance")
            .requires { it.sender.hasPermission("obsidian.command.falldistance") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("amount", FloatArgumentType.floatArg(0f, 1000f)).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val amt = FloatArgumentType.getFloat(ctx, "amount")
                    context.scheduler.runForEntity(player) { player.fallDistance = amt }
                    context.locale.send(player, "utility.falldistance-set", "target" to player.name, "amount" to amt)
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.argument("target", ArgumentTypes.player())
                        .requires {
                            it.sender.hasPermission("obsidian.command.falldistance.others") || it.sender.hasPermission(
                                "obsidian.admin"
                            )
                        }
                        .executes { ctx ->
                            val amt = FloatArgumentType.getFloat(ctx, "amount")
                            val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                .resolve(ctx.source).firstOrNull() ?: return@executes 0
                            context.scheduler.runForEntity(target) { target.fallDistance = amt }
                            context.locale.send(
                                ctx.source.sender,
                                "utility.falldistance-set",
                                "target" to target.name,
                                "amount" to amt
                            )
                            Command.SINGLE_SUCCESS
                        }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, fallNode, "Set player fall distance", emptyList())
    }

    private fun registerKillAndClearEnder(registrar: Commands) {
        // /kill [player] [flags]
        val killNode = Commands.literal("kill")
            .requires { it.sender.hasPermission("obsidian.command.kill") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                context.scheduler.runForEntity(player) { player.health = 0.0 }
                context.locale.send(player, "utility.killed", "target" to player.name)
                Command.SINGLE_SUCCESS
            }.then(
                Commands.argument("target", ArgumentTypes.player())
                    .requires { it.sender.hasPermission("obsidian.command.kill.others") || it.sender.hasPermission("obsidian.admin") }
                    .executes { ctx ->
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        executeKill(ctx.source.sender, target, lightning = false)
                    }.then(
                        Commands.argument("flags", StringArgumentType.greedyString()).executes { ctx ->
                            val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                .resolve(ctx.source).firstOrNull() ?: return@executes 0
                            val flags = StringArgumentType.getString(ctx, "flags")
                            executeKill(ctx.source.sender, target, lightning = flags.contains("-lightning", true))
                        }
                    )
            ).build()
        registrar.register(context.plugin.pluginMeta, killNode, "Kill yourself or a target player", emptyList())

        // /clearender [player]
        val clearEnderNode = Commands.literal("clearender")
            .requires { it.sender.hasPermission("obsidian.command.clearender") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                context.scheduler.runForEntity(player) { player.enderChest.clear() }
                context.locale.send(player, "utility.clearender-done", "target" to player.name)
                Command.SINGLE_SUCCESS
            }.then(
                Commands.argument("target", ArgumentTypes.player())
                    .requires {
                        it.sender.hasPermission("obsidian.command.clearender.others") || it.sender.hasPermission(
                            "obsidian.admin"
                        )
                    }
                    .executes { ctx ->
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        context.scheduler.runForEntity(target) { target.enderChest.clear() }
                        context.locale.send(ctx.source.sender, "utility.clearender-done", "target" to target.name)
                        Command.SINGLE_SUCCESS
                    }
            ).build()
        registrar.register(context.plugin.pluginMeta, clearEnderNode, "Clear player's ender chest", emptyList())

        // /checkexp [player]
        val checkExpNode = Commands.literal("checkexp")
            .requires { it.sender.hasPermission("obsidian.command.exp") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                context.locale.send(
                    player,
                    "utility.exp-check",
                    "target" to player.name,
                    "level" to player.level,
                    "total" to player.totalExperience,
                )
                Command.SINGLE_SUCCESS
            }.then(
                Commands.argument("target", ArgumentTypes.player())
                    .requires { it.sender.hasPermission("obsidian.command.exp.others") || it.sender.hasPermission("obsidian.admin") }
                    .executes { ctx ->
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        context.locale.send(
                            ctx.source.sender,
                            "utility.exp-check",
                            "target" to target.name,
                            "level" to target.level,
                            "total" to target.totalExperience,
                        )
                        Command.SINGLE_SUCCESS
                    }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            checkExpNode,
            "Check player experience level and total XP",
            emptyList()
        )
    }

    private fun executeKill(sender: CommandSender, target: Player, lightning: Boolean): Int {
        context.scheduler.runForEntity(target) {
            if (lightning) target.world.strikeLightningEffect(target.location)
            target.health = 0.0
        }
        context.locale.send(sender, "utility.killed", "target" to target.name)
        return Command.SINGLE_SUCCESS
    }

    private fun registerServerPlayerListsAndPing(registrar: Commands) {
        // /ping [player]
        val pingNode = Commands.literal("ping")
            .requires { it.sender.hasPermission("obsidian.command.ping") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                context.locale.send(player, "utility.ping-self", "ping" to player.ping)
                Command.SINGLE_SUCCESS
            }.then(
                Commands.argument("target", ArgumentTypes.player())
                    .requires { it.sender.hasPermission("obsidian.command.ping.others") || it.sender.hasPermission("obsidian.admin") }
                    .executes { ctx ->
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        context.locale.send(
                            ctx.source.sender,
                            "utility.ping-other",
                            "target" to target.name,
                            "ping" to target.ping
                        )
                        Command.SINGLE_SUCCESS
                    }
            ).build()
        registrar.register(context.plugin.pluginMeta, pingNode, "Show network latency (ping)", emptyList())

        // /list
        val listNode = Commands.literal("list")
            .requires { it.sender.hasPermission("obsidian.command.list") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val sender = ctx.source.sender
                val mod = context.getService<ModerationService>()
                val viewer = sender as? Player
                val visible = Bukkit.getOnlinePlayers().filter { p ->
                    mod == null || !mod.isVanished(p.uniqueId) || viewer == null || viewer.canSee(p)
                }.sortedBy { it.name.lowercase() }
                context.locale.sendRaw(
                    sender,
                    "utility.list-header",
                    "online" to visible.size,
                    "max" to Bukkit.getMaxPlayers(),
                )
                sender.sendMessage(TextFormatter.format("<gray>${visible.joinToString(", ") { it.name }}</gray>"))
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(context.plugin.pluginMeta, listNode, "Show online players", emptyList())

        // /oplist
        val opListNode = Commands.literal("oplist")
            .requires { it.sender.hasPermission("obsidian.command.oplist") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val sender = ctx.source.sender
                val ops = Bukkit.getOperators().mapNotNull { it.name }.sortedBy { it.lowercase() }
                context.locale.sendRaw(sender, "utility.oplist-header", "count" to ops.size)
                sender.sendMessage(TextFormatter.format("<gold>${ops.joinToString(", ").ifEmpty { "-" }}</gold>"))
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(context.plugin.pluginMeta, opListNode, "List all server operators", emptyList())

        // /lastonline [page]
        val lastOnlineNode = Commands.literal("lastonline")
            .requires { it.sender.hasPermission("obsidian.command.lastonline") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx -> sendLastOnline(ctx.source.sender, 1) }
            .then(
                Commands.argument("page", IntegerArgumentType.integer(1)).executes { ctx ->
                    sendLastOnline(ctx.source.sender, IntegerArgumentType.getInteger(ctx, "page"))
                }
            ).build()
        registrar.register(context.plugin.pluginMeta, lastOnlineNode, "Show recently online players", emptyList())
    }

    private fun sendLastOnline(sender: CommandSender, page: Int): Int {
        val now = System.currentTimeMillis()
        val players = Bukkit.getOfflinePlayers()
            .filter { !it.name.isNullOrBlank() && it.lastSeen > 0L }
            .sortedByDescending { it.lastSeen }
        val pageSize = 10
        val start = ((page - 1) * pageSize).coerceAtLeast(0)
        val slice = players.drop(start).take(pageSize)
        context.locale.sendRaw(sender, "utility.lastonline-header", "page" to page, "total" to players.size)
        for (off in slice) {
            val ago = if (off.isOnline) {
                context.locale.raw("moderation.state-online")
            } else {
                context.locale.formatDuration(now - off.lastSeen)
            }
            sender.sendMessage(TextFormatter.format("<gray>- <white>${off.name}</white>: <aqua>$ago</aqua></gray>"))
        }
        return Command.SINGLE_SUCCESS
    }

    private fun registerShootSpawnMerchant(registrar: Commands) {
        val projectiles = listOf(
            "arrow",
            "spectral_arrow",
            "fireball",
            "small_fireball",
            "snowball",
            "egg",
            "ender_pearl",
            "wind_charge",
            "trident",
            "wither_skull"
        )
        // /shoot <type> [speed] [player]
        val shootNode = Commands.literal("shoot")
            .requires { it.sender.hasPermission("obsidian.command.shoot") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("type", StringArgumentType.word()).suggests { _, b ->
                    projectiles.filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    launchProjectile(ctx.source.sender, player, StringArgumentType.getString(ctx, "type"), 1.5)
                }.then(
                    Commands.argument("speed", DoubleArgumentType.doubleArg(0.1, 10.0)).executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        launchProjectile(
                            ctx.source.sender,
                            player,
                            StringArgumentType.getString(ctx, "type"),
                            DoubleArgumentType.getDouble(ctx, "speed"),
                        )
                    }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, shootNode, "Launch a projectile from a player", emptyList())

        // /spawnmob <entityType> [amount]
        val spawnMobNode = Commands.literal("spawnmob")
            .requires { it.sender.hasPermission("obsidian.command.spawnmob") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("entity", StringArgumentType.word()).suggests { _, b ->
                    EntityType.entries.filter { it.isSpawnable && it.isAlive }
                        .map { it.name.lowercase() }
                        .filter { it.startsWith(b.remaining, true) }
                        .take(30).forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    spawnEntities(player, StringArgumentType.getString(ctx, "entity"), 1)
                }.then(
                    Commands.argument("amount", IntegerArgumentType.integer(1, 50)).executes { ctx ->
                        val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                        spawnEntities(
                            player,
                            StringArgumentType.getString(ctx, "entity"),
                            IntegerArgumentType.getInteger(ctx, "amount"),
                        )
                    }
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            spawnMobNode,
            "Spawn entities at your targeted location",
            emptyList()
        )

        // /merchant [profession] [player]
        val profRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.VILLAGER_PROFESSION)
        val merchantNode = Commands.literal("merchant")
            .requires { it.sender.hasPermission("obsidian.command.merchant") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                openVirtualMerchant(player, "librarian")
            }.then(
                Commands.argument("profession", StringArgumentType.word()).suggests { _, b ->
                    profRegistry.map { it.key().value() }.filter { it.startsWith(b.remaining, true) }
                        .forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    openVirtualMerchant(player, StringArgumentType.getString(ctx, "profession"))
                }.then(
                    Commands.argument("target", ArgumentTypes.player())
                        .requires {
                            it.sender.hasPermission("obsidian.command.merchant.others") || it.sender.hasPermission(
                                "obsidian.admin"
                            )
                        }
                        .executes { ctx ->
                            val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                .resolve(ctx.source).firstOrNull() ?: return@executes 0
                            openVirtualMerchant(target, StringArgumentType.getString(ctx, "profession"))
                        }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, merchantNode, "Open a virtual villager trade window", emptyList())
    }

    private fun launchProjectile(sender: CommandSender, shooter: Player, rawType: String, speed: Double): Int {
        val projClass: Class<out Projectile> = when (rawType.lowercase()) {
            "arrow" -> Arrow::class.java
            "spectral_arrow", "spectral" -> SpectralArrow::class.java
            "fireball" -> Fireball::class.java
            "small_fireball" -> SmallFireball::class.java
            "snowball" -> Snowball::class.java
            "egg" -> Egg::class.java
            "ender_pearl", "pearl" -> EnderPearl::class.java
            "wind_charge", "wind" -> WindCharge::class.java
            "trident" -> Trident::class.java
            "wither_skull", "skull" -> WitherSkull::class.java
            else -> {
                context.locale.send(sender, "utility.shoot-invalid", "type" to rawType)
                return 0
            }
        }
        context.scheduler.runForEntity(shooter) {
            val proj = shooter.launchProjectile(projClass)
            proj.velocity = shooter.location.direction.normalize().multiply(speed)
        }
        context.locale.send(sender, "utility.shoot-done", "type" to rawType.lowercase())
        return Command.SINGLE_SUCCESS
    }

    private fun spawnEntities(player: Player, rawType: String, amount: Int): Int {
        val type = EntityType.entries.firstOrNull {
            it.name.equals(rawType, true) && it.isSpawnable
        } ?: run {
            context.locale.send(player, "utility.spawnmob-invalid", "entity" to rawType)
            return 0
        }
        val targetBlock = player.getTargetBlockExact(32)
        val loc = targetBlock?.getRelative(0, 1, 0)?.location ?: player.location
        context.scheduler.runAtLocation(loc) {
            repeat(amount) {
                loc.world?.spawnEntity(loc, type)
            }
        }
        context.locale.send(player, "utility.spawnmob-done", "amount" to amount, "entity" to type.name.lowercase())
        return Command.SINGLE_SUCCESS
    }

    private fun openVirtualMerchant(target: Player, rawProf: String): Int {
        val merchant = Bukkit.createMerchant(TextFormatter.format("<gold>Merchant (${rawProf.lowercase()})</gold>"))
        val recipes = when (rawProf.lowercase()) {
            "armorer", "weaponsmith", "toolsmith" -> listOf(
                MerchantRecipe(ItemStack(Material.DIAMOND_SWORD), 16).apply {
                    addIngredient(ItemStack(Material.EMERALD, 12))
                },
                MerchantRecipe(ItemStack(Material.IRON_PICKAXE), 16).apply {
                    addIngredient(ItemStack(Material.EMERALD, 4))
                },
            )

            "farmer", "butcher" -> listOf(
                MerchantRecipe(ItemStack(Material.GOLDEN_CARROT, 4), 32).apply {
                    addIngredient(ItemStack(Material.EMERALD, 2))
                },
                MerchantRecipe(ItemStack(Material.BREAD, 6), 32).apply {
                    addIngredient(ItemStack(Material.EMERALD, 1))
                },
            )

            else -> listOf(
                MerchantRecipe(ItemStack(Material.NAME_TAG), 12).apply {
                    addIngredient(ItemStack(Material.EMERALD, 8))
                },
                MerchantRecipe(ItemStack(Material.EXPERIENCE_BOTTLE, 4), 32).apply {
                    addIngredient(ItemStack(Material.EMERALD, 3))
                },
            )
        }
        merchant.recipes = recipes
        context.scheduler.runForEntity(target) {
            target.openMerchant(merchant, true)
        }
        return Command.SINGLE_SUCCESS
    }

    private fun registerPetsAndItemFrames(registrar: Commands) {
        // /giftpet <player>
        val giftPetNode = Commands.literal("giftpet")
            .requires { it.sender.hasPermission("obsidian.command.giftpet") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("target", ArgumentTypes.player()).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val recipient = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                        .resolve(ctx.source).firstOrNull() ?: return@executes 0
                    if (!context.playerOptions.isEnabled(recipient, PlayerOption.RECEIVE_PETS)) {
                        context.locale.send(player, "utility.pet-recipient-disabled", "target" to recipient.name)
                        return@executes 0
                    }
                    val tameable = findTargetedTameable(player) ?: run {
                        context.locale.send(player, "utility.pet-not-found")
                        return@executes 0
                    }
                    if (tameable.ownerUniqueId != player.uniqueId && !player.hasPermission("obsidian.admin")) {
                        context.locale.send(player, "utility.pet-not-owner")
                        return@executes 0
                    }
                    tameable.owner = recipient
                    context.locale.send(player, "utility.pet-gifted", "target" to recipient.name)
                    context.locale.send(recipient, "utility.pet-received", "sender" to player.name)
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            giftPetNode,
            "Transfer your targeted tamed pet to another player",
            emptyList()
        )

        // /releasepet
        val releasePetNode = Commands.literal("releasepet")
            .requires { it.sender.hasPermission("obsidian.command.releasepet") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                val tameable = findTargetedTameable(player) ?: run {
                    context.locale.send(player, "utility.pet-not-found")
                    return@executes 0
                }
                if (tameable.ownerUniqueId != player.uniqueId && !player.hasPermission("obsidian.admin")) {
                    context.locale.send(player, "utility.pet-not-owner")
                    return@executes 0
                }
                tameable.isTamed = false
                tameable.owner = null
                context.locale.send(player, "utility.pet-released")
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            releasePetNode,
            "Untame and release your targeted pet",
            emptyList()
        )

        // /itemframe <invisible|fixed|invulnerable|all>
        val itemFrameNode = Commands.literal("itemframe")
            .requires { it.sender.hasPermission("obsidian.command.itemframe") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("mode", StringArgumentType.word()).suggests { _, b ->
                    listOf("invisible", "fixed", "invulnerable", "all").filter { it.startsWith(b.remaining, true) }
                        .forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val mode = StringArgumentType.getString(ctx, "mode").lowercase()
                    val frames = findTargetOrNearbyFrames(player)
                    if (frames.isEmpty()) {
                        context.locale.send(player, "utility.itemframe-none")
                        return@executes 0
                    }
                    for (frame in frames) {
                        when (mode) {
                            "invisible" -> frame.isVisible = !frame.isVisible
                            "fixed" -> frame.isFixed = !frame.isFixed
                            "invulnerable" -> frame.isInvulnerable = !frame.isInvulnerable
                            "all" -> {
                                val nextInv = frame.isVisible
                                frame.isVisible = !nextInv
                                frame.isFixed = nextInv
                                frame.isInvulnerable = nextInv
                            }

                            else -> {
                                context.locale.send(player, "utility.itemframe-invalid", "mode" to mode)
                                return@executes 0
                            }
                        }
                    }
                    context.locale.send(player, "utility.itemframe-updated", "count" to frames.size, "mode" to mode)
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            itemFrameNode,
            "Toggle visibility, fixed, or invulnerable flags on item frames",
            emptyList()
        )
    }

    private fun findTargetedTameable(player: Player): Tameable? {
        val hit = player.rayTraceEntities(8)
        val direct = hit?.hitEntity as? Tameable
        if (direct != null && direct.isTamed) return direct
        return player.getNearbyEntities(5.0, 4.0, 5.0)
            .filterIsInstance<Tameable>()
            .firstOrNull { it.isTamed && it.ownerUniqueId == player.uniqueId }
    }

    private fun findTargetOrNearbyFrames(player: Player): List<ItemFrame> {
        val hit = player.rayTraceEntities(8)?.hitEntity as? ItemFrame
        if (hit != null) return listOf(hit)
        return player.getNearbyEntities(4.0, 4.0, 4.0).filterIsInstance<ItemFrame>()
    }

    private fun registerNbtAndBook(registrar: Commands) {
        // /itemnbt [player]
        val itemNbtNode = Commands.literal("itemnbt")
            .requires { it.sender.hasPermission("obsidian.command.itemnbt") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                sendItemNbt(ctx.source.sender, player)
            }.then(
                Commands.argument("target", ArgumentTypes.player())
                    .requires { it.sender.hasPermission("obsidian.command.itemnbt.others") || it.sender.hasPermission("obsidian.admin") }
                    .executes { ctx ->
                        val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                            .resolve(ctx.source).firstOrNull() ?: return@executes 0
                        sendItemNbt(ctx.source.sender, target)
                    }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            itemNbtNode,
            "Inspect held item components and PDC keys",
            emptyList()
        )

        // /blocknbt
        val blockNbtNode = Commands.literal("blocknbt")
            .requires { it.sender.hasPermission("obsidian.command.blocknbt") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                val block = player.getTargetBlockExact(20) ?: run {
                    context.locale.send(player, "world.no-target-block")
                    return@executes 0
                }
                val state = block.state
                val pdcKeys = (state as? org.bukkit.persistence.PersistentDataHolder)
                    ?.persistentDataContainer?.keys?.joinToString(", ") { it.asString() } ?: "none"
                context.locale.send(
                    player,
                    "utility.blocknbt-info",
                    "type" to block.type.name.lowercase(),
                    "data" to block.blockData.asString,
                    "pdc" to pdcKeys.ifEmpty { "none" },
                )
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            blockNbtNode,
            "Inspect targeted block state and PDC data",
            emptyList()
        )

        // /entitynbt
        val entityNbtNode = Commands.literal("entitynbt")
            .requires { it.sender.hasPermission("obsidian.command.entitynbt") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                val entity = player.rayTraceEntities(16)?.hitEntity ?: player
                val pdcKeys =
                    entity.persistentDataContainer.keys.joinToString(", ") { it.asString() }.ifEmpty { "none" }
                context.locale.send(
                    player,
                    "utility.entitynbt-info",
                    "entity" to entity.type.name.lowercase(),
                    "uuid" to entity.uniqueId.toString(),
                    "pdc" to pdcKeys,
                )
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(
            context.plugin.pluginMeta,
            entityNbtNode,
            "Inspect targeted entity PDC and metadata",
            emptyList()
        )

        // /getbook <ctextName> [player]
        val getBookNode = Commands.literal("getbook")
            .requires { it.sender.hasPermission("obsidian.command.getbook") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("name", StringArgumentType.word()).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    giveBookFromCtext(ctx.source.sender, player, StringArgumentType.getString(ctx, "name"))
                }.then(
                    Commands.argument("target", ArgumentTypes.player())
                        .requires {
                            it.sender.hasPermission("obsidian.command.getbook.others") || it.sender.hasPermission(
                                "obsidian.admin"
                            )
                        }
                        .executes { ctx ->
                            val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                .resolve(ctx.source).firstOrNull() ?: return@executes 0
                            giveBookFromCtext(ctx.source.sender, target, StringArgumentType.getString(ctx, "name"))
                        }
                )
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            getBookNode,
            "Create a written book from a custom text entry",
            emptyList()
        )
    }

    private fun sendItemNbt(sender: CommandSender, holder: Player): Int {
        val item = holder.inventory.itemInMainHand
        if (item.type.isAir) {
            context.locale.send(sender, "utility.no-item-in-hand")
            return 0
        }
        val meta = item.itemMeta
        val pdc =
            meta?.persistentDataContainer?.keys?.joinToString(", ") { it.asString() }?.ifEmpty { "none" } ?: "none"
        val serialized = meta?.asComponentString ?: item.serialize().toString()
        context.locale.sendRaw(
            sender,
            "utility.itemnbt-info",
            "item" to item.type.key.asString(),
            "pdc" to pdc,
            "data" to serialized.take(500),
        )
        return Command.SINGLE_SUCCESS
    }

    private fun giveBookFromCtext(sender: CommandSender, target: Player, ctextName: String): Int {
        val ctextService = context.getService<CustomTextService>()
        val pages = ctextService?.getLines(ctextName)
        if (pages.isNullOrEmpty()) {
            context.locale.send(sender, "chat.ctext-not-found", "name" to ctextName)
            return 0
        }
        val book = ItemStack(Material.WRITTEN_BOOK)
        val meta = book.itemMeta as BookMeta
        meta.title(TextFormatter.format(ctextName))
        meta.author(Component.text("Obsidian"))
        val chunked = pages.chunked(12).map { chunk ->
            TextFormatter.format(chunk.joinToString("\n"))
        }
        meta.pages(chunked)
        book.itemMeta = meta
        context.scheduler.runForEntity(target) {
            val overflow = target.inventory.addItem(book)
            overflow.values.forEach { target.world.dropItemNaturally(target.location, it) }
        }
        context.locale.send(sender, "utility.getbook-given", "name" to ctextName, "target" to target.name)
        return Command.SINGLE_SUCCESS
    }

    private fun registerSkinAndUserMeta(registrar: Commands) {
        // /skin <name|off|update> [player]
        val skinNode = Commands.literal("skin")
            .requires { it.sender.hasPermission("obsidian.command.skin") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("skinName", StringArgumentType.word()).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val skinName = StringArgumentType.getString(ctx, "skinName")
                    skinService.applySkin(player, skinName) { ok ->
                        if (ok) context.locale.send(
                            player,
                            "utility.skin-applied",
                            "skin" to skinName,
                            "target" to player.name
                        )
                        else context.locale.send(player, "utility.skin-failed", "skin" to skinName)
                    }
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.argument("target", ArgumentTypes.player())
                        .requires { it.sender.hasPermission("obsidian.command.skin.others") || it.sender.hasPermission("obsidian.admin") }
                        .executes { ctx ->
                            val target = ctx.getArgument("target", PlayerSelectorArgumentResolver::class.java)
                                .resolve(ctx.source).firstOrNull() ?: return@executes 0
                            val skinName = StringArgumentType.getString(ctx, "skinName")
                            skinService.applySkin(target, skinName) { ok ->
                                if (ok) context.locale.send(
                                    ctx.source.sender,
                                    "utility.skin-applied",
                                    "skin" to skinName,
                                    "target" to target.name
                                )
                                else context.locale.send(ctx.source.sender, "utility.skin-failed", "skin" to skinName)
                            }
                            Command.SINGLE_SUCCESS
                        }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, skinNode, "Change or reset a player's skin", emptyList())

        // /usermeta <player> <list|clear|add <key> <value>|remove <key>|increment <key> <delta>>
        val userMetaNode = Commands.literal("usermeta")
            .requires { it.sender.hasPermission("obsidian.command.usermeta") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("player", StringArgumentType.word())
                    .suggests { ctx, b ->
                        CommandHelper.suggestOnlinePlayers(ctx.source.sender, b.remaining).forEach(b::suggest)
                        b.buildFuture()
                    }
                    .then(
                        Commands.literal("list").executes { ctx ->
                            val targetName = StringArgumentType.getString(ctx, "player")
                            CommandHelper.dispatchAsync(context, ctx.source.sender, {
                                val profile = context.users.findByName(targetName) ?: return@dispatchAsync null
                                profile.username to playerMetaService.getAll(profile.uuid)
                            }) { res ->
                                if (res == null) {
                                    context.locale.send(
                                        ctx.source.sender,
                                        "general.player-not-found",
                                        "player" to targetName
                                    )
                                } else {
                                    val (name, entries) = res
                                    context.locale.sendRaw(
                                        ctx.source.sender,
                                        "utility.usermeta-header",
                                        "target" to name,
                                        "count" to entries.size
                                    )
                                    entries.forEach { (k, v) ->
                                        ctx.source.sender.sendMessage(TextFormatter.format("<gray>- <aqua>$k</aqua>: <white>$v</white></gray>"))
                                    }
                                }
                            }
                            Command.SINGLE_SUCCESS
                        }
                    ).then(
                        Commands.literal("clear").executes { ctx ->
                            val targetName = StringArgumentType.getString(ctx, "player")
                            CommandHelper.dispatchAsync(context, ctx.source.sender, {
                                val profile = context.users.findByName(targetName) ?: return@dispatchAsync -1
                                playerMetaService.clear(profile.uuid)
                            }) { count ->
                                if (count < 0) context.locale.send(
                                    ctx.source.sender,
                                    "general.player-not-found",
                                    "player" to targetName
                                )
                                else context.locale.send(
                                    ctx.source.sender,
                                    "utility.usermeta-cleared",
                                    "target" to targetName,
                                    "count" to count
                                )
                            }
                            Command.SINGLE_SUCCESS
                        }
                    ).then(
                        Commands.literal("add").then(
                            Commands.argument("key", StringArgumentType.word()).then(
                                Commands.argument("value", StringArgumentType.greedyString()).executes { ctx ->
                                    val targetName = StringArgumentType.getString(ctx, "player")
                                    val key = StringArgumentType.getString(ctx, "key")
                                    val value = StringArgumentType.getString(ctx, "value")
                                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                                        val profile = context.users.findByName(targetName) ?: return@dispatchAsync false
                                        playerMetaService.set(profile.uuid, key, value)
                                        true
                                    }) { ok ->
                                        if (!ok) context.locale.send(
                                            ctx.source.sender,
                                            "general.player-not-found",
                                            "player" to targetName
                                        )
                                        else context.locale.send(
                                            ctx.source.sender,
                                            "utility.usermeta-set",
                                            "target" to targetName,
                                            "key" to key,
                                            "value" to value
                                        )
                                    }
                                    Command.SINGLE_SUCCESS
                                }
                            )
                        )
                    ).then(
                        Commands.literal("remove").then(
                            Commands.argument("key", StringArgumentType.word()).executes { ctx ->
                                val targetName = StringArgumentType.getString(ctx, "player")
                                val key = StringArgumentType.getString(ctx, "key")
                                CommandHelper.dispatchAsync(context, ctx.source.sender, {
                                    val profile = context.users.findByName(targetName) ?: return@dispatchAsync null
                                    playerMetaService.remove(profile.uuid, key)
                                }) { removed ->
                                    if (removed == null) context.locale.send(
                                        ctx.source.sender,
                                        "general.player-not-found",
                                        "player" to targetName
                                    )
                                    else context.locale.send(
                                        ctx.source.sender,
                                        "utility.usermeta-removed",
                                        "target" to targetName,
                                        "key" to key
                                    )
                                }
                                Command.SINGLE_SUCCESS
                            }
                        )
                    ).then(
                        Commands.literal("increment").then(
                            Commands.argument("key", StringArgumentType.word()).then(
                                Commands.argument("delta", DoubleArgumentType.doubleArg()).executes { ctx ->
                                    val targetName = StringArgumentType.getString(ctx, "player")
                                    val key = StringArgumentType.getString(ctx, "key")
                                    val delta = DoubleArgumentType.getDouble(ctx, "delta")
                                    CommandHelper.dispatchAsync(context, ctx.source.sender, {
                                        val profile = context.users.findByName(targetName) ?: return@dispatchAsync null
                                        playerMetaService.increment(profile.uuid, key, delta)
                                    }) { next ->
                                        if (next == null) context.locale.send(
                                            ctx.source.sender,
                                            "general.player-not-found",
                                            "player" to targetName
                                        )
                                        else context.locale.send(
                                            ctx.source.sender,
                                            "utility.usermeta-set",
                                            "target" to targetName,
                                            "key" to key,
                                            "value" to next.toString()
                                        )
                                    }
                                    Command.SINGLE_SUCCESS
                                }
                            )
                        )
                    )
            ).build()
        registrar.register(context.plugin.pluginMeta, userMetaNode, "Manage custom per-player metadata", emptyList())
    }
}
