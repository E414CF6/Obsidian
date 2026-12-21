package obsidian.integration

import obsidian.core.ObsidianContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/**
 * Lightweight asynchronous Discord Webhook dispatcher using JDK 25 `HttpClient` (no external dependencies).
 */
class DiscordWebhookService(private val context: ObsidianContext) {

    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Volatile
    var webhookUrl: String = ""
        private set

    @Volatile
    var username: String = "Obsidian"
        private set

    @Volatile
    private var parsedUri: URI? = null

    init {
        reload()
    }

    fun reload() {
        val raw = context.config.raw
        webhookUrl = raw.getString("discord.webhook-url", "")?.trim() ?: ""
        username = raw.getString("discord.username", "Obsidian") ?: "Obsidian"
        parsedUri = parseWebhookUri(webhookUrl) { msg ->
            context.plugin.logger.warning(msg)
        }
    }

    fun isConfigured(): Boolean = parsedUri != null

    fun sendEmbedAsync(title: String, description: String, colorRgb: Int = 0x7C3AED) {
        val uri = parsedUri ?: return
        val payload = buildEmbedJson(username, title, description, colorRgb)
        val request = runCatching {
            HttpRequest.newBuilder().uri(uri).timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload)).build()
        }.onFailure { err ->
            context.plugin.logger.warning("Discord webhook request build failed: ${err.message}")
        }.getOrNull() ?: return

        client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).exceptionally { err ->
            context.plugin.logger.warning("Discord webhook failed: ${err.message}")
            null
        }
    }

    companion object {
        internal fun parseWebhookUri(rawUrl: String, onError: ((String) -> Unit)? = null): URI? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return null
            if (!trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("http://", ignoreCase = true)
            ) {
                return null
            }
            return runCatching { URI.create(trimmed) }
                .onFailure { err ->
                    onError?.invoke("Invalid Discord webhook URL '$trimmed': ${err.message}")
                }
                .getOrNull()
        }

        internal fun buildEmbedJson(
            botUsername: String,
            title: String,
            description: String,
            colorRgb: Int,
        ): String {
            return buildString {
                append("{")
                append("\"username\":\"").append(escapeJson(botUsername)).append("\",")
                append("\"embeds\":[{")
                append("\"title\":\"").append(escapeJson(title)).append("\",")
                append("\"description\":\"").append(escapeJson(description)).append("\",")
                append("\"color\":").append(colorRgb and 0xFFFFFF).append(",")
                append("\"timestamp\":\"").append(Instant.now().toString()).append("\"")
                append("}]}")
            }
        }

        internal fun escapeJson(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}
