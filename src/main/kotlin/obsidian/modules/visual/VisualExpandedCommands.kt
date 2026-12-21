package obsidian.modules.visual

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import io.papermc.paper.command.brigadier.Commands
import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import obsidian.core.ObsidianContext
import obsidian.core.command.CommandHelper
import obsidian.core.text.TextFormatter
import org.bukkit.Color
import org.bukkit.FireworkEffect
import org.bukkit.Particle
import org.bukkit.Registry
import org.bukkit.entity.Firework
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.PortalCreateEvent

/**
 * Registers Wave 4 visual commands (`/select`, `/hologrampages`, `/colorpicker`, `/colorlimits`,
 * `/emojipicker`, `/particlepicker`, `/firework`) and Nether portal creation filtering.
 */
internal class VisualExpandedCommands(
    private val context: ObsidianContext,
    private val selectionService: SelectionService,
    private val hologramService: HologramService,
) : Listener {

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPortalCreate(event: PortalCreateEvent) {
        val disabledWorlds = context.config.raw.getStringList("visual.disabled-nether-portals")
            .map { it.lowercase() }.toSet()
        if (event.world.name.lowercase() in disabledWorlds) {
            val actor = event.entity as? Player
            if (actor == null || (!actor.hasPermission("obsidian.portal.bypass") && !actor.hasPermission("obsidian.admin"))) {
                event.isCancelled = true
            }
        }
    }

    fun registerAll(registrar: Commands) {
        registerSelect(registrar)
        registerHologramPages(registrar)
        registerPickers(registrar)
        registerFirework(registrar)
        registerPoint(registrar)
    }

    private fun registerSelect(registrar: Commands) {
        val selectNode = Commands.literal("select")
            .requires { it.sender.hasPermission("obsidian.command.pos") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                val region = selectionService.getRegion(player)
                if (region == null) {
                    val wand = selectionService.toggleWand(player)
                    context.locale.send(player, "visual.wand-toggled", "state" to if (wand) "ON" else "OFF")
                } else {
                    selectionService.showParticles(player, region)
                    context.locale.send(
                        player,
                        "visual.selection-info",
                        "world" to region.worldName,
                        "dx" to region.widthX(),
                        "dy" to region.heightY(),
                        "dz" to region.lengthZ(),
                        "volume" to region.volume(),
                    )
                }
                Command.SINGLE_SUCCESS
            }.then(
                Commands.literal("pos1").executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val s = selectionService.setPos1(player, player.location) ?: return@executes 0
                    context.locale.send(
                        player,
                        "visual.pos-set",
                        "pos" to "1",
                        "x" to s.x.toInt(),
                        "y" to s.y.toInt(),
                        "z" to s.z.toInt()
                    )
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.literal("pos2").executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val s = selectionService.setPos2(player, player.location) ?: return@executes 0
                    context.locale.send(
                        player,
                        "visual.pos-set",
                        "pos" to "2",
                        "x" to s.x.toInt(),
                        "y" to s.y.toInt(),
                        "z" to s.z.toInt()
                    )
                    Command.SINGLE_SUCCESS
                }
            ).then(
                Commands.literal("clear").executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    selectionService.clear(player.uniqueId)
                    context.locale.send(player, "visual.selection-cleared")
                    Command.SINGLE_SUCCESS
                }
            ).build()
        registrar.register(context.plugin.pluginMeta, selectNode, "Manage your cuboid selection", emptyList())
    }

    private fun registerHologramPages(registrar: Commands) {
        val node = Commands.literal("hologrampages")
            .requires { it.sender.hasPermission("obsidian.command.hologram") || it.sender.hasPermission("obsidian.admin") }
            .then(
                Commands.argument("id", StringArgumentType.word()).suggests { _, b ->
                    hologramService.getAllHolograms().map { it.id }
                        .filter { it.startsWith(b.remaining, true) }.forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val id = StringArgumentType.getString(ctx, "id")
                    val page = hologramService.stepPage(id, 1) ?: run {
                        context.locale.send(ctx.source.sender, "visual.holo-not-found", "id" to id)
                        return@executes 0
                    }
                    context.locale.send(ctx.source.sender, "visual.holo-page-changed", "id" to id, "page" to page)
                    Command.SINGLE_SUCCESS
                }.then(
                    Commands.argument("action", StringArgumentType.word()).suggests { _, b ->
                        listOf("next", "prev", "1", "2", "3").filter { it.startsWith(b.remaining, true) }
                            .forEach(b::suggest)
                        b.buildFuture()
                    }.executes { ctx ->
                        val id = StringArgumentType.getString(ctx, "id")
                        val page = when (val action = StringArgumentType.getString(ctx, "action").lowercase()) {
                            "next" -> hologramService.stepPage(id, 1)
                            "prev" -> hologramService.stepPage(id, -1)
                            else -> action.toIntOrNull()?.let { hologramService.setPage(id, it) }
                        } ?: run {
                            context.locale.send(ctx.source.sender, "visual.holo-not-found", "id" to id)
                            return@executes 0
                        }
                        context.locale.send(ctx.source.sender, "visual.holo-page-changed", "id" to id, "page" to page)
                        Command.SINGLE_SUCCESS
                    }
                )
            ).build()
        registrar.register(context.plugin.pluginMeta, node, "Switch hologram pages", emptyList())
    }

    private fun registerPickers(registrar: Commands) {
        val colorMap = listOf(
            "0" to "black", "1" to "dark_blue", "2" to "dark_green", "3" to "dark_aqua",
            "4" to "dark_red", "5" to "dark_purple", "6" to "gold", "7" to "gray",
            "8" to "dark_gray", "9" to "blue", "a" to "green", "b" to "aqua",
            "c" to "red", "d" to "light_purple", "e" to "yellow", "f" to "white",
        )

        // /colorpicker
        val colorPickerNode = Commands.literal("colorpicker")
            .requires { it.sender.hasPermission("obsidian.command.colorpicker") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val sender = ctx.source.sender
                context.locale.sendRaw(sender, "visual.colorpicker-header")
                var line: Component = Component.empty()
                colorMap.forEachIndexed { idx, (code, tag) ->
                    val swatch = TextFormatter.format("<$tag>[&$code]</$tag> ")
                        .hoverEvent(HoverEvent.showText(TextFormatter.format("<$tag><$tag></$tag>")))
                        .clickEvent(ClickEvent.copyToClipboard("<$tag>"))
                    line = line.append(swatch)
                    if ((idx + 1) % 8 == 0) {
                        sender.sendMessage(line)
                        line = Component.empty()
                    }
                }
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(context.plugin.pluginMeta, colorPickerNode, "Open clickable color code picker", emptyList())

        // /colorlimits
        val colorLimitsNode = Commands.literal("colorlimits")
            .requires { it.sender.hasPermission("obsidian.command.colorlimits") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val sender = ctx.source.sender
                val allowed = colorMap.filter { (_, tag) ->
                    sender.hasPermission("obsidian.chat.color") || sender.hasPermission("obsidian.color.$tag") || sender.hasPermission(
                        "obsidian.admin"
                    )
                }
                context.locale.sendRaw(sender, "visual.colorlimits-header", "count" to allowed.size)
                var line: Component = Component.empty()
                for ((code, tag) in allowed) {
                    line = line.append(TextFormatter.format("<$tag>&$code </$tag>"))
                }
                sender.sendMessage(line)
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(context.plugin.pluginMeta, colorLimitsNode, "Show colors permitted for you", emptyList())

        // /emojipicker
        val emojis = listOf("☀", "★", "☆", "❤", "❥", "✔", "✘", "⚔", "🛡", "⚡", "🔥", "❄", "💎", "👑", "🎵", "⚠", "➤", "»")
        val emojiPickerNode = Commands.literal("emojipicker")
            .requires { it.sender.hasPermission("obsidian.command.emojipicker") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val sender = ctx.source.sender
                context.locale.sendRaw(sender, "visual.emojipicker-header")
                var line: Component = Component.empty()
                for (emoji in emojis) {
                    line = line.append(
                        Component.text("[$emoji] ")
                            .hoverEvent(
                                HoverEvent.showText(
                                    context.locale.component("visual.emojipicker-hover", mapOf("emoji" to emoji))
                                )
                            )
                            .clickEvent(ClickEvent.copyToClipboard(emoji))
                    )
                }
                sender.sendMessage(line)
                Command.SINGLE_SUCCESS
            }.build()
        registrar.register(context.plugin.pluginMeta, emojiPickerNode, "Open clickable emoji picker", emptyList())

        // /particlepicker [filter]
        val particleRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.PARTICLE_TYPE)
        val particlePickerNode = Commands.literal("particlepicker")
            .requires { it.sender.hasPermission("obsidian.command.particlepicker") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx -> sendParticleList(ctx.source.sender, particleRegistry, "") }
            .then(
                Commands.argument("filter", StringArgumentType.word()).executes { ctx ->
                    sendParticleList(ctx.source.sender, particleRegistry, StringArgumentType.getString(ctx, "filter"))
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            particlePickerNode,
            "Browse clickable particle previews",
            emptyList()
        )
    }

    private fun sendParticleList(
        sender: org.bukkit.command.CommandSender,
        registry: Registry<Particle>,
        filter: String,
    ): Int {
        val list = registry.asSequence().map { it.key().value() }
            .filter { filter.isBlank() || it.contains(filter, ignoreCase = true) }
            .take(24).toList()
        context.locale.sendRaw(sender, "visual.particlepicker-header", "count" to list.size)
        var line: Component = Component.empty()
        list.forEachIndexed { idx, pName ->
            line = line.append(
                TextFormatter.format("<aqua>[$pName]</aqua> ")
                    .clickEvent(ClickEvent.suggestCommand("/panimation circle $pName"))
            )
            if ((idx + 1) % 4 == 0) {
                sender.sendMessage(line)
                line = Component.empty()
            }
        }
        if (list.size % 4 != 0) sender.sendMessage(line)
        return Command.SINGLE_SUCCESS
    }

    private fun registerFirework(registrar: Commands) {
        // /firework [power]
        val fwNode = Commands.literal("firework")
            .requires { it.sender.hasPermission("obsidian.command.firework") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                launchFirework(player, 1)
            }.then(
                Commands.argument("power", IntegerArgumentType.integer(1, 3)).executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    launchFirework(player, IntegerArgumentType.getInteger(ctx, "power"))
                }
            ).build()
        registrar.register(context.plugin.pluginMeta, fwNode, "Launch a celebratory firework", emptyList())
    }

    private fun launchFirework(player: Player, power: Int): Int {
        val loc = player.location
        val world = loc.world ?: return 0
        context.scheduler.runAtLocation(loc) {
            val fw = world.spawn(loc, Firework::class.java)
            val meta = fw.fireworkMeta
            meta.power = power
            meta.addEffect(
                FireworkEffect.builder()
                    .with(FireworkEffect.Type.BALL_LARGE)
                    .withColor(Color.AQUA, Color.FUCHSIA, Color.YELLOW)
                    .withFade(Color.WHITE)
                    .flicker(true)
                    .trail(true)
                    .build()
            )
            fw.fireworkMeta = meta
        }
        context.locale.send(player, "visual.firework-launched")
        return Command.SINGLE_SUCCESS
    }

    private fun registerPoint(registrar: Commands) {
        val particleRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.PARTICLE_TYPE)
        val pointNode = Commands.literal("point")
            .requires { it.sender.hasPermission("obsidian.command.point") || it.sender.hasPermission("obsidian.admin") }
            .executes { ctx ->
                val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                spawnPointBeam(player, Particle.END_ROD)
            }.then(
                Commands.argument("particle", StringArgumentType.word()).suggests { _, b ->
                    particleRegistry.asSequence().map { it.key().value() }
                        .filter { it.startsWith(b.remaining, true) }.take(25).forEach(b::suggest)
                    b.buildFuture()
                }.executes { ctx ->
                    val player = CommandHelper.requirePlayer(context, ctx.source.sender) ?: return@executes 0
                    val raw = StringArgumentType.getString(ctx, "particle").lowercase()
                    val key = if (':' in raw) net.kyori.adventure.key.Key.key(raw) else net.kyori.adventure.key.Key.key(
                        "minecraft",
                        raw
                    )
                    val particle = particleRegistry.get(key) ?: Particle.END_ROD
                    spawnPointBeam(player, particle)
                }
            ).build()
        registrar.register(
            context.plugin.pluginMeta,
            pointNode,
            "Point a particle beam toward your targeted block",
            emptyList()
        )
    }

    private fun spawnPointBeam(player: Player, particle: Particle): Int {
        val eye = player.eyeLocation
        val target = player.getTargetBlockExact(48)?.location?.add(0.5, 0.5, 0.5)
            ?: eye.clone().add(eye.direction.normalize().multiply(24.0))
        val dir = target.toVector().subtract(eye.toVector())
        val len = dir.length().coerceAtMost(48.0)
        val stepVec = dir.normalize().multiply(0.5)
        val world = eye.world ?: return 0
        var d = 0.5
        while (d <= len) {
            val pt = eye.clone().add(stepVec.clone().multiply(d / 0.5))
            world.spawnParticle(particle, pt, 1, 0.0, 0.0, 0.0, 0.0)
            d += 0.5
        }
        context.locale.send(
            player,
            "visual.point-done",
            "x" to target.blockX,
            "y" to target.blockY,
            "z" to target.blockZ
        )
        return Command.SINGLE_SUCCESS
    }
}
