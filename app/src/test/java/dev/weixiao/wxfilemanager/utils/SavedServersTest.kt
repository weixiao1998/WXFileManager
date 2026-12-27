package dev.weixiao.wxfilemanager.utils

import dev.weixiao.wxfilemanager.model.SmbServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedServersTest {

    private val nas = SmbServer("192.168.31.100", "wxwx", "old-pass")
    private val router = SmbServer("192.168.31.1", "admin", "router-pass")

    @Test
    fun upsertAddsNewServerAndReplacesSameEndpointIgnoringCase() {
        val added = SavedServers.upsert(listOf(nas), router)
        assertEquals(listOf(nas, router), added)

        val renamed = SmbServer("192.168.31.100", "WXWX", "new-pass")
        val replaced = SavedServers.upsert(added, renamed)
        assertEquals(listOf(renamed, router), replaced)
    }

    @Test
    fun replaceUpdatesMatchingEntry() {
        val updated = SmbServer("192.168.31.101", "wxwx", "new-pass")
        val result = SavedServers.replace(listOf(nas, router), nas, updated)

        assertTrue(result is SavedServers.UpdateResult.Updated)
        assertEquals(listOf(updated, router), (result as SavedServers.UpdateResult.Updated).servers)
    }

    @Test
    fun replaceRejectsCollisionWithAnotherSavedServer() {
        val result = SavedServers.replace(listOf(nas, router), nas, router)

        assertSame(SavedServers.UpdateResult.Duplicate, result)
    }

    @Test
    fun replaceAllowsKeepingSameEndpoint() {
        val sameEndpoint = SmbServer("192.168.31.100", "wxwx", "new-pass")
        val result = SavedServers.replace(listOf(nas, router), nas, sameEndpoint)

        assertTrue(result is SavedServers.UpdateResult.Updated)
        assertEquals(
            listOf(sameEndpoint, router),
            (result as SavedServers.UpdateResult.Updated).servers
        )
    }

    @Test
    fun replaceReportsMissingOriginal() {
        val result = SavedServers.replace(listOf(router), nas, nas.copy(pass = "x"))
        assertSame(SavedServers.UpdateResult.NotFound, result)
    }

    @Test
    fun replaceRejectsBlankHost() {
        val result = SavedServers.replace(listOf(nas), nas, nas.copy(host = " "))
        assertSame(SavedServers.UpdateResult.InvalidHost, result)
    }

    @Test
    fun removeDeletesOnlyMatchingServer() {
        assertEquals(listOf(router), SavedServers.remove(listOf(nas, router), nas))
        assertEquals(listOf(nas, router), SavedServers.remove(listOf(nas, router), router.copy(user = "other")))
    }
}
