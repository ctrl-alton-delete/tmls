package dev.tmls.term

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionManagerTest {
    @Test
    fun prefixKeysBecomeBytes() {
        assertEquals("\u0002", SessionManager.prefixBytes("C-b"))
        assertEquals("\u0001", SessionManager.prefixBytes("C-a"))
        assertEquals("\u0000", SessionManager.prefixBytes("C-Space"))
        assertEquals("`", SessionManager.prefixBytes("`"))
        assertEquals("\u001ba", SessionManager.prefixBytes("M-a"))
        assertEquals("\u001d", SessionManager.prefixBytes("C-]"))
        assertNull(SessionManager.prefixBytes("F12"))
    }

    @Test
    fun endsAreDescribed() {
        assertTrue(SessionManager.describeEnd(255, "@@@ WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED! @@@").hostKeyChanged)
        assertTrue(SessionManager.describeEnd(255, "").message.contains("Connection"))
        assertTrue(SessionManager.describeEnd(255, "").reconnect)
        assertTrue(!SessionManager.describeEnd(255, "user@host: Permission denied (publickey).").reconnect)
        assertTrue(!SessionManager.describeEnd(0, "").reconnect)
        assertTrue(SessionManager.describeEnd(0, "[detached]").message.startsWith("Session ended"))
    }

    @Test
    fun reattachBacksOff() {
        assertEquals(listOf(1000L, 2000L, 5000L, 10000L, 30000L, 30000L), (0..5).map(SessionManager::backoffMs))
    }

    @Test
    fun tabsRoundTrip() {
        val tabs = listOf("desk" to "work", "phone" to "pi")
        assertEquals(TabStore.Saved(tabs, 1), TabStore.parse(TabStore.format(tabs, 1)))
        assertEquals(TabStore.Saved(emptyList(), 0), TabStore.parse(""))
        assertEquals(TabStore.Saved(listOf("a" to "b"), 0), TabStore.parse("current=7\na\tb\nbad line\n"))
    }
}
