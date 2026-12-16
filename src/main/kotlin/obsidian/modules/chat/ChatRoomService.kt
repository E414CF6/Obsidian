package obsidian.modules.chat

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import obsidian.core.ObsidianContext
import obsidian.core.database.ChatRoomRecord
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages CMI-style multi-user chat rooms (`/chat create|join|leave|invite|kick|list|listrooms`)
 * backed by `chat_rooms` for persistent rooms.
 */
class ChatRoomService(private val context: ObsidianContext) {

    data class ChatRoom(
        val name: String,
        var ownerUuid: UUID?,
        var isPrivate: Boolean = false,
        var isLocked: Boolean = false,
        var isPersistent: Boolean = false,
        val members: MutableSet<UUID> = ConcurrentHashMap.newKeySet(),
        val invited: MutableSet<UUID> = ConcurrentHashMap.newKeySet(),
    )

    private val rooms = ConcurrentHashMap<String, ChatRoom>()
    private val playerRoom = ConcurrentHashMap<UUID, String>()

    fun loadPersistent() {
        val loaded = runBlocking { context.chatRoomRepository.findAll() }
        for (rec in loaded) {
            val members = ConcurrentHashMap.newKeySet<UUID>()
            rec.membersCsv.split(',').filter { it.isNotBlank() }.forEach { id ->
                runCatching { UUID.fromString(id.trim()) }.getOrNull()?.let { members.add(it) }
            }
            val key = rec.roomName.lowercase()
            rooms[key] = ChatRoom(
                name = rec.roomName,
                ownerUuid = rec.ownerUuid,
                isPrivate = rec.isPrivate,
                isLocked = rec.isLocked,
                isPersistent = rec.isPersistent,
                members = members,
            )
            members.forEach { playerRoom[it] = key }
        }
    }

    fun getPlayerRoom(uuid: UUID): ChatRoom? = playerRoom[uuid]?.let { rooms[it] }

    fun getRoom(name: String): ChatRoom? = rooms[name.lowercase()]

    fun getAllRooms(): List<ChatRoom> = rooms.values.sortedBy { it.name.lowercase() }

    fun createRoom(
        owner: Player,
        name: String,
        isPrivate: Boolean = false,
        isLocked: Boolean = false,
        isPersistent: Boolean = false,
    ): ChatRoom? {
        val key = name.lowercase()
        if (rooms.containsKey(key)) return null
        leaveRoom(owner.uniqueId)
        val room = ChatRoom(
            name = name,
            ownerUuid = owner.uniqueId,
            isPrivate = isPrivate,
            isLocked = isLocked,
            isPersistent = isPersistent,
        ).apply { members.add(owner.uniqueId) }
        rooms[key] = room
        playerRoom[owner.uniqueId] = key
        if (isPersistent) persistRoomAsync(room)
        return room
    }

    fun joinRoom(player: Player, name: String): JoinResult {
        val key = name.lowercase()
        val room = rooms[key] ?: return JoinResult.NOT_FOUND
        if (room.isLocked && room.ownerUuid != player.uniqueId && !player.hasPermission("obsidian.admin")) {
            return JoinResult.LOCKED
        }
        if (room.isPrivate && !room.invited.contains(player.uniqueId) && room.ownerUuid != player.uniqueId &&
            !player.hasPermission("obsidian.admin")
        ) {
            return JoinResult.PRIVATE_NO_INVITE
        }
        leaveRoom(player.uniqueId)
        room.invited.remove(player.uniqueId)
        room.members.add(player.uniqueId)
        playerRoom[player.uniqueId] = key
        if (room.isPersistent) persistRoomAsync(room)
        return JoinResult.JOINED
    }

    fun leaveRoom(uuid: UUID): ChatRoom? {
        val key = playerRoom.remove(uuid) ?: return null
        val room = rooms[key] ?: return null
        room.members.remove(uuid)
        if (room.members.isEmpty() && !room.isPersistent) {
            rooms.remove(key)
        } else if (room.isPersistent) {
            persistRoomAsync(room)
        }
        return room
    }

    fun invitePlayer(room: ChatRoom, targetUuid: UUID) {
        room.invited.add(targetUuid)
    }

    fun kickPlayer(room: ChatRoom, targetUuid: UUID): Boolean {
        if (!room.members.remove(targetUuid)) return false
        playerRoom.remove(targetUuid, room.name.lowercase())
        if (room.isPersistent) persistRoomAsync(room)
        return true
    }

    fun onlineMembers(room: ChatRoom): List<Player> =
        room.members.mapNotNull { Bukkit.getPlayer(it) }.filter { it.isOnline }

    private fun persistRoomAsync(room: ChatRoom) {
        val rec = ChatRoomRecord(
            roomName = room.name,
            ownerUuid = room.ownerUuid,
            isPrivate = room.isPrivate,
            isLocked = room.isLocked,
            isPersistent = room.isPersistent,
            membersCsv = room.members.joinToString(",") { it.toString() },
        )
        context.scheduler.asyncScope.launch {
            runCatching { context.chatRoomRepository.upsert(rec) }
        }
    }

    enum class JoinResult {
        JOINED,
        NOT_FOUND,
        LOCKED,
        PRIVATE_NO_INVITE,
    }
}
