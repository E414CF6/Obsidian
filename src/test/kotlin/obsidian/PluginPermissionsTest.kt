package obsidian

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File

class PluginPermissionsTest {

    private fun loadPluginYaml(): YamlConfiguration {
        val file = File("src/main/resources/plugin.yml")
        assertTrue(file.exists(), "plugin.yml must exist")
        return YamlConfiguration().apply {
            options().pathSeparator('/')
            load(file)
        }
    }

    @Test
    fun `all 53 obsidian_player children are declared with default true`() {
        val yaml = loadPluginYaml()
        val permissions = yaml.getConfigurationSection("permissions")!!
        val playerParent = permissions.getConfigurationSection("obsidian.player")
        assertNotNull(playerParent, "obsidian.player parent permission must exist")
        assertEquals(true, playerParent!!.get("default"), "obsidian.player must default to true")

        val children = playerParent.getConfigurationSection("children")
        assertNotNull(children, "obsidian.player.children must exist")
        val childKeys = children!!.getKeys(false)
        assertEquals(53, childKeys.size, "Expected 53 obsidian.player child permissions")

        for (node in childKeys) {
            assertEquals(true, children.getBoolean(node, false), "obsidian.player child '$node' must map to true")
            val section = permissions.getConfigurationSection(node)
            assertNotNull(section, "Permission '$node' must be declared in plugin.yml")
            assertEquals(true, section!!.get("default"), "Permission '$node' must have default: true")
        }

        val requiredCore = listOf(
            "home", "sethome", "removehome", "warp",
            "spawn", "tpa", "tpaccept", "tpdeny", "back", "rt",
            "balance", "pay", "kit", "playtime",
            "msg", "reply", "options", "sit", "ping", "list",
        )
        for (perm in requiredCore) {
            assertTrue("obsidian.command.$perm" in childKeys, "Missing core player perm: obsidian.command.$perm")
        }
    }

    @Test
    fun `all 33 newly declared non-command permissions exist in plugin_yml`() {
        val yaml = loadPluginYaml()
        val permissions = yaml.getConfigurationSection("permissions")!!

        val expectedNonCommandPerms = listOf(
            "obsidian.afk.bypass",
            "obsidian.afk.kickbypass",
            "obsidian.armoreffects",
            "obsidian.bossbar.hpbar",
            "obsidian.chat.bypassmute",
            "obsidian.chat.tag",
            "obsidian.chatfilter.notify",
            "obsidian.commandcost.bypass",
            "obsidian.cooldown.bypass",
            "obsidian.cooldown.bypass.*",
            "obsidian.egginteract",
            "obsidian.elytra.boost",
            "obsidian.exempt",
            "obsidian.exempt.ban",
            "obsidian.exempt.bypass",
            "obsidian.exempt.mute",
            "obsidian.group.unlimited",
            "obsidian.ignore.bypass",
            "obsidian.kit.*",
            "obsidian.kit.bypasscooldown",
            "obsidian.maintenance.bypass",
            "obsidian.notify.banned_join",
            "obsidian.notify.dupeip_join",
            "obsidian.notify.mute",
            "obsidian.notify.silent",
            "obsidian.openshulker",
            "obsidian.openshulker.edit",
            "obsidian.patrol.bypass",
            "obsidian.silentchest.edit",
            "obsidian.totem.bypass",
            "obsidian.trialegginteract",
            "obsidian.warmup.bypass.*",
            "obsidian.warp.*",
        )
        assertEquals(33, expectedNonCommandPerms.size)

        for (node in expectedNonCommandPerms) {
            val section = permissions.getConfigurationSection(node)
            assertNotNull(section, "Non-command permission '$node' must be declared in plugin.yml")
            if (node == "obsidian.chat.tag") {
                assertEquals(true, section!!.get("default"), "obsidian.chat.tag should be default: true")
            } else {
                assertNotEquals(true, section!!.get("default"), "Permission '$node' must not be default: true")
            }
        }
    }

    @Test
    fun `admin and sensitive permissions are not default true`() {
        val yaml = loadPluginYaml()
        val permissions = yaml.getConfigurationSection("permissions")!!
        val playerChildren =
            permissions.getConfigurationSection("obsidian.player")!!.getConfigurationSection("children")!!

        val sensitivePerms = listOf(
            "ban", "kick", "fly", "god", "give", "sudo", "money",
            "setwarp", "removewarp", "gm", "heal", "tp", "vanish",
            "mute", "jail", "kiteditor", "editplaytime",
        )

        for (perm in sensitivePerms) {
            val node = "obsidian.command.$perm"
            val section = permissions.getConfigurationSection(node)
            if (section != null) {
                assertNotEquals(
                    true,
                    section.get("default"),
                    "Sensitive permission '$node' must NOT have default: true"
                )
            }
            assertFalse(
                playerChildren.contains(node),
                "Sensitive permission '$node' must NOT be in obsidian.player.children"
            )
        }
    }
}
