package obsidian

import kotlinx.coroutines.runBlocking
import obsidian.core.database.DatabaseManager
import obsidian.core.database.DeliveryRecord
import obsidian.core.database.DeliveryRepository
import obsidian.modules.chat.*
import obsidian.modules.moderation.ItemSearchCriteria
import obsidian.modules.playtime.RankRequirementEvaluator
import obsidian.modules.visual.*
import org.bukkit.Axis
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Rail
import org.bukkit.block.data.type.Door
import org.bukkit.block.data.type.Stairs
import org.bukkit.event.entity.EntityDamageEvent.DamageCause
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.*

class CleanRoomDepthUpgradesTest {

    @Test
    fun `BlockOrientationTransformer mirrors and rotates faces, axes, rails, stairs, and doors`() {
        assertEquals(
            BlockFace.WEST,
            BlockOrientationTransformer.mirrorFace(BlockFace.EAST, flipX = true, flipZ = false)
        )
        assertEquals(
            BlockFace.SOUTH,
            BlockOrientationTransformer.mirrorFace(BlockFace.NORTH, flipX = false, flipZ = true)
        )
        assertEquals(
            BlockFace.SOUTH_WEST,
            BlockOrientationTransformer.mirrorFace(BlockFace.NORTH_EAST, flipX = true, flipZ = true)
        )

        assertEquals(BlockFace.EAST, BlockOrientationTransformer.rotateFaceCW(BlockFace.NORTH, 1))
        assertEquals(BlockFace.SOUTH, BlockOrientationTransformer.rotateFaceCW(BlockFace.NORTH, 2))
        assertEquals(BlockFace.WEST, BlockOrientationTransformer.rotateFaceCW(BlockFace.NORTH, 3))

        assertEquals(Axis.Z, BlockOrientationTransformer.rotateAxisCW(Axis.X, 1))
        assertEquals(Axis.X, BlockOrientationTransformer.rotateAxisCW(Axis.X, 2))
        assertEquals(Axis.Y, BlockOrientationTransformer.rotateAxisCW(Axis.Y, 1))

        assertEquals(
            Rail.Shape.ASCENDING_WEST,
            BlockOrientationTransformer.mirrorRailShape(Rail.Shape.ASCENDING_EAST, flipX = true, flipZ = false)
        )
        assertEquals(
            Rail.Shape.EAST_WEST,
            BlockOrientationTransformer.rotateRailShapeCW(Rail.Shape.NORTH_SOUTH, 1)
        )
        assertEquals(
            Stairs.Shape.INNER_RIGHT,
            BlockOrientationTransformer.mirrorStairShape(Stairs.Shape.INNER_LEFT, flipX = true, flipZ = false)
        )
        assertEquals(
            Stairs.Shape.INNER_LEFT,
            BlockOrientationTransformer.mirrorStairShape(Stairs.Shape.INNER_LEFT, flipX = true, flipZ = true)
        )
        assertEquals(
            Door.Hinge.RIGHT,
            BlockOrientationTransformer.mirrorDoorHinge(Door.Hinge.LEFT, flipX = false, flipZ = true)
        )
    }

    @Test
    fun `TabListService sorts by weight and name and parses animation frames`() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val c = UUID.randomUUID()
        val entries = listOf(
            TabListService.SortEntry(a, "Charlie", weight = 10, numericValue = 100.0),
            TabListService.SortEntry(b, "Alice", weight = 50, numericValue = 50.0),
            TabListService.SortEntry(c, "Bob", weight = 50, numericValue = 200.0),
        )
        val byWeight = TabListService.sortEntries(entries, TabSortMode.GROUP_WEIGHT)
        assertTrue(byWeight[b]!! > byWeight[c]!!)
        assertTrue(byWeight[c]!! > byWeight[a]!!)

        val byBal = TabListService.sortEntries(entries, TabSortMode.BALANCE)
        assertTrue(byBal[c]!! > byBal[a]!!)
        assertTrue(byBal[a]!! > byBal[b]!!)

