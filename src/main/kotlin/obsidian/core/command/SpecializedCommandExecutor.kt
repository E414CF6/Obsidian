package obsidian.core.command

import net.kyori.adventure.title.Title
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import obsidian.integration.PlaceholderService
import obsidian.modules.economy.EconomyService
import org.bukkit.*
import org.bukkit.entity.Player
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom

/**
 * Shared command/action dispatcher for Portals, InteractiveCommands, AttachedCommands, Scheduler, and EventActions.
 * Supports prefixes: `console:`, `asConsole!`, `player:`, `asPlayer!`, `op:`, `asFakeOp!`, `msg:`, `msg!`,
 * `broadcast:`, `broadcast!`, `actionbar:`, `actionbar!`, `bossbar:`, `bossbar!`, `title:`, `title!`, `subtitle!`,
 * `sound:`, `teleport:`, `closeinv!`, `kickall!`, `allPlayers!`, `ptarget:<player>!`,
 * delays (`delay!<sec>`, `softdelay!<sec>`), and inline conditions (`if:<cond>?`, `chance:<pct>?`, `cooldown:<id>:<sec>?`).
 */
object SpecializedCommandExecutor {

    private val lineCooldowns = ConcurrentHashMap<String, Long>()

    fun executeAll(
        context: ObsidianContext,
        rawLines: List<String>,
        player: Player? = null,
        extraPlaceholders: Map<String, String> = emptyMap(),
    ) {
        if (rawLines.isEmpty()) return
        executeFromIndex(context, rawLines, 0, player, extraPlaceholders)
    }

    private fun executeFromIndex(
        context: ObsidianContext,
        lines: List<String>,
        index: Int,
        player: Player?,
        extraPlaceholders: Map<String, String>,
    ) {
        var i = index
        while (i < lines.size) {
            val raw = lines[i].trim()
            i++
            if (raw.isEmpty() || raw.startsWith("#")) continue

            val delayTicks = parseDelayTicks(raw)
            if (delayTicks != null) {
                val nextIdx = i
                if (nextIdx >= lines.size) return
                if (player != null && player.isOnline) {
                    context.scheduler.runForEntityDelayed(player, delayTicks) {
                        executeFromIndex(context, lines, nextIdx, player, extraPlaceholders)
                    }
                } else {
                    context.scheduler.runGlobalDelayed(delayTicks) {
                        executeFromIndex(context, lines, nextIdx, player, extraPlaceholders)
                    }
                }
                return
            }

            executeSingleLine(context, raw, player, extraPlaceholders)
        }
    }

