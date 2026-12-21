package obsidian.modules.chat

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import obsidian.core.ObsidianContext
import obsidian.core.text.TextFormatter
import org.bukkit.*
import org.bukkit.entity.Player
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Handles rich toasts, timed boss bar announcements, countdowns, and sound broadcasting.
 */
class NotificationService(private val context: ObsidianContext) {

    private data class ActiveBar(
        val bar: BossBar,
        val viewers: List<Player>,
        @Volatile var task: ScheduledTask? = null,
    )

    private val activeBars = ConcurrentHashMap<UUID, ActiveBar>()
    private val activeCounters = ConcurrentHashMap<String, ScheduledTask>()
    private val toastCounter = AtomicInteger(1)

    fun sendBossBar(
        players: Collection<Player>,
        message: String,
        durationSeconds: Int,
        color: BossBar.Color = BossBar.Color.YELLOW,
    ) {
        val viewerList = players.toList()
        if (viewerList.isEmpty()) return
        val title = TextFormatter.format(message)
        val bar = BossBar.bossBar(title, 1.0f, color, BossBar.Overlay.PROGRESS)
        for (player in viewerList) {
            context.scheduler.runForEntity(player) {
                if (player.isOnline) player.showBossBar(bar)
            }
        }

        val step = 1.0f / (durationSeconds.toFloat().coerceAtLeast(1f))
        var currentProgress = 1.0f

        val taskUuid = UUID.randomUUID()
        val entry = ActiveBar(bar, viewerList)
        activeBars[taskUuid] = entry

        val task = context.scheduler.runAsyncTimer(1L, 1L) {
            currentProgress -= step
            if (currentProgress <= 0.0f) {
                activeBars.remove(taskUuid)?.task?.cancel()
                for (player in viewerList) {
                    context.scheduler.runForEntity(player) {
                        if (player.isOnline) player.hideBossBar(bar)
                    }
                }
            } else {
                bar.progress(currentProgress.coerceIn(0.0f, 1.0f))
            }
        }
        entry.task = task
        // In case expiry already removed the entry before assignment completed
        if (!activeBars.containsKey(taskUuid)) {
            task.cancel()
        }
    }

    fun shutdown() {
        val bars = activeBars.values.toList()
        activeBars.clear()
        for (entry in bars) {
            entry.task?.cancel()
            for (player in entry.viewers) {
                runCatching {
                    if (player.isOnline) player.hideBossBar(entry.bar)
                }
            }
        }
        val counters = activeCounters.values.toList()
        activeCounters.clear()
        for (task in counters) {
            task.cancel()
        }
    }

    fun startCountdown(
        players: Collection<Player>,
        seconds: Int,
        message: String,
    ): String {
        val id = UUID.randomUUID().toString().substring(0, 8)
        var remaining = seconds.coerceAtLeast(1)
        val initialSeconds = remaining.toFloat()

        val bar = BossBar.bossBar(
            context.locale.component(
                "chat.countdown-bar",
                mapOf("message" to message, "seconds" to remaining.toString())
            ),
            1.0f,
            BossBar.Color.RED,
            BossBar.Overlay.NOTCHED_10,
        )
        for (p in players) p.showBossBar(bar)

        val task = context.scheduler.runAsyncTimer(1L, 1L) {
            remaining--
            if (remaining <= 0) {
                stopCountdown(id)
                for (p in players) {
                    if (p.isOnline) {
                        p.hideBossBar(bar)
                        p.showTitle(
                            net.kyori.adventure.title.Title.title(
                                context.locale.component("chat.countdown-go"),
                                Component.empty(),
                            )
                        )
                    }
                }
            } else {
                bar.name(
                    context.locale.component(
                        "chat.countdown-bar",
                        mapOf("message" to message, "seconds" to remaining.toString()),
                    )
                )
                bar.progress((remaining / initialSeconds).coerceIn(0.0f, 1.0f))
            }
        }
        activeCounters[id] = task
        return id
    }

    fun stopCountdown(id: String): Boolean {
        val task = activeCounters.remove(id) ?: return false
        task.cancel()
        return true
    }

    fun playSound(
        players: Collection<Player>,
        soundName: String,
        volume: Float = 1.0f,
        pitch: Float = 1.0f,
    ) {
        val formattedKey = soundName.lowercase().replace('.', '_').let {
            if (':' in it) it else "minecraft:$it"
        }
        val nsKey = NamespacedKey.fromString(formattedKey) ?: return
        val sound = Registry.SOUNDS.get(nsKey) ?: return

        for (player in players) {
            context.scheduler.runForEntity(player) {
                player.playSound(player.location, sound, SoundCategory.MASTER, volume, pitch)
            }
        }
    }

    fun sendToast(
        players: Collection<Player>,
        icon: Material,
        title: String,
        frameType: String = "task",
    ) {
        val recipients = players.toList()
        if (recipients.isEmpty()) return
        val toastId = toastCounter.getAndIncrement()
        val key = NamespacedKey(context.plugin, "toast_$toastId")
        val iconKey = escapeJson(icon.key.asString())
        val frame = when (frameType.lowercase()) {
            "goal" -> "goal"
            "challenge" -> "challenge"
            else -> "task"
        }
        val escapedTitle = escapeJson(title)

        val json = """
        {
          "criteria": { "auto": { "trigger": "minecraft:impossible" } },
          "display": {
            "icon": { "id": "$iconKey" },
            "title": { "text": "$escapedTitle" },
            "description": { "text": "" },
            "background": "minecraft:textures/gui/advancements/backgrounds/adventure.png",
            "frame": "$frame",
            "announce_to_chat": false,
            "show_toast": true,
            "hidden": true
          }
        }
        """.trimIndent()

        try {
            val adv = Bukkit.getUnsafe().loadAdvancement(key, json) ?: return
            for (player in recipients) {
                context.scheduler.runForEntity(player) {
                    if (!player.isOnline) return@runForEntity
                    val progress = player.getAdvancementProgress(adv)
                    progress.awardCriteria("auto")
                    context.scheduler.runForEntityDelayed(player, 40L) {
                        if (player.isOnline) {
                            runCatching { progress.revokeCriteria("auto") }
                        }
                    }
                }
            }
            context.scheduler.runGlobalDelayed(45L) {
                runCatching { Bukkit.getUnsafe().removeAdvancement(key) }
            }
        } catch (_: Throwable) {
            // Fallback to title/actionbar if unsafe advancement loading is restricted
            val comp = TextFormatter.format("<yellow>[!]</yellow> <white>$title</white>")
            for (player in recipients) {
                context.actionBar.pushTransient(player, comp)
            }
        }
    }

    companion object {
        fun escapeJson(raw: String): String {
            val sb = StringBuilder(raw.length + 16)
            for (ch in raw) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            return sb.toString()
        }
    }
}
