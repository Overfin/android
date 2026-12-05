package io.github.overfin.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerListTest {
    private val a = ServerEntry("https://a.test", "A")
    private val b = ServerEntry("https://b.test", "B")

    @Test
    fun addingKeepsTheOthers() {
        val list = ServerList().added(a).added(b)
        assertEquals(listOf(a, b), list.entries)
    }

    @Test
    fun addingAgainOnlyUpdatesTheName() {
        val list = ServerList().added(a).added(b).added(ServerEntry(a.origin, "New"))
        assertEquals(listOf(ServerEntry(a.origin, "New"), b), list.entries)
    }

    @Test
    fun removingKeepsTheOthers() {
        assertEquals(listOf(a), ServerList().added(a).added(b).removed(b.origin).entries)
    }

    @Test
    fun onlyAServerInTheListOpens() {
        val list = ServerList().added(a)
        assertTrue(a.origin in list)
        assertFalse("https://evil.test" in list)
    }

    @Test
    fun itSurvivesBeingStored() {
        val list = ServerList().added(a).added(b)
        assertEquals(list, ServerList.decode(list.encode()))
        assertEquals(ServerList().added(a).removed(a.origin), ServerList.decode(ServerList().encode()))
    }

    @Test
    fun whatItCantReadIsAnEmptyList() {
        assertEquals(ServerList(), ServerList.decode(null))
        assertEquals(ServerList(), ServerList.decode("not json"))
        assertEquals(ServerList(), ServerList.decode("""{"servers":[{"origin":1}]}"""))
    }

    @Test
    fun anOlderAppsLastUsedIsIgnored() {
        assertEquals(ServerList(listOf(a)), ServerList.decode("""{"servers":[{"origin":"https://a.test","name":"A"}],"last":"https://a.test"}"""))
    }
}
