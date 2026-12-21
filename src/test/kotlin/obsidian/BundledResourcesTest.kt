package obsidian

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class BundledResourcesTest {

    private val expectedResources = listOf(
        "src/main/resources/config.yml",
        "src/main/resources/plugin.yml",
        "src/main/resources/customtext.yml",
        "src/main/resources/kits.yml",
        "src/main/resources/ranks.yml",
        "src/main/resources/chatfilter.yml",
        "src/main/resources/eventactions.yml",
        "src/main/resources/schedules.yml",
        "src/main/resources/templates.yml",
        "src/main/resources/mobfarm.yml",
        "src/main/resources/worth.yml",
        "src/main/resources/locales/en_us.yml",
        "src/main/resources/locales/ko_kr.yml",
    )

    @Test
    fun `all bundled YAML resources exist, parse cleanly, and are non-empty`() {
        for (path in expectedResources) {
            val file = File(path)
            assertTrue(file.exists(), "Bundled resource missing: $path")
            val yaml = YamlConfiguration().apply {
                options().pathSeparator('/')
                load(file)
            }
            assertTrue(yaml.getKeys(false).isNotEmpty(), "Bundled resource should not be empty: $path")
        }
    }

    @Test
    fun `config removes dead random cooldown key and retains back expiration key`() {
        val cfg = YamlConfiguration.loadConfiguration(File("src/main/resources/config.yml"))
        assertFalse(
            cfg.contains("teleport.random.cooldown-seconds"),
            "Dead duplicate teleport.random.cooldown-seconds must be removed"
        )
        assertTrue(cfg.contains("teleport.back.expiration-seconds"), "teleport.back.expiration-seconds must remain")
        assertTrue(cfg.contains("commands.cooldowns.list.rt"), "commands.cooldowns.list.rt must exist")
    }

    @Test
    fun `schedules uses obsidian help instead of vanilla help`() {
        val content = File("src/main/resources/schedules.yml").readText()
        assertTrue(content.contains("/obsidian help"), "schedules.yml must reference /obsidian help")
        assertFalse(
            Regex("""(?<!obsidian )/help\b""").containsMatchIn(content),
            "schedules.yml must not reference bare /help"
        )
    }

    @Test
    fun `templates uses broadcast prefix instead of fragile bbroadcast`() {
        val content = File("src/main/resources/templates.yml").readText()
        assertTrue(content.contains("broadcast:"), "templates.yml must use 'broadcast:' specialized action")
        assertFalse(content.contains("bbroadcast"), "templates.yml must not use fragile 'bbroadcast'")
    }
}
