package obsidian.modules.moderation

import obsidian.core.ObsidianContext
import obsidian.modules.automation.AfkService
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Cycles through online players to patrol for rule-breakers or bot checks,
 * skipping vanished/AFK players when configured and recording a return location.
 */
class PatrolService(private val context: ObsidianContext) {

    private val lastIndex = ConcurrentHashMap<UUID, Int>()
    private val originLocations = ConcurrentHashMap<UUID, Location>()

    fun patrolNext(staff: Player, skipAfk: Boolean = true, skipVanished: Boolean = true): Player? {
        val mod = context.getService<ModerationService>()
        val afk = context.getService<AfkService>()
        val candidates = Bukkit.getOnlinePlayers().filter { other ->
            other.uniqueId != staff.uniqueId &&
                    !other.hasPermission("obsidian.patrol.bypass") &&
                    !other.hasPermission("obsidian.admin") &&
                    (!skipVanished || mod?.isVanished(other.uniqueId) != true) &&
                    (!skipAfk || afk?.isAfk(other.uniqueId) != true)
        }

        if (candidates.isEmpty()) return null

        originLocations.putIfAbsent(staff.uniqueId, staff.location.clone())
        val currentIdx = lastIndex[staff.uniqueId] ?: -1
        val nextIdx = (currentIdx + 1) % candidates.size
        lastIndex[staff.uniqueId] = nextIdx
        val target = candidates[nextIdx]

        staff.teleportAsync(target.location, TeleportCause.COMMAND)
        context.actionBar.pushTransientLocale(
            staff,
            "moderation.patrol-actionbar",
            "target" to target.name,
            "world" to target.world.name,
            "ping" to target.ping,
        )
        return target
    }

    fun patrolBack(staff: Player): Boolean {
        val origin = originLocations.remove(staff.uniqueId) ?: return false
        lastIndex.remove(staff.uniqueId)
        staff.teleportAsync(origin, TeleportCause.COMMAND)
        return true
    }

    fun clearSession(uuid: UUID) {
        lastIndex.remove(uuid)
        originLocations.remove(uuid)
    }
}
