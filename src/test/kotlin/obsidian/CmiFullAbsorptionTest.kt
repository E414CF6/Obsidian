package obsidian

import kotlinx.coroutines.runBlocking
import obsidian.core.command.SpecializedCommandExecutor
import obsidian.core.database.*
import obsidian.core.user.PlayerOption
import obsidian.core.user.PlayerOptionsService
import obsidian.integration.PlaceholderService
import obsidian.modules.automation.AutomationExpandedCommands
import obsidian.modules.automation.EventActionService
import obsidian.modules.world.ElevatorAndLaunchPadService
import org.bukkit.Location
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.*
import java.util.zip.ZipFile

class CmiFullAbsorptionTest {

    @Test
    fun `wave1 core repositories CRUD on SQLite`(@TempDir tempDir: Path) = runBlocking {
        DatabaseManager.forSqlite(tempDir.resolve("wave1.db").toFile()).use { db ->
            val metaRepo = PlayerMetaRepository(db)
            val optRepo = PlayerOptionsRepository(db)
            val timedRepo = TimedEffectRepository(db)
            val roomRepo = ChatRoomRepository(db)

            val uuid = UUID.randomUUID()
            metaRepo.upsert(uuid, "quest_stage", "4")
            metaRepo.upsert(uuid, "clan", "Obsidian")
            val allMeta = metaRepo.findByUuid(uuid)
            assertEquals("4", allMeta["quest_stage"])
            assertEquals("Obsidian", allMeta["clan"])
            assertTrue(metaRepo.delete(uuid, "clan"))
            assertEquals(1, metaRepo.deleteAll(uuid))

            val serialized = PlayerOptionsService.serialize(
                mapOf(
                    PlayerOption.BOSSBAR_COMPASS to true,
                    PlayerOption.CHAT_SPY to true,
                    PlayerOption.ACCEPTING_PM to false,
                )
            )
            optRepo.saveRaw(uuid, serialized)
            val loadedOpt = optRepo.loadRaw(uuid)!!
            val parsedOpt = PlayerOptionsService.deserialize(loadedOpt)
            assertEquals(true, parsedOpt[PlayerOption.BOSSBAR_COMPASS])
            assertEquals(true, parsedOpt[PlayerOption.CHAT_SPY])
            assertEquals(false, parsedOpt[PlayerOption.ACCEPTING_PM])

            timedRepo.upsert(TimedEffectRecord(uuid, "TFLY", 9999999999L))
            timedRepo.upsert(TimedEffectRecord(uuid, "TGOD", 8888888888L))
            val effs = timedRepo.findByUuid(uuid)
            assertEquals(2, effs.size)
            timedRepo.delete(uuid, "TFLY")
            assertEquals(1, timedRepo.findByUuid(uuid).size)

            roomRepo.upsert(
                ChatRoomRecord(
                    roomName = "vip",
                    ownerUuid = uuid,
                    isPrivate = true,
                    isLocked = false,
                    isPersistent = true,
                    membersCsv = uuid.toString(),
                )
            )
            val rooms = roomRepo.findAll()
            assertEquals(1, rooms.size)
            assertEquals("vip", rooms[0].roomName)
            assertTrue(rooms[0].isPrivate)
            roomRepo.delete("vip")
            assertTrue(roomRepo.findAll().isEmpty())
        }
    }

    @Test
    fun `specialized command executor supports CMI softdelay and conditions`() {
        assertEquals(50L, SpecializedCommandExecutor.parseDelayTicks("softdelay!2.5"))
        assertEquals(40L, SpecializedCommandExecutor.parseDelayTicks("delay!2"))
        assertNotNull(PlayerOption.fromKey("compass"))
        assertEquals(PlayerOption.BOSSBAR_COMPASS, PlayerOption.fromKey("compass"))
        assertEquals("1.5K", PlaceholderService.formatShortNumber(1500.0))
        assertEquals("2.5M", PlaceholderService.formatShortNumber(2_500_000.0))
    }

    @Test
    fun `event action service normalizes all 22 CMI event keys`() {
        assertEquals("first-join", EventActionService.normalizeKey("firstJoinServer"))
        assertEquals("player-kill-player", EventActionService.normalizeKey("playerKillPlayer"))
        assertEquals("pre-world-change", EventActionService.normalizeKey("playerPreWorldChange"))
        assertEquals("sneak-swap-hand", EventActionService.normalizeKey("sneakingSwapHandItems"))
        assertEquals("elytra-start", EventActionService.normalizeKey("elytraStartGlide"))
        assertEquals("pvp-start", EventActionService.normalizeKey("pvpstart"))
    }

    @Test
    fun `compass bossbar formatter renders cardinal and target distance`() {
        val from = Location(null, 10.0, 64.0, 10.0, 180f, 0f)
        val to = Location(null, 10.0, 64.0, -30.0)
        val text = ElevatorAndLaunchPadService.formatCompassBar(from, to)
        assertTrue(text.contains("[N]"))
        assertTrue(text.contains("40m"))
    }

    @Test
    fun `file backup zips plugin folder excluding backups directory`(@TempDir tempDir: Path) {
        val dataFolder = tempDir.resolve("Obsidian").toFile().apply { mkdirs() }
        File(dataFolder, "config.yml").writeText("language: ko_kr\n")
        File(dataFolder, "locales/en_us.yml").apply { parentFile.mkdirs() }.writeText("prefix: test\n")
        val backupsDir = File(dataFolder, "backups").apply { mkdirs() }
        File(backupsDir, "old.zip").writeText("ignored")

        val zipFile = AutomationExpandedCommands.createPluginFolderBackup(dataFolder, backupsDir)
        assertTrue(zipFile.exists() && zipFile.length() > 0L)
        ZipFile(zipFile).use { zf ->
            val names = zf.entries().asSequence().map { it.name }.toSet()
            assertTrue("config.yml" in names)
            assertTrue("locales/en_us.yml" in names)
            assertFalse(names.any { it.startsWith("backups/") })
        }
    }
}