    internal fun executeSingleLine(
        context: ObsidianContext,
        rawLine: String,
        player: Player?,
        extraPlaceholders: Map<String, String> = emptyMap(),
    ) {
        var line = rawLine.trim()
        var targetPlayer = player

        // Handle optional ptarget:<name>! override
        val ptargetMatch =
            Regex("^(?:asPlayer!\\s+|asConsole!\\s+)?ptarget:(\\S+)!\\s*(.+)$", RegexOption.IGNORE_CASE).matchEntire(
                line
            )
        if (ptargetMatch != null) {
            val targetName = resolvePlaceholders(context, ptargetMatch.groupValues[1], targetPlayer, extraPlaceholders)
            val resolvedTarget = Bukkit.getPlayerExact(targetName) ?: Bukkit.getPlayer(targetName) ?: return
            targetPlayer = resolvedTarget
            line = ptargetMatch.groupValues[2].trim()
        }

        // Handle optional chance:<0-100>? prefix
        if (line.startsWith("chance:", ignoreCase = true) && line.contains('?')) {
            val splitIdx = line.indexOf('?')
            val pct = line.substring(7, splitIdx).trim().removeSuffix("%").toDoubleOrNull() ?: return
            if (ThreadLocalRandom.current().nextDouble(0.0, 100.0) >= pct) return
            line = line.substring(splitIdx + 1).trim()
        }

        // Handle optional cooldown:<id>:<seconds>? prefix
        if (line.startsWith("cooldown:", ignoreCase = true) && line.contains('?')) {
            val splitIdx = line.indexOf('?')
            val spec = line.substring(9, splitIdx).trim()
            val parts = spec.split(':')
            val cdKey = parts.getOrNull(0)?.trim().orEmpty()
            val sec = parts.getOrNull(1)?.trim()?.removeSuffix("s")?.toDoubleOrNull() ?: 0.0
            if (cdKey.isNotEmpty() && sec > 0.0) {
                val scopeKey = "${targetPlayer?.uniqueId ?: "global"}:$cdKey"
                val now = System.currentTimeMillis()
                if (lineCooldowns.size > LINE_COOLDOWN_PRUNE_THRESHOLD) {
                    pruneExpiredCooldowns(lineCooldowns, now)
                }
                val readyAt = lineCooldowns[scopeKey] ?: 0L
                if (now < readyAt) return
                lineCooldowns[scopeKey] = now + (sec * 1000.0).toLong()
            }
            line = line.substring(splitIdx + 1).trim()
        }

        if (line.startsWith("if:", ignoreCase = true) && line.contains('?')) {
            val splitIdx = line.indexOf('?')
            val condition = line.substring(3, splitIdx).trim()
            if (!evaluateCondition(context, condition, targetPlayer)) return
            line = line.substring(splitIdx + 1).trim()
        }

        val resolved = resolvePlaceholders(context, line, targetPlayer, extraPlaceholders)
        val lower = resolved.lowercase()

        when {
            lower.startsWith("allplayers!") -> {
                val inner = resolved.substring(11).trim()
                if (inner.isNotEmpty()) {
                    for (online in Bukkit.getOnlinePlayers()) {
                        executeSingleLine(context, inner, online, extraPlaceholders)
                    }
                }
            }

            lower.startsWith("console:") || lower.startsWith("asconsole!") || lower.startsWith("console!") -> {
                val cmd = resolved.substringAfter(':').let {
                    if (lower.startsWith("console:")) it else resolved.substringAfter('!')
                }.trim().removePrefix("/")
                if (cmd.isNotEmpty()) {
                    context.scheduler.runGlobal {
                        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
                    }
                }
            }

            lower.startsWith("player:") || lower.startsWith("asplayer!") -> {
                val target = targetPlayer ?: return
                val cmd = (if (lower.startsWith("player:")) resolved.substring(7) else resolved.substring(9))
                    .trim().removePrefix("/")
                if (cmd.isNotEmpty()) {
                    context.scheduler.runForEntity(target) {
                        Bukkit.dispatchCommand(target, cmd)
                    }
                }
            }

            lower.startsWith("op:") || lower.startsWith("asfakeop!") -> {
                val target = targetPlayer ?: return
                val cmd = (if (lower.startsWith("op:")) resolved.substring(3) else resolved.substring(9))
                    .trim().removePrefix("/")
                if (cmd.isNotEmpty()) {
                    context.scheduler.runForEntity(target) {
                        val wasOp = target.isOp
                        try {
                            if (!wasOp) target.isOp = true
                            Bukkit.dispatchCommand(target, cmd)
                        } finally {
                            if (!wasOp) target.isOp = false
                        }
                    }
                }
            }

            lower.startsWith("msg:") || lower.startsWith("message:") || lower.startsWith("msg!") -> {
                val payload =
                    if (lower.startsWith("msg!")) resolved.substring(4).trim() else resolved.substringAfter(':').trim()
                val comp = TextFormatter.format(payload)
                if (targetPlayer != null) {
                    targetPlayer.sendMessage(comp)
                } else {
                    Bukkit.getConsoleSender().sendMessage(comp)
                }
            }

            lower.startsWith("broadcast:") || lower.startsWith("bc:") || lower.startsWith("broadcast!") -> {
                val payload =
                    if (lower.startsWith("broadcast!")) resolved.substring(10).trim() else resolved.substringAfter(':')
                        .trim()
                Bukkit.broadcast(TextFormatter.format(payload))
            }

            lower.startsWith("actionbar:") || lower.startsWith("actionbar!") -> {
                val target = targetPlayer ?: return
                val payload = resolved.substring(10).trim()
                context.actionBar.pushTransientRaw(target, payload)
            }

            lower.startsWith("bossbar:") || lower.startsWith("bossbar!") -> {
                val target = targetPlayer ?: return
                val parts = resolved.substring(8).split('|', limit = 3)
                val color = runCatching {
                    net.kyori.adventure.bossbar.BossBar.Color.valueOf(parts[0].trim().uppercase())
                }.getOrDefault(net.kyori.adventure.bossbar.BossBar.Color.YELLOW)
                val seconds = parts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(1, 300) ?: 5
                val msg = parts.getOrNull(2)?.trim() ?: parts.last().trim()
                context.bossBar.showTimed(
                    player = target,
                    id = "spec_${target.uniqueId}",
                    title = TextFormatter.format(msg),
                    durationMillis = seconds * 1000L,
                    color = color,
                )
            }

            lower.startsWith("dialog:") -> {
                val target = targetPlayer ?: return
                val id = resolved.substring(7).trim()
                context.getService<obsidian.modules.visual.DialogService>()?.openDialog(target, id)
            }

            lower.startsWith("title:") || lower.startsWith("title!") -> {
                val target = targetPlayer ?: return
                val parts = resolved.substring(6).split('|', limit = 2)
                val titleComp = TextFormatter.format(parts[0].trim())
                val subComp = TextFormatter.format(parts.getOrElse(1) { "" }.trim())
                target.showTitle(
                    Title.title(
                        titleComp,
                        subComp,
                        Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(2), Duration.ofMillis(250)),
                    )
                )
            }

            lower.startsWith("subtitle!") -> {
                val target = targetPlayer ?: return
                val subComp = TextFormatter.format(resolved.substring(9).trim())
                target.showTitle(
                    Title.title(
                        net.kyori.adventure.text.Component.empty(),
                        subComp,
                        Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(2), Duration.ofMillis(250)),
                    )
                )
            }

