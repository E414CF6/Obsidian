package obsidian.integration

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import java.lang.reflect.Method

/**
 * Reflection-safe soft integration with LuckPerms API (when installed) to resolve player prefixes,
 * suffixes, and primary groups without hard compile/runtime class coupling.
 */
class LuckPermsHook {

    private class ReflectedHandles(
        val api: Any,
        val getPlayerAdapterMethod: Method,
        val adapterGetMetaDataMethod: Method,
        val adapterGetUserMethod: Method,
        val getPrefixMethod: Method,
        val getSuffixMethod: Method,
        val getPrimaryGroupMethod: Method,
    )

    @Volatile
    private var handles: ReflectedHandles? = null

    fun isAvailable(): Boolean = Bukkit.getPluginManager().isPluginEnabled("LuckPerms")

    fun getPrefix(player: Player): String = resolveMeta(player)?.first ?: ""

    fun getSuffix(player: Player): String = resolveMeta(player)?.second ?: ""

    fun getPrimaryGroup(player: Player): String? {
        if (!isAvailable()) return null
        return runCatching {
            val h = ensureInitialized()
            val adapter = h.getPlayerAdapterMethod.invoke(h.api, Player::class.java) ?: return null
            val user = h.adapterGetUserMethod.invoke(adapter, player) ?: return null
            h.getPrimaryGroupMethod.invoke(user) as? String
        }.getOrNull()
    }

    fun getGroupWeight(player: Player): Int {
        if (!isAvailable()) return 0
        return runCatching {
            val h = ensureInitialized()
            val groupName = getPrimaryGroup(player) ?: return 0
            val getGroupManagerMethod = h.api.javaClass.getMethod("getGroupManager")
            val groupManager = getGroupManagerMethod.invoke(h.api) ?: return 0
            val getGroupMethod = groupManager.javaClass.getMethod("getGroup", String::class.java)
            val group = getGroupMethod.invoke(groupManager, groupName) ?: return 0
            val getWeightMethod = group.javaClass.getMethod("getWeight")
            val optInt = getWeightMethod.invoke(group)
            if (optInt is java.util.OptionalInt) {
                if (optInt.isPresent) optInt.asInt else 0
            } else if (optInt is Number) {
                optInt.toInt()
            } else 0
        }.getOrDefault(0)
    }

    private fun resolveMeta(player: Player): Pair<String, String>? {
        if (!isAvailable()) return null
        return runCatching {
            val h = ensureInitialized()
            val adapter = h.getPlayerAdapterMethod.invoke(h.api, Player::class.java) ?: return null
            val metaData = h.adapterGetMetaDataMethod.invoke(adapter, player) ?: return null
            val prefix = (h.getPrefixMethod.invoke(metaData) as? String) ?: ""
            val suffix = (h.getSuffixMethod.invoke(metaData) as? String) ?: ""
            prefix to suffix
        }.getOrNull()
    }

    @Synchronized
    private fun ensureInitialized(): ReflectedHandles {
        handles?.let { return it }
        val providerClass = Class.forName("net.luckperms.api.LuckPermsProvider")
        val api = providerClass.getMethod("get").invoke(null)
        val apiClass = Class.forName("net.luckperms.api.LuckPerms")
        val adapterClass = Class.forName("net.luckperms.api.platform.PlayerAdapter")
        val metaClass = Class.forName("net.luckperms.api.cacheddata.CachedMetaData")
        val userClass = Class.forName("net.luckperms.api.model.user.User")

        val initialized = ReflectedHandles(
            api = api,
            getPlayerAdapterMethod = apiClass.getMethod("getPlayerAdapter", Class::class.java),
            adapterGetMetaDataMethod = adapterClass.getMethod("getMetaData", Any::class.java),
            adapterGetUserMethod = adapterClass.getMethod("getUser", Any::class.java),
            getPrefixMethod = metaClass.getMethod("getPrefix"),
            getSuffixMethod = metaClass.getMethod("getSuffix"),
            getPrimaryGroupMethod = userClass.getMethod("getPrimaryGroup"),
        )
        handles = initialized
        return initialized
    }
}
