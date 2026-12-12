package app.conduit.android.ui

import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotMode
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where a bot-workstream approval tap lands (#145): the Bot Chat that owns
 * the workstream when it can be confirmed, and nowhere (the caller falls
 * back to the workstream's own chat and its resume chain) otherwise.
 */
class PushTapRoutingTest {

    private fun connWithBots(vararg names: String): FakeConnection {
        val conn = FakeConnection()
        conn.botRosterResult = BotRosterSnapshot(bots = names.map { BotProfile(name = it) })
        return conn
    }

    @Test
    fun `a workstream tap resolves the owning bot chat by its canonical row`() = runBlocking {
        val conn = connWithBots("mira")
        conn.botChatRows = listOf(
            BotChatLookupRow(id = "botchat-1", title = BotMode.CANONICAL_CHAT_TITLE),
        )

        assertEquals("botchat-1", resolveBotChatForWorkstream(conn, "mira"))
        assertEquals(listOf("mira"), conn.botChatFindCalls)
        assertTrue(conn.botChatCreateCalls.isEmpty())
    }

    @Test
    fun `a workstream tap with no such bot resolves no bot chat`() = runBlocking {
        val conn = connWithBots("other")

        assertNull(resolveBotChatForWorkstream(conn, "mira"))
        assertTrue(conn.botChatFindCalls.isEmpty())
        assertTrue(conn.botChatCreateCalls.isEmpty())
    }

    @Test
    fun `a workstream tap creates the bot chat only once its absence is confirmed`() = runBlocking {
        val conn = connWithBots("mira")
        conn.botChatRows = emptyList()
        conn.botChatCreateResult = "botchat-new"

        assertEquals("botchat-new", resolveBotChatForWorkstream(conn, "mira"))
        assertEquals(listOf("mira"), conn.botChatCreateCalls)
    }

    @Test
    fun `no profile resolves no bot chat`() = runBlocking {
        val conn = connWithBots("mira")

        assertNull(resolveBotChatForWorkstream(conn, null))
        assertNull(resolveBotChatForWorkstream(conn, "  "))
        assertTrue(conn.botChatFindCalls.isEmpty())
    }
}
