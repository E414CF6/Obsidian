package obsidian.core.database

import java.util.*

data class PlayerMetaEntry(
    val uuid: UUID,
    val key: String,
    val value: String,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class TimedEffectRecord(
    val uuid: UUID,
    val effectType: String,
    val expiresAt: Long,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class ChatRoomRecord(
    val roomName: String,
    val ownerUuid: UUID?,
    val isPrivate: Boolean = false,
    val isLocked: Boolean = false,
    val isPersistent: Boolean = false,
    val membersCsv: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * Persists per-player arbitrary metadata key-value pairs (`/usermeta`).
 */
class PlayerMetaRepository(private val db: DatabaseManager) {

    private val tableName = db.table("player_meta")

    suspend fun findByUuid(uuid: UUID): Map<String, String> = db.query { conn ->
        val out = LinkedHashMap<String, String>()
        conn.prepareStatement("SELECT `meta_key`, `meta_value` FROM `$tableName` WHERE `uuid` = ? ORDER BY `meta_key` ASC;")
            .use { ps ->
                ps.setString(1, uuid.toString())
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        out[rs.getString("meta_key")] = rs.getString("meta_value") ?: ""
                    }
                }
            }
        out
    }

    suspend fun upsert(uuid: UUID, key: String, value: String) = db.query { conn ->
        val sql = when (db.dialect) {
            DatabaseDialect.SQLITE ->
                "INSERT INTO `$tableName` (`uuid`, `meta_key`, `meta_value`, `updated_at`) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(`uuid`, `meta_key`) DO UPDATE SET `meta_value` = excluded.`meta_value`, `updated_at` = excluded.`updated_at`;"

            DatabaseDialect.MYSQL, DatabaseDialect.MARIADB ->
                "INSERT INTO `$tableName` (`uuid`, `meta_key`, `meta_value`, `updated_at`) VALUES (?, ?, ?, ?) " +
                        "ON DUPLICATE KEY UPDATE `meta_value` = VALUES(`meta_value`), `updated_at` = VALUES(`updated_at`);"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, uuid.toString())
            ps.setString(2, key)
            ps.setString(3, value)
            ps.setLong(4, System.currentTimeMillis())
            ps.executeUpdate()
        }
    }

    suspend fun delete(uuid: UUID, key: String): Boolean = db.query { conn ->
        conn.prepareStatement("DELETE FROM `$tableName` WHERE `uuid` = ? AND LOWER(`meta_key`) = LOWER(?);").use { ps ->
            ps.setString(1, uuid.toString())
            ps.setString(2, key)
            ps.executeUpdate() > 0
        }
    }

    suspend fun deleteAll(uuid: UUID): Int = db.query { conn ->
        conn.prepareStatement("DELETE FROM `$tableName` WHERE `uuid` = ?;").use { ps ->
            ps.setString(1, uuid.toString())
            ps.executeUpdate()
        }
    }
}

/**
 * Persists serialized per-player `/options` toggles.
 */
class PlayerOptionsRepository(private val db: DatabaseManager) {

    private val tableName = db.table("player_options")

    suspend fun loadRaw(uuid: UUID): String? = db.query { conn ->
        conn.prepareStatement("SELECT `options_data` FROM `$tableName` WHERE `uuid` = ? LIMIT 1;").use { ps ->
            ps.setString(1, uuid.toString())
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getString("options_data") else null
            }
        }
    }

    suspend fun saveRaw(uuid: UUID, serialized: String) = db.query { conn ->
        val sql = when (db.dialect) {
            DatabaseDialect.SQLITE ->
                "INSERT INTO `$tableName` (`uuid`, `options_data`, `updated_at`) VALUES (?, ?, ?) " +
                        "ON CONFLICT(`uuid`) DO UPDATE SET `options_data` = excluded.`options_data`, `updated_at` = excluded.`updated_at`;"

            DatabaseDialect.MYSQL, DatabaseDialect.MARIADB ->
                "INSERT INTO `$tableName` (`uuid`, `options_data`, `updated_at`) VALUES (?, ?, ?) " +
                        "ON DUPLICATE KEY UPDATE `options_data` = VALUES(`options_data`), `updated_at` = VALUES(`updated_at`);"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, uuid.toString())
            ps.setString(2, serialized)
            ps.setLong(3, System.currentTimeMillis())
            ps.executeUpdate()
        }
    }
}

/**
 * Persists timed flight (`TFLY`) and god mode (`TGOD`) expirations across restarts.
 */
class TimedEffectRepository(private val db: DatabaseManager) {

    private val tableName = db.table("timed_effects")

