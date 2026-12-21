package obsidian.integration

import me.clip.placeholderapi.PlaceholderAPI
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import obsidian.core.user.PlayerOption
import obsidian.modules.automation.AfkService
import obsidian.modules.chat.ChatService
import obsidian.modules.chat.MailService
import obsidian.modules.economy.EconomyService
import obsidian.modules.economy.WorthService
import obsidian.modules.home.HomeService
import obsidian.modules.interaction.NameplateService
import obsidian.modules.interaction.SeatAndPoseService
import obsidian.modules.mobfarm.SpawnerChargeService
import obsidian.modules.moderation.ModerationService
import obsidian.modules.playtime.RankService
import obsidian.modules.playtime.VoteService
import obsidian.modules.utility.CombatTagService
import obsidian.modules.utility.FlightAndCombatService
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.entity.Player
import java.util.concurrent.ThreadLocalRandom
import java.util.regex.Pattern

/**
 * Resolves Obsidian built-in placeholders (`{...}` / `%obsidian_*%`)
 * and delegates external `%...%` placeholders to PlaceholderAPI when installed.
 */
class PlaceholderService(private val context: ObsidianContext) {

    @Volatile
    private var lastRandomPlayerName: String = ""
    private val bracePattern = Pattern.compile("\\{([a-zA-Z0-9_]+)\\}")

    fun isPapiEnabled(): Boolean = Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")

