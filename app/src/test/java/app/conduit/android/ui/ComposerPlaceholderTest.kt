package app.conduit.android.ui

import app.conduit.android.proto.BotProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerPlaceholderTest {

    // --- the placeholder names the chat's bot (iOS composerPlaceholder) ---

    @Test
    fun `a bot in the roster names the composer`() {
        val roster = listOf(
            BotProfile(name = "curie", displayName = "curie", botTitle = "Curie Lab"),
            BotProfile(name = "atlas"),
        )
        assertEquals("Curie Lab", ComposerPlaceholder.agentName("curie", roster))
        assertEquals("Atlas", ComposerPlaceholder.agentName("atlas", roster))
    }

    @Test
    fun `a profile not in the roster shows its name capitalized`() {
        val roster = listOf(BotProfile(name = "curie", botTitle = "Curie Lab"))
        assertEquals("Mira", ComposerPlaceholder.agentName("mira", roster))
    }

    @Test
    fun `the default profile stays Hermes when no custom display name is configured`() {
        assertEquals("Hermes", ComposerPlaceholder.agentName("default", emptyList()))
        assertEquals("Hermes", ComposerPlaceholder.agentName(null, emptyList()))
        assertEquals("Hermes", ComposerPlaceholder.agentName("  ", emptyList()))
        val unnamedDefault = listOf(BotProfile(name = "default", isDefault = true))
        assertEquals("Hermes", ComposerPlaceholder.agentName("default", unnamedDefault))
        val literalDefault = listOf(BotProfile(name = "default", isDefault = true, displayName = "Default"))
        assertEquals("Hermes", ComposerPlaceholder.agentName("default", literalDefault))
    }

    @Test
    fun `the default profile uses its configured displayName or botTitle`() {
        val byDisplayName = listOf(BotProfile(name = "default", isDefault = true, displayName = "photon"))
        assertEquals("photon", ComposerPlaceholder.agentName("default", byDisplayName))
        assertEquals("photon", ComposerPlaceholder.agentName(null, byDisplayName))

        val byBotTitle = listOf(
            BotProfile(name = "default", isDefault = true, displayName = "Main", botTitle = "photon"),
        )
        assertEquals("photon", ComposerPlaceholder.agentName("default", byBotTitle))
        assertEquals("photon", ComposerPlaceholder.agentName("  ", byBotTitle))

        val renamedDefaultSlug = listOf(BotProfile(name = "photon", isDefault = true, displayName = "photon"))
        assertEquals("photon", ComposerPlaceholder.agentName("default", renamedDefaultSlug))
    }

    @Test
    fun `message header resolution uses custom default bot name over Hermes default`() {
        val photonBot = BotProfile(name = "default", isDefault = true, displayName = "photon")
        assertEquals("photon", resolveMessageAgentName(ChatViewModel.AGENT_NAME, photonBot, "default"))
        assertEquals("photon", resolveMessageAgentName("photon", photonBot, "default"))

        val unnamedDefault = BotProfile(name = "default", isDefault = true)
        assertEquals("Hermes", resolveMessageAgentName(ChatViewModel.AGENT_NAME, unnamedDefault, "default"))
        assertEquals("Hermes", resolveMessageAgentName("", null, null))
    }
}