        val frames = TabListService.parseFrames(listOf(listOf("Frame 1"), listOf("Frame 2")), listOf("Fallback"))
        assertEquals(2, frames.size)
        assertEquals(listOf("Frame 2"), frames[1])
        assertEquals(listOf(listOf("Fallback")), TabListService.parseFrames(null, listOf("Fallback")))
    }

    @Test
    fun `HologramService detects and extracts icon directives`() {
        assertTrue(HologramService.isIconDirective("item:DIAMOND"))
        assertTrue(HologramService.isIconDirective("  ICON:emerald "))
        assertFalse(HologramService.isIconDirective("<gold>Welcome</gold>"))
        assertEquals("DIAMOND", HologramService.extractIconMaterialName(listOf("item:DIAMOND", "Hello")))
        assertEquals("EMERALD", HologramService.extractIconMaterialName(listOf("  icon:emerald ")))
        assertNull(HologramService.extractIconMaterialName(listOf("item:AIR", "Hello")))
    }

    @Test
    fun `DialogService parses extended inputs, previews, permissions, and substitutes values`() {
        val spec = DialogService.parseDialogSection(
            id = "report",
            title = "Report",
            bodyLines = listOf("Fill out the form"),
            columns = 2,
            type = "form",
            rawButtons = listOf(
                mapOf(
                    "label" to "Submit",
                    "permission" to "obsidian.report",
                    "actions" to listOf("console: warn {target} {reason}"),
                )
            ),
            rawInputs = listOf(
                mapOf("key" to "target", "type" to "text", "label" to "Player"),
                mapOf("key" to "severity", "type" to "number-range", "label" to "Level", "min" to 1, "max" to 5),
            ),
            previewMat = "DIAMOND_SWORD",
            previewAmount = 1,
            previewName = "<red>Evidence</red>",
            submitActions = listOf("console: warn {target} lvl-{severity}"),
        )
        assertEquals("form", spec.type)
        assertEquals(2, spec.inputs.size)
        assertEquals("DIAMOND_SWORD", spec.itemPreview?.material)
        assertEquals("obsidian.report", spec.buttons[0].permission)
        assertEquals(
            "console: warn Steve lvl-3",
            DialogService.applyInputValues(spec.submitActions[0], mapOf("target" to "Steve", "severity" to "3"))
        )
    }

    @Test
    fun `ChatFilterService applies regex rules and detects message similarity`() {
        val rules = listOf(
            FilterRule("repeat-chars", Regex("(.)\\1{4,}"), FilterRuleAction.REPLACE, "$1$1"),
            FilterRule(
                "block-ip",
                Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b"""),
                FilterRuleAction.BLOCK,
                localeKey = "chat.filter-url"
            ),
        )
        val replaced = ChatFilterService.applyRules("hellooooo world", rules)
        assertTrue(replaced is ChatFilterService.FilterOutcome.Allowed)
        assertEquals("helloo world", (replaced as ChatFilterService.FilterOutcome.Allowed).processedMessage)

        val blocked = ChatFilterService.applyRules("join 127.0.0.1 now", rules)
        assertTrue(blocked is ChatFilterService.FilterOutcome.Blocked)
        assertEquals("chat.filter-url", (blocked as ChatFilterService.FilterOutcome.Blocked).localeKey)

        assertTrue(ChatFilterService.computeSimilarity("hello server!", "hello server") > 0.85)
        assertTrue(ChatFilterService.computeSimilarity("hello world", "completely different") < 0.4)
    }

    @Test
    fun `ItemSearchCriteria matches metadata, illegal stacks, and enchantments`() {
        val criteria = ItemSearchCriteria(
            nameContains = "blade",
            loreContains = "mythic",
            customModelData = 42,
            enchantmentKey = "sharpness",
            minEnchantLevel = 5,
            illegalStackOnly = true,
        )
        assertTrue(
            ItemSearchCriteria.matchesTextMetadata(
                displayName = "Obsidian Blade",
                lore = listOf("A Mythic weapon"),
                stackAmount = 64,
                maxStackSize = 1,
                enchantLevels = mapOf("minecraft:sharpness" to 6),
                customModelData = 42,
                criteria = criteria,
            )
        )
        assertFalse(
            ItemSearchCriteria.matchesTextMetadata(
                displayName = "Obsidian Blade",
                lore = listOf("A Mythic weapon"),
                stackAmount = 1,
                maxStackSize = 1,
                enchantLevels = mapOf("sharpness" to 6),
                customModelData = 42,
                criteria = criteria,
            )
        )
    }

    @Test
    fun `DeathMessageService maps expanded damage causes`() {
        assertEquals("void", DeathMessageService.mapCauseToCategory(DamageCause.VOID))
        assertEquals("explosion", DeathMessageService.mapCauseToCategory(DamageCause.ENTITY_EXPLOSION))
        assertEquals("wither", DeathMessageService.mapCauseToCategory(DamageCause.WITHER))
        assertEquals("anvil", DeathMessageService.mapCauseToCategory(DamageCause.FALLING_BLOCK))
        assertEquals("cactus", DeathMessageService.mapCauseToCategory(DamageCause.CONTACT))
        assertEquals("magic", DeathMessageService.mapCauseToCategory(DamageCause.MAGIC))
    }

    @Test
    fun `RankRequirementEvaluator parses stats, placeholders, and repeatable rewards`() {
        val stat = RankRequirementEvaluator.parseStatRequirement("MINE_BLOCK:STONE>=500")
        assertNotNull(stat)
        assertEquals("MINE_BLOCK", stat!!.statisticKey)
        assertEquals("STONE", stat.qualifier)
        assertEquals(500L, stat.minValue)

        val ph = RankRequirementEvaluator.parsePlaceholderRequirement("%obsidian_balance% >= 1000")
        assertNotNull(ph)
        assertTrue(RankRequirementEvaluator.compareNumeric(1500.0, ph!!.operator, ph.expected))
        assertFalse(RankRequirementEvaluator.compareNumeric(500.0, ph.operator, ph.expected))

        val claimed = mutableSetOf<String>()
        val first = RankRequirementEvaluator.nextClaimKey("hourly", 3600, true, 3600, 3_700_000L, claimed)
        assertEquals("hourly@1", first)
        claimed += first!!
        assertNull(RankRequirementEvaluator.nextClaimKey("hourly", 3600, true, 3600, 4_000_000L, claimed))
        val second = RankRequirementEvaluator.nextClaimKey("hourly", 3600, true, 3600, 7_300_000L, claimed)
        assertEquals("hourly@2", second)
    }

    @Test
    fun `PortalService generates bounded border points`() {
        val region = CuboidRegion("world", 0, 64, 0, 4, 68, 4)
        val pts = PortalService.buildPortalBorderPoints(region, maxPoints = 16)
        assertEquals(16, pts.size)
        assertTrue(pts.contains(Triple(0.0, 64.0, 0.0)))
        assertTrue(pts.contains(Triple(5.0, 69.0, 5.0)))
    }

    @Test
    fun `DeliveryRepository persists COD, money payload, sender UUID, and status`(@TempDir tempDir: Path) =
        runBlocking {
            DatabaseManager.forSqlite(tempDir.resolve("delivery_ext.db").toFile()).use { db ->
                val repo = DeliveryRepository(db)
                val sender = UUID.randomUUID()
                val target = UUID.randomUUID()
                val id = UUID.randomUUID().toString()
                repo.insert(
                    DeliveryRecord(
                        id = id,
                        targetUuid = target,
                        senderName = "Alice",
                        senderUuid = sender,
                        itemBase64 = "ZmFrZQ==",
                        message = "Pay on pickup",
                        codAmount = 250.5,
                        moneyPayload = 50.0,
                        createdAt = 1000L,
                        expiresAt = 2000L,
                        status = "PENDING",
                    )
                )
                val pending = repo.findPending(target, now = 1500L)
                assertEquals(1, pending.size)
                assertEquals(250.5, pending[0].codAmount)
                assertEquals(50.0, pending[0].moneyPayload)
                assertEquals(sender, pending[0].senderUuid)

                val expired = repo.findExpiredPending(now = 2500L)
                assertEquals(1, expired.size)
                assertTrue(repo.markStatus(id, "RETURNED"))
                assertTrue(repo.findPending(target, now = 1500L).isEmpty())
                assertEquals("RETURNED", repo.findHistory(sender).first().status)
            }
        }
}