    fun resolveKey(player: OfflinePlayer?, key: String): String? {
        val online = player as? Player ?: player?.player
        val uuid = player?.uniqueId
        val eco = context.getService<EconomyService>()
        val worth = context.getService<WorthService>()
        val ranks = context.getService<RankService>()
        val homes = context.getService<HomeService>()
        val mod = context.getService<ModerationService>()
        val chat = context.getService<ChatService>()
        val mail = context.getService<MailService>()
        val afk = context.getService<AfkService>()
        val votes = context.getService<VoteService>()
        val lp = context.getService<LuckPermsHook>()
        val fc = context.getService<FlightAndCombatService>()
        val combat = context.getService<CombatTagService>()
        val spawner = context.getService<SpawnerChargeService>()
        val nameplate = context.getService<NameplateService>()
        val pose = context.getService<SeatAndPoseService>()

        val lower = key.lowercase().removePrefix("obsidian_").removePrefix("cmi_")
        if (lower.startsWith("votetop_")) {
            val parts = lower.split('_')
            val rank = parts.getOrNull(1)?.toIntOrNull()
            val field = parts.getOrNull(2)
            if (rank != null && rank in 1..10 && votes != null) {
                val entry = votes.getTopVotes(10, 0).getOrNull(rank - 1)
                return when (field) {
                    "name" -> entry?.username ?: "-"
                    "votes" -> entry?.voteCount?.toString() ?: "0"
                    else -> null
                }
            }
        }

        val profile = uuid?.let { context.users.getCached(it) }
        val playtimeSnap = if (uuid != null && ranks != null) ranks.getOrLoadSnapshot(uuid, player.name) else null
        val totalMs = playtimeSnap?.totalMillis ?: 0L
        val dailyMs = playtimeSnap?.dailyMillis ?: 0L

        return when (lower) {
            "online" -> Bukkit.getOnlinePlayers().count { p -> mod == null || !mod.isVanished(p.uniqueId) }.toString()
            "max_players" -> Bukkit.getMaxPlayers().toString()
            "tps_1" -> "%.2f".format(Bukkit.getTPS().getOrElse(0) { 20.0 }.coerceAtMost(20.0))
            "tps_60" -> "%.2f".format(Bukkit.getTPS().getOrElse(1) { 20.0 }.coerceAtMost(20.0))
            "tps_300" -> "%.2f".format(Bukkit.getTPS().getOrElse(2) { 20.0 }.coerceAtMost(20.0))
            "random_player_name" -> {
                val list = Bukkit.getOnlinePlayers().toList()
                val picked = if (list.isEmpty()) "" else list[ThreadLocalRandom.current().nextInt(list.size)].name
                if (picked.isNotEmpty()) lastRandomPlayerName = picked
                picked
            }

            "lastrandom_player_name" -> lastRandomPlayerName
            "user_online" -> (online?.isOnline == true).toString()

            "player", "user_name" -> player?.name ?: ""
            "user_uuid" -> uuid?.toString() ?: ""
            "displayname", "user_display_name" -> if (online != null) (chat?.getEffectiveDisplayNameRaw(online)
                ?: online.name) else (player?.name ?: "")

            "nick", "user_nickname" -> if (uuid != null) (chat?.getNickname(uuid) ?: player.name ?: "") else ""
            "user_cleannickname" -> if (uuid != null) {
                val raw = chat?.getNickname(uuid) ?: player.name ?: ""
                PlainTextComponentSerializer.plainText().serialize(TextFormatter.format(raw))
            } else ""

            "ping", "user_ping" -> online?.ping?.toString() ?: "0"
            "world", "user_world", "user_world_formatted" -> online?.world?.name ?: ""

            // Location & pose
            "user_deathloc" -> profile?.deathLocation?.let { "${it.world};${it.x.toInt()};${it.y.toInt()};${it.z.toInt()}" }
                ?: ""

            "user_backloc" -> profile?.backLocation?.let { "${it.world};${it.x.toInt()};${it.y.toInt()};${it.z.toInt()}" }
                ?: ""

            "user_sneaking" -> (online?.isSneaking == true).toString()
            "user_riding" -> online?.vehicle?.type?.name?.lowercase() ?: ""
            "user_beingriddenby" -> online?.passengers?.firstOrNull()?.name ?: ""
            "user_sitting" -> if (uuid != null && pose != null) pose.isSeated(uuid).toString() else "false"

            // Moderation / status
            "vanished", "user_vanished" -> if (uuid != null && mod != null) mod.isVanished(uuid).toString() else "false"
            "user_vanished_symbol" -> if (uuid != null && mod != null && mod.isVanished(uuid)) "[V]" else ""
            "muted", "user_muted" -> if (uuid != null && mod != null) (mod.getActiveMute(uuid) != null).toString() else "false"
            "user_cuffed" -> if (uuid != null && mod != null) mod.isCuffed(uuid).toString() else "false"
            "user_inpvp", "user_inpve" -> if (uuid != null && combat != null) combat.isInCombat(uuid)
                .toString() else "false"

            "user_banned" -> "false"
            "user_spy" -> if (online != null) context.playerOptions.isEnabled(online, PlayerOption.CHAT_SPY)
                .toString() else "false"

            "user_cmdspy" -> if (online != null) context.playerOptions.isEnabled(online, PlayerOption.CMD_SPY)
                .toString() else "false"

            "user_signspy" -> if (online != null) context.playerOptions.isEnabled(online, PlayerOption.SIGN_SPY)
                .toString() else "false"

            "user_mail_count" -> if (uuid != null && mail != null) mail.peekMail(uuid).size.toString() else "0"
            "user_warning_count", "user_warning_points" -> "0"

            // Jail
            "jailed", "user_jailed" -> if (uuid != null && mod != null) (mod.getActiveJail(uuid) != null).toString() else "false"
            "user_jailname" -> if (uuid != null && mod != null) mod.getActiveJail(uuid)?.jailName ?: "" else ""
            "user_jailcell" -> ""
            "user_jailtime", "user_sjailtime" -> {
                val j = if (uuid != null && mod != null) mod.getActiveJail(uuid) else null
                val exp = j?.expiresAt ?: 0L
                val rem = (exp - System.currentTimeMillis()).coerceAtLeast(0L)
                if (j == null) "" else if (exp <= 0L) "Permanent" else TextFormatter.formatDuration(rem)
            }

            "user_jailreason" -> if (uuid != null && mod != null) mod.getActiveJail(uuid)?.reason ?: "" else ""
            "user_jailedby" -> if (uuid != null && mod != null) mod.getActiveJail(uuid)?.actorName ?: "" else ""

            // AFK
            "afk", "user_afk" -> if (uuid != null && afk != null) afk.isAfk(uuid).toString() else "false"
            "user_afk_symbol" -> if (uuid != null && afk != null && afk.isAfk(uuid)) "[AFK]" else ""
            "user_afk_msg" -> if (uuid != null && afk != null) afk.getReason(uuid) ?: "" else ""
            "user_afk_for" -> if (uuid != null && afk != null) TextFormatter.formatDuration(afk.getAfkForMillis(uuid)) else "0s"
            "user_afk_in" -> if (uuid != null && afk != null) TextFormatter.formatDuration(afk.getAfkInMillis(uuid)) else "0s"

            // God / Fly / FlightCharge / TempTimers
            "god", "user_god" -> if (uuid != null) ((profile?.godMode == true) || (fc?.isTempGodActive(uuid) == true)).toString() else "false"
            "user_canfly" -> (online?.allowFlight == true).toString()
            "user_flying" -> (online?.isFlying == true).toString()
            "user_op" -> (player?.isOp == true).toString()
            "user_gamemode" -> online?.gameMode?.name?.lowercase() ?: ""
            "user_pweather" -> online?.playerWeather?.name?.lowercase() ?: "clear"
            "user_weather" -> online?.world?.let { if (it.isThundering) "thunder" else if (it.hasStorm()) "rain" else "clear" }
                ?: "clear"

            "user_weatherduration" -> online?.world?.weatherDuration?.let { TextFormatter.formatDuration(it * 50L) }
                ?: "0s"

            "user_tfly" -> if (uuid != null && fc != null) (fc.getTempFlyRemainingMillis(uuid)?.div(1000L)
                ?: 0L).toString() else "0"

            "user_tfly_formatted", "user_tfly_formated" -> if (uuid != null && fc != null) {
                val rem = fc.getTempFlyRemainingMillis(uuid)
                if (rem == null) "0s" else if (rem < 0L) "Relog" else TextFormatter.formatDuration(rem)
            } else "0s"

            "user_tgod" -> if (uuid != null && fc != null) (fc.getTempGodRemainingMillis(uuid)?.div(1000L)
                ?: 0L).toString() else "0"

            "user_tgod_formatted", "user_tgod_formated" -> if (uuid != null && fc != null) {
                val rem = fc.getTempGodRemainingMillis(uuid)
                if (rem == null) "0s" else if (rem < 0L) "Relog" else TextFormatter.formatDuration(rem)
            } else "0s"

            "user_flightcharge" -> if (online != null && fc != null) "%.1f".format(fc.getFlightCharge(online)) else "0.0"

            // Exp / Level
            "user_level" -> online?.level?.toString() ?: "0"
            "user_totalexp" -> online?.totalExperience?.toString() ?: "0"
            "user_exp" -> online?.let { (it.exp * it.expToLevel).toInt().toString() } ?: "0"
            "user_expp" -> online?.let { "%.1f".format(it.exp * 100f) } ?: "0.0"
            "user_missingexp" -> online?.let {
                (it.expToLevel - (it.exp * it.expToLevel).toInt()).coerceAtLeast(0).toString()
            } ?: "0"

            "user_missingexpp" -> online?.let { "%.1f".format((1f - it.exp) * 100f) } ?: "100.0"

            // Economy
            "balance", "user_balance" -> if (uuid != null && eco != null) "%.2f".format(eco.getBalance(uuid)) else "0.00"
            "balance_formatted", "user_balance_formatted", "user_balance_formated" ->
                if (uuid != null && eco != null) eco.formatMoney(eco.getBalance(uuid)) else "0"

            "user_shortbalance" -> if (uuid != null && eco != null) formatShortNumber(eco.getBalance(uuid)) else "0"

            // Homes
            "homes", "user_homeamount" -> if (uuid != null && homes != null) homes.getHomes(uuid).size.toString() else "0"
            "max_homes", "user_maxhomes" -> if (online != null && homes != null) {
                val m = homes.getMaxHomes(online)
                if (m == Int.MAX_VALUE) "Unlimited" else m.toString()
            } else "0"

            "user_homelist" -> if (uuid != null && homes != null) homes.getHomes(uuid)
                .joinToString(", ") { it.name } else ""

            // Playtime & Ranks
            "playtime", "user_playtime_formatted" -> TextFormatter.formatDuration(totalMs)
            "playtime_daily" -> TextFormatter.formatDuration(dailyMs)
            "user_playtime_days" -> (totalMs / 86_400_000L).toString()
            "user_playtime_dayst" -> (totalMs / 86_400_000L).toString()
            "user_playtime_hours" -> ((totalMs / 3_600_000L) % 24L).toString()
            "user_playtime_hoursf" -> "%.1f".format(totalMs / 3_600_000.0)
            "user_playtime_hourst" -> (totalMs / 3_600_000L).toString()
            "user_playtime_minutes" -> ((totalMs / 60_000L) % 60L).toString()
            "user_playtime_minutest" -> (totalMs / 60_000L).toString()
            "user_playtime_seconds" -> ((totalMs / 1000L) % 60L).toString()
            "user_playtime_secondst" -> (totalMs / 1000L).toString()
            "rank", "user_rank", "user_rank_displayname" ->
                if (uuid != null && ranks != null) ranks.getCurrentRankDisplay(uuid) else "default"

            "user_rank_name" -> playtimeSnap?.currentRank ?: "default"
            "user_nextranks" -> if (playtimeSnap != null && ranks != null) {
                ranks.getRank(playtimeSnap.currentRank)?.nextRank?.let { ranks.getRank(it)?.displayName ?: it } ?: ""
            } else ""

            "user_nextrankpercent" -> if (playtimeSnap != null && ranks != null) {
                val nextId = ranks.getRank(playtimeSnap.currentRank)?.nextRank
                val nextRank = nextId?.let { ranks.getRank(it) }
                if (nextRank == null || nextRank.requiredPlaytimeSeconds <= 0L) "100"
                else "%.1f".format(((totalMs / 10.0) / nextRank.requiredPlaytimeSeconds).coerceIn(0.0, 100.0))
            } else "0"

            "user_canrankup" -> if (playtimeSnap != null && ranks != null) {
                val nextId = ranks.getRank(playtimeSnap.currentRank)?.nextRank
                val nextRank = nextId?.let { ranks.getRank(it) }
                (nextRank != null && totalMs >= nextRank.requiredPlaytimeSeconds * 1000L).toString()
            } else "false"

            "user_prewards_count" -> if (playtimeSnap != null && ranks != null) {
                ranks.getAllRewards().count { r ->
                    r.id.lowercase() !in playtimeSnap.claimedRewards && totalMs >= r.requiredPlaytimeSeconds * 1000L
                }.toString()
            } else "0"

            // Votes & ChatColor & Nameplate & Spawner charges
            "votes", "user_votecount" -> if (uuid != null && votes != null) votes.getVoteCount(uuid).toString() else "0"
            "user_dailyvotecount" -> if (uuid != null && votes != null) votes.getVoteCount(uuid).toString() else "0"
            "user_chatcolor" -> if (uuid != null && chat != null) chat.getChatColor(uuid) ?: "" else ""
            "prefix", "user_prefix" -> if (online != null && lp != null) lp.getPrefix(online) else ""
            "suffix", "user_suffix" -> if (online != null && lp != null) lp.getSuffix(online) else ""
            "luckperms_group", "user_group" -> (if (online != null && lp != null) lp.getPrimaryGroup(online) else null)
                ?: ""

            "user_nameplate_prefix" -> if (uuid != null && nameplate != null) nameplate.getState(uuid)?.prefix
                ?: "" else ""

            "user_nameplate_suffix" -> if (uuid != null && nameplate != null) nameplate.getState(uuid)?.suffix
                ?: "" else ""

            "user_charges_left" -> if (uuid != null && spawner != null) spawner.getCharges(uuid).toString() else "0"
            "user_charges_max" -> spawner?.maxCharges?.toString() ?: "0"
            "user_charges_time", "user_charges_cooldown" -> if (uuid != null && spawner != null) {
                "${spawner.getCooldownRemainingSeconds(uuid)}s"
            } else "0s"

            "user_servername", "user_bungeeserver" -> Bukkit.getServer().name

            // GeoIP (opt-in disabled by default)
            "user_country" -> "Unknown"
            "user_country_code" -> "XX"
            "user_city" -> "Unknown"

            // Item in hand
            "iteminhand_type" -> online?.inventory?.itemInMainHand?.type?.name ?: "AIR"
            "iteminhand_amount" -> online?.inventory?.itemInMainHand?.amount?.toString() ?: "0"
            "iteminhand_displayname" -> online?.inventory?.itemInMainHand?.let { item ->
                item.itemMeta?.displayName()?.let { PlainTextComponentSerializer.plainText().serialize(it) }
                    ?: item.type.name
            } ?: ""

            "iteminhand_realname" -> online?.inventory?.itemInMainHand?.type?.name?.lowercase()?.replace('_', ' ') ?: ""
            "iteminhand_custommodeldata" -> online?.inventory?.itemInMainHand?.itemMeta?.let {
                if (it.hasCustomModelData()) it.customModelData.toString() else "0"
            } ?: "0"

            "iteminhand_durability" -> online?.inventory?.itemInMainHand?.let { item ->
                val meta = item.itemMeta as? org.bukkit.inventory.meta.Damageable
                val max = item.type.maxDurability.toInt()
                if (max > 0 && meta != null) (max - meta.damage).coerceAtLeast(0).toString() else "0"
            } ?: "0"

            "iteminhand_maxdurability" -> online?.inventory?.itemInMainHand?.type?.maxDurability?.toString() ?: "0"
            "iteminhand_worth_one", "iteminhand_worthc_one" -> online?.inventory?.itemInMainHand?.let { item ->
                val price = worth?.getSellPrice(item.type) ?: 0.0
                if (lower.endsWith("c_one") && eco != null) eco.formatMoney(price) else "%.2f".format(price)
            } ?: "0"

            "iteminhand_worth", "iteminhand_worthc" -> online?.inventory?.itemInMainHand?.let { item ->
                val total = (worth?.getSellPrice(item.type) ?: 0.0) * item.amount
                if (lower.endsWith("worthc") && eco != null) eco.formatMoney(total) else "%.2f".format(total)
            } ?: "0"

            else -> null
        }
    }