    suspend fun findByUuid(uuid: UUID): List<TimedEffectRecord> = db.query { conn ->
        val out = mutableListOf<TimedEffectRecord>()
        conn.prepareStatement("SELECT * FROM `$tableName` WHERE `uuid` = ?;").use { ps ->
            ps.setString(1, uuid.toString())
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out.add(
                        TimedEffectRecord(
                            uuid = UUID.fromString(rs.getString("uuid")),
                            effectType = rs.getString("effect_type"),
                            expiresAt = rs.getLong("expires_at"),
                            updatedAt = rs.getLong("updated_at"),
                        )
                    )
                }
            }
        }
        out
    }

    suspend fun upsert(record: TimedEffectRecord) = db.query { conn ->
        val sql = when (db.dialect) {
            DatabaseDialect.SQLITE ->
                "INSERT INTO `$tableName` (`uuid`, `effect_type`, `expires_at`, `updated_at`) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(`uuid`, `effect_type`) DO UPDATE SET `expires_at` = excluded.`expires_at`, `updated_at` = excluded.`updated_at`;"

            DatabaseDialect.MYSQL, DatabaseDialect.MARIADB ->
                "INSERT INTO `$tableName` (`uuid`, `effect_type`, `expires_at`, `updated_at`) VALUES (?, ?, ?, ?) " +
                        "ON DUPLICATE KEY UPDATE `expires_at` = VALUES(`expires_at`), `updated_at` = VALUES(`updated_at`);"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, record.uuid.toString())
            ps.setString(2, record.effectType)
            ps.setLong(3, record.expiresAt)
            ps.setLong(4, record.updatedAt)
            ps.executeUpdate()
        }
    }

    suspend fun delete(uuid: UUID, effectType: String) = db.query { conn ->
        conn.prepareStatement("DELETE FROM `$tableName` WHERE `uuid` = ? AND `effect_type` = ?;").use { ps ->
            ps.setString(1, uuid.toString())
            ps.setString(2, effectType)
            ps.executeUpdate()
        }
    }
}

/**
 * Persists persistent chat rooms (`/chat`).
 */
class ChatRoomRepository(private val db: DatabaseManager) {

    private val tableName = db.table("chat_rooms")

    suspend fun findAll(): List<ChatRoomRecord> = db.query { conn ->
        val out = mutableListOf<ChatRoomRecord>()
        conn.prepareStatement("SELECT * FROM `$tableName` ORDER BY `room_name` ASC;").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out.add(
                        ChatRoomRecord(
                            roomName = rs.getString("room_name"),
                            ownerUuid = rs.getString("owner_uuid")?.takeIf { it.isNotBlank() }
                                ?.let { UUID.fromString(it) },
                            isPrivate = rs.getBoolean("is_private"),
                            isLocked = rs.getBoolean("is_locked"),
                            isPersistent = rs.getBoolean("is_persistent"),
                            membersCsv = rs.getString("members_csv") ?: "",
                            updatedAt = rs.getLong("updated_at"),
                        )
                    )
                }
            }
        }
        out
    }

    suspend fun upsert(record: ChatRoomRecord) = db.query { conn ->
        val sql = when (db.dialect) {
            DatabaseDialect.SQLITE ->
                "INSERT INTO `$tableName` (`room_name`, `owner_uuid`, `is_private`, `is_locked`, `is_persistent`, `members_csv`, `updated_at`) VALUES (?, ?, ?, ?, ?, ?, ?) " +
                        "ON CONFLICT(`room_name`) DO UPDATE SET `owner_uuid` = excluded.`owner_uuid`, `is_private` = excluded.`is_private`, `is_locked` = excluded.`is_locked`, `is_persistent` = excluded.`is_persistent`, `members_csv` = excluded.`members_csv`, `updated_at` = excluded.`updated_at`;"

            DatabaseDialect.MYSQL, DatabaseDialect.MARIADB ->
                "INSERT INTO `$tableName` (`room_name`, `owner_uuid`, `is_private`, `is_locked`, `is_persistent`, `members_csv`, `updated_at`) VALUES (?, ?, ?, ?, ?, ?, ?) " +
                        "ON DUPLICATE KEY UPDATE `owner_uuid` = VALUES(`owner_uuid`), `is_private` = VALUES(`is_private`), `is_locked` = VALUES(`is_locked`), `is_persistent` = VALUES(`is_persistent`), `members_csv` = VALUES(`members_csv`), `updated_at` = VALUES(`updated_at`);"
        }
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, record.roomName)
            ps.setString(2, record.ownerUuid?.toString())
            ps.setBoolean(3, record.isPrivate)
            ps.setBoolean(4, record.isLocked)
            ps.setBoolean(5, record.isPersistent)
            ps.setString(6, record.membersCsv)
            ps.setLong(7, record.updatedAt)
            ps.executeUpdate()
        }
    }

    suspend fun delete(roomName: String) = db.query { conn ->
        conn.prepareStatement("DELETE FROM `$tableName` WHERE LOWER(`room_name`) = LOWER(?);").use { ps ->
            ps.setString(1, roomName)
            ps.executeUpdate()
        }
    }
}
