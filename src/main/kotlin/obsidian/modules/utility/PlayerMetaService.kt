package obsidian.modules.utility

import obsidian.core.ObsidianContext
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages arbitrary per-player string/numeric metadata (`/usermeta`) backed by `player_meta`.
 */
class PlayerMetaService(private val context: ObsidianContext) {

    private val cache = ConcurrentHashMap<UUID, LinkedHashMap<String, String>>()

    suspend fun getAll(uuid: UUID): Map<String, String> {
        cache[uuid]?.let { return it.toMap() }
        val loaded = LinkedHashMap(context.playerMetaRepository.findByUuid(uuid))
        cache[uuid] = loaded
        return loaded.toMap()
    }

    suspend fun set(uuid: UUID, key: String, value: String) {
        val map = cache.computeIfAbsent(uuid) { LinkedHashMap() }
        synchronized(map) {
            map[key] = value
        }
        context.playerMetaRepository.upsert(uuid, key, value)
    }

    suspend fun increment(uuid: UUID, key: String, delta: Double): Double {
        val currentMap = getAll(uuid)
        val cur = currentMap[key]?.toDoubleOrNull() ?: 0.0
        val next = cur + delta
        val formatted =
            if (next % 1.0 == 0.0) next.toLong().toString() else "%.4f".format(next).trimEnd('0').trimEnd('.')
        set(uuid, key, formatted)
        return next
    }

    suspend fun remove(uuid: UUID, key: String): Boolean {
        cache[uuid]?.let { map ->
            synchronized(map) {
                map.keys.removeIf { it.equals(key, ignoreCase = true) }
            }
        }
        return context.playerMetaRepository.delete(uuid, key)
    }

    suspend fun clear(uuid: UUID): Int {
        cache.remove(uuid)
        return context.playerMetaRepository.deleteAll(uuid)
    }

    fun evictCache(uuid: UUID) {
        cache.remove(uuid)
    }
}