    fun applyPlaceholders(player: Player?, template: String): String {
        val matcher = bracePattern.matcher(template)
        val sb = StringBuffer(template.length)
        while (matcher.find()) {
            val key = matcher.group(1)
            val resolved = resolveKey(player, key)
            if (resolved != null) {
                matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(resolved))
            } else {
                matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(matcher.group(0)))
            }
        }
        matcher.appendTail(sb)
        var resolved = sb.toString()

        if (player != null && isPapiEnabled()) {
            resolved = runCatching { PlaceholderAPI.setPlaceholders(player, resolved) }.getOrDefault(resolved)
        }
        return resolved
    }

    fun supportedKeys(): List<String> = SUPPORTED_KEYS

    companion object {
        private val SUPPORTED_KEYS = listOf(
            "online",
            "max_players",
            "tps_1",
            "tps_60",
            "tps_300",
            "random_player_name",
            "lastrandom_player_name",
            "player",
            "displayname",
            "nick",
            "user_cleannickname",
            "user_uuid",
            "ping",
            "world",
            "balance",
            "balance_formatted",
            "user_shortbalance",
            "playtime",
            "playtime_daily",
            "user_playtime_days",
            "user_playtime_hours",
            "user_playtime_hourst",
            "user_playtime_minutes",
            "user_playtime_seconds",
            "rank",
            "user_rank_name",
            "user_nextranks",
            "user_nextrankpercent",
            "user_canrankup",
            "user_prewards_count",
            "homes",
            "max_homes",
            "user_homelist",
            "vanished",
            "user_vanished_symbol",
            "muted",
            "jailed",
            "user_jailname",
            "user_jailtime",
            "user_jailreason",
            "user_jailedby",
            "user_cuffed",
            "god",
            "user_canfly",
            "user_flying",
            "user_tfly_formatted",
            "user_tgod_formatted",
            "user_flightcharge",
            "afk",
            "user_afk_symbol",
            "user_afk_msg",
            "user_afk_for",
            "user_afk_in",
            "votes",
            "user_dailyvotecount",
            "prefix",
            "suffix",
            "luckperms_group",
            "user_nameplate_prefix",
            "user_nameplate_suffix",
            "user_charges_left",
            "user_charges_max",
            "user_level",
            "user_totalexp",
            "user_exp",
            "user_expp",
            "user_missingexp",
            "user_missingexpp",
            "user_deathloc",
            "user_backloc",
            "user_inpvp",
            "user_mail_count",
            "iteminhand_type",
            "iteminhand_amount",
            "iteminhand_displayname",
            "iteminhand_durability",
            "iteminhand_maxdurability",
            "iteminhand_custommodeldata",
            "iteminhand_worth",
            "iteminhand_worth_one",
            "votetop_1_name",
            "votetop_1_votes",
        )

        fun formatShortNumber(value: Double): String {
            return when {
                value >= 1_000_000_000.0 -> "%.1fB".format(value / 1_000_000_000.0)
                value >= 1_000_000.0 -> "%.1fM".format(value / 1_000_000.0)
                value >= 1_000.0 -> "%.1fK".format(value / 1_000.0)
                else -> "%.0f".format(value)
            }
        }
    }
}
