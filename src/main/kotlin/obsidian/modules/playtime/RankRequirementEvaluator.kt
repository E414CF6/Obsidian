package obsidian.modules.playtime

import org.bukkit.Material
import org.bukkit.Statistic
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player

/**
 * Pure requirement descriptor for rank progression (`permissions`, `stats`, and `placeholders`).
 */
data class StatRequirement(
    val statisticKey: String,
    val qualifier: String? = null,
    val minValue: Long,
)

data class PlaceholderRequirement(
    val placeholder: String,
    val operator: String,
    val expected: Double,
)

/**
 * Evaluates multi-criteria rank requirements and repeatable playtime reward eligibility.
 */
object RankRequirementEvaluator {

    /**
     * Parses a stat requirement string such as `MINE_BLOCK:STONE>=1000` or `PLAY_ONE_MINUTE>=36000`.
     */
    fun parseStatRequirement(raw: String): StatRequirement? {
        val parts = raw.split(">=", limit = 2).map { it.trim() }
        if (parts.size != 2) return null
        val minVal = parts[1].toLongOrNull()?.coerceAtLeast(0L) ?: return null
        val left = parts[0].split(":", limit = 2)
        val statKey = left[0].trim().uppercase()
        if (statKey.isEmpty()) return null
        val qual = left.getOrNull(1)?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        return StatRequirement(statKey, qual, minVal)
    }

    /**
     * Parses a numeric placeholder requirement such as `%obsidian_balance% >= 1000`.
     */
    fun parsePlaceholderRequirement(raw: String): PlaceholderRequirement? {
        val ops = listOf(">=", "<=", "==", "!=", ">", "<")
        val op = ops.firstOrNull { raw.contains(it) } ?: return null
        val idx = raw.indexOf(op)
        val left = raw.substring(0, idx).trim()
        val right = raw.substring(idx + op.length).trim().toDoubleOrNull() ?: return null
        if (left.isEmpty()) return null
        return PlaceholderRequirement(left, op, right)
    }

    fun compareNumeric(actual: Double, operator: String, expected: Double): Boolean = when (operator) {
        ">=" -> actual >= expected
        "<=" -> actual <= expected
        ">" -> actual > expected
        "<" -> actual < expected
        "==" -> kotlin.math.abs(actual - expected) < 0.0001
        "!=" -> kotlin.math.abs(actual - expected) >= 0.0001
        else -> false
    }

    fun checkStat(player: Player, req: StatRequirement): Boolean {
        val stat = runCatching { Statistic.valueOf(req.statisticKey) }.getOrNull() ?: return false
        val value = when (stat.type) {
            Statistic.Type.UNTYPED -> player.getStatistic(stat).toLong()
            Statistic.Type.BLOCK, Statistic.Type.ITEM -> {
                val mat = req.qualifier?.let { Material.matchMaterial(it) } ?: return false
                player.getStatistic(stat, mat).toLong()
            }

            Statistic.Type.ENTITY -> {
                val type = req.qualifier?.let { runCatching { EntityType.valueOf(it) }.getOrNull() } ?: return false
                player.getStatistic(stat, type).toLong()
            }
        }
        return value >= req.minValue
    }

    /**
     * Determines whether a reward is currently claimable for a player with [totalMillis] playtime.
     * Supports both one-time rewards and repeatable interval rewards (`rewardId@<bucket>` claim keys).
     */
    fun nextClaimKey(
        rewardId: String,
        requiredSeconds: Long,
        repeatable: Boolean,
        intervalSeconds: Long,
        totalMillis: Long,
        claimedKeys: Set<String>,
    ): String? {
        val id = rewardId.lowercase()
        val reqMillis = requiredSeconds * 1000L
        if (totalMillis < reqMillis) return null

        if (!repeatable) {
            return if (id in claimedKeys) null else id
        }

        val stepSeconds = intervalSeconds.coerceAtLeast(requiredSeconds).coerceAtLeast(1L)
        val bucket = (totalMillis / (stepSeconds * 1000L))
        if (bucket <= 0L) return null
        val key = "$id@$bucket"
        return if (key in claimedKeys) null else key
    }
}