            lower.startsWith("closeinv!") -> {
                val target = targetPlayer ?: return
                context.scheduler.runForEntity(target) {
                    if (target.isOnline) target.closeInventory()
                }
            }

            lower.startsWith("kickall!") -> {
                val reason = resolved.substring(8).trim().ifEmpty { "Kicked by server" }
                val comp = TextFormatter.format(reason)
                context.scheduler.runGlobal {
                    for (online in Bukkit.getOnlinePlayers().toList()) {
                        if (!online.hasPermission("obsidian.admin")) {
                            online.kick(comp)
                        }
                    }
                }
            }

            lower.startsWith("sound:") -> {
                val target = targetPlayer ?: return
                val parts = resolved.substring(6).split('|')
                val soundKeyRaw = parts[0].trim().lowercase().replace('.', '_').let { key ->
                    if (':' in key) key else "minecraft:$key"
                }
                val nsKey = NamespacedKey.fromString(soundKeyRaw) ?: return
                val sound = Registry.SOUNDS.get(nsKey) ?: return
                val volume = parts.getOrNull(1)?.toFloatOrNull()?.coerceIn(0f, 10f) ?: 1.0f
                val pitch = parts.getOrNull(2)?.toFloatOrNull()?.coerceIn(0.5f, 2.0f) ?: 1.0f
                target.playSound(target.location, sound, SoundCategory.MASTER, volume, pitch)
            }

            lower.startsWith("teleport:") -> {
                val target = targetPlayer ?: return
                val loc = parseSimpleLocation(resolved.substring(9).trim()) ?: return
                target.teleportAsync(loc)
            }

            lower.startsWith("saveditem:") || lower.startsWith("giveitem:") -> {
                val target = targetPlayer ?: return
                val payload = resolved.substringAfter(':').trim()
                val parts = payload.split(' ')
                val id = parts[0]
                val amount = parts.getOrNull(1)?.toIntOrNull() ?: 1
                val service = context.getService<obsidian.modules.utility.SavedItemService>()
                service?.giveItem(target, id, amount)
            }

