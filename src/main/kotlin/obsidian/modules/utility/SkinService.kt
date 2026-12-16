package obsidian.modules.utility

import com.destroystokyo.paper.profile.ProfileProperty
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import obsidian.core.ObsidianContext
import org.bukkit.entity.Player
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * Resolves and caches Mojang/Ashcon skin texture properties asynchronously using Paper's [com.destroystokyo.paper.profile.PlayerProfile] API.
 */
class SkinService(private val context: ObsidianContext) {

    data class SkinTexture(
        val ownerName: String,
        val value: String,
        val signature: String?,
        val fetchedAt: Long = System.currentTimeMillis(),
    )

    private val cache = ConcurrentHashMap<String, SkinTexture>()
    private val httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    private val idPattern = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F]{32})\"")
    private val namePattern = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"")
    private val valuePattern = Pattern.compile("\"value\"\\s*:\\s*\"([^\"]+)\"")
    private val sigPattern = Pattern.compile("\"signature\"\\s*:\\s*\"([^\"]+)\"")

    @Volatile
    var cacheTtlMillis: Long = 3_600_000L
        private set

    init {
        reload()
    }

    fun reload() {
        val minutes = context.config.raw.getLong("skin.cache-minutes", 60L).coerceAtLeast(1L)
        cacheTtlMillis = minutes * 60_000L
    }

    fun applySkin(target: Player, skinName: String, onDone: (Boolean) -> Unit) {
        val clean = skinName.trim()
        if (clean.equals("off", true) || clean.equals("reset", true) || clean.equals("clear", true)) {
            resetSkin(target, onDone)
            return
        }
        val effectiveName = if (clean.equals("update", true)) target.name else clean
        val cached = cache[effectiveName.lowercase()]
        if (cached != null && !clean.equals(
                "update",
                true
            ) && (System.currentTimeMillis() - cached.fetchedAt) < cacheTtlMillis
        ) {
            applyTextureToPlayer(target, cached)
            onDone(true)
            return
        }
        context.scheduler.asyncScope.launch {
            val fetched = fetchSkinTexture(effectiveName)
            if (fetched == null) {
                context.scheduler.runForEntity(target) { onDone(false) }
                return@launch
            }
            cache[effectiveName.lowercase()] = fetched
            context.scheduler.runForEntity(target) {
                if (!target.isOnline) {
                    onDone(false)
                    return@runForEntity
                }
                applyTextureToPlayer(target, fetched)
                onDone(true)
            }
        }
    }

    fun resetSkin(target: Player, onDone: (Boolean) -> Unit) {
        context.scheduler.runForEntity(target) {
            if (!target.isOnline) {
                onDone(false)
                return@runForEntity
            }
            val profile = target.playerProfile
            profile.removeProperty("textures")
            target.setPlayerProfile(profile)
            onDone(true)
        }
    }

    private fun applyTextureToPlayer(target: Player, texture: SkinTexture) {
        val profile = target.playerProfile
        profile.removeProperty("textures")
        val prop = if (texture.signature != null) {
            ProfileProperty("textures", texture.value, texture.signature)
        } else {
            ProfileProperty("textures", texture.value)
        }
        profile.setProperty(prop)
        target.setPlayerProfile(profile)
    }

    internal suspend fun fetchSkinTexture(username: String): SkinTexture? = withContext(Dispatchers.IO) {
        runCatching {
            val uuidReq = HttpRequest.newBuilder()
                .uri(URI.create("https://api.mojang.com/users/profiles/minecraft/$username"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build()
            val uuidResp = httpClient.send(uuidReq, HttpResponse.BodyHandlers.ofString())
            if (uuidResp.statusCode() != 200) return@runCatching null
            val idMatcher = idPattern.matcher(uuidResp.body())
            if (!idMatcher.find()) return@runCatching null
            val uuidNoDash = idMatcher.group(1)
            val resolvedName = namePattern.matcher(uuidResp.body()).let {
                if (it.find()) it.group(1) else username
            }

            val texReq = HttpRequest.newBuilder()
                .uri(URI.create("https://sessionserver.mojang.com/session/minecraft/profile/$uuidNoDash?unsigned=false"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build()
            val texResp = httpClient.send(texReq, HttpResponse.BodyHandlers.ofString())
            if (texResp.statusCode() != 200) return@runCatching null
            val body = texResp.body()
            val valMatcher = valuePattern.matcher(body)
            if (!valMatcher.find()) return@runCatching null
            val sigMatcher = sigPattern.matcher(body)
            val sig = if (sigMatcher.find()) sigMatcher.group(1) else null
            SkinTexture(resolvedName, valMatcher.group(1), sig)
        }.getOrNull()
    }
}