            else -> {
                val cmd = resolved.removePrefix("/")
                if (cmd.isNotEmpty()) {
                    context.scheduler.runGlobal {
                        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
                    }
                }
            }
        }
    }

    internal fun parseDelayTicks(line: String): Long? {
        val trimmed = line.trim().lowercase()
        val raw = when {
            trimmed.startsWith("delay!") -> trimmed.substring(6).trim()
            trimmed.startsWith("delay:") -> trimmed.substring(6).trim()
            trimmed.startsWith("softdelay!") -> trimmed.substring(10).trim()
            else -> return null
        }
        val seconds = raw.removeSuffix("s").toDoubleOrNull() ?: return null
        if (!seconds.isFinite() || seconds <= 0.0) return null
        return (seconds * 20.0).toLong().coerceAtLeast(1L)
    }

    internal fun evaluateCondition(
        context: ObsidianContext,
        condition: String,
        player: Player?,
        onlineCountProvider: () -> Int = { Bukkit.getOnlinePlayers().size },
    ): Boolean {
        val negate = condition.startsWith("!")
        val expr = if (negate) condition.substring(1).trim() else condition.trim()
        val result = when {
            expr.startsWith("perm:", ignoreCase = true) -> {
                val perm = expr.substring(5).trim()
                player?.hasPermission(perm) == true
            }

            expr.startsWith("world:", ignoreCase = true) -> {
                val world = expr.substring(6).trim()
                player?.world?.name.equals(world, ignoreCase = true)
            }

            expr.startsWith("online>=", ignoreCase = true) -> {
                val min = expr.substring(8).trim().toIntOrNull() ?: return false
                onlineCountProvider() >= min
            }

            expr.startsWith("online<", ignoreCase = true) -> {
                val max = expr.substring(7).trim().toIntOrNull() ?: return false
                onlineCountProvider() < max
            }

            expr.startsWith("money>=", ignoreCase = true) -> {
                val min = expr.substring(7).trim().toDoubleOrNull() ?: return false
                val eco = context.getService<EconomyService>() ?: return false
                player != null && eco.has(player.uniqueId, min)
            }

            else -> evaluateRelationalExpression(context, expr, player)
        }
        return if (negate) !result else result
    }

    private fun evaluateRelationalExpression(
        context: ObsidianContext,
        expr: String,
        player: Player?,
    ): Boolean {
        val resolved = resolvePlaceholders(context, expr, player, emptyMap())
        val containsIdx = resolved.indexOf("=>")
        if (containsIdx > 0) {
            val lhs = resolved.substring(0, containsIdx).trim()
            val rhs = resolved.substring(containsIdx + 2).trim()
            return lhs.contains(rhs, ignoreCase = true)
        }
        val ops = listOf("==", "!=", ">=", "<=", ">", "<")
        for (op in ops) {
            val idx = resolved.indexOf(op)
            if (idx <= 0) continue
            val lhs = resolved.substring(0, idx).trim()
            val rhs = resolved.substring(idx + op.length).trim()
            val lNum = lhs.toDoubleOrNull()
            val rNum = rhs.toDoubleOrNull()
            if (lNum != null && rNum != null) {
                return when (op) {
                    "==" -> lNum == rNum
                    "!=" -> lNum != rNum
                    ">=" -> lNum >= rNum
                    "<=" -> lNum <= rNum
                    ">" -> lNum > rNum
                    "<" -> lNum < rNum
                    else -> false
                }
            }
            return when (op) {
                "==" -> lhs.equals(rhs, ignoreCase = true)
                "!=" -> !lhs.equals(rhs, ignoreCase = true)
                else -> false
            }
        }
        return false
    }

    private fun resolvePlaceholders(
        context: ObsidianContext,
        input: String,
        player: Player?,
        extra: Map<String, String>,
    ): String {
        var out = input
        for ((k, v) in extra) {
            out = out.replace("{$k}", v)
        }
        if (player != null) {
            val loc = player.location
            out = out.replace("{world}", loc.world.name).replace("{x}", loc.blockX.toString())
                .replace("{y}", loc.blockY.toString()).replace("{z}", loc.blockZ.toString())
        }
        val ph = context.getService<PlaceholderService>()
        return if (ph != null) {
            ph.applyPlaceholders(player, out)
        } else {
            out.replace("{player}", player?.name ?: "CONSOLE")
                .replace("{online}", Bukkit.getOnlinePlayers().size.toString())
                .replace("{max_players}", Bukkit.getMaxPlayers().toString())
        }
    }

    private const val LINE_COOLDOWN_PRUNE_THRESHOLD = 128

    internal fun pruneExpiredCooldowns(map: MutableMap<String, Long>, nowMillis: Long): Int {
        var removed = 0
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            if (nowMillis >= iter.next().value) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    private fun parseSimpleLocation(raw: String): Location? {
        val parts = raw.split(';')
        if (parts.size < 4) return null
        val world = Bukkit.getWorld(parts[0].trim()) ?: return null
        val x = parts[1].toDoubleOrNull() ?: return null
        val y = parts[2].toDoubleOrNull() ?: return null
        val z = parts[3].toDoubleOrNull() ?: return null
        val yaw = parts.getOrNull(4)?.toFloatOrNull() ?: 0f
        val pitch = parts.getOrNull(5)?.toFloatOrNull() ?: 0f
        return Location(world, x, y, z, yaw, pitch)
    }
}
