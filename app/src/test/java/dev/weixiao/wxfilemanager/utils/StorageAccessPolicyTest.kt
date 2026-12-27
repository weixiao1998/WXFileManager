package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class StorageAccessPolicyTest {

    private val root = "/storage/emulated/0"
    private val packageName = "dev.weixiao.wxfilemanager"

    private fun zone(path: String, apiLevel: Int = 36): StorageAccessPolicy.Zone =
        StorageAccessPolicy.zoneOf(
            path = path,
            storageRoot = root,
            packageName = packageName,
            apiLevel = apiLevel
        )

    @Test
    fun otherAppsDataAndObbAreRestrictedOnAndroid11Plus() {
        assertEquals(
            StorageAccessPolicy.Zone.RESTRICTED_DATA,
            zone("$root/Android/data/com.example.other")
        )
        assertEquals(
            StorageAccessPolicy.Zone.RESTRICTED_DATA,
            zone("$root/Android/data/com.example.other/files/cache.bin")
        )
        assertEquals(
            StorageAccessPolicy.Zone.RESTRICTED_OBB,
            zone("$root/Android/obb/com.example.other")
        )
        assertEquals(
            StorageAccessPolicy.Zone.RESTRICTED_OBB,
            zone("$root/Android/obb/com.example.other/main.1.obb")
        )
    }

    @Test
    fun containersAreRestrictedOnAndroid11Plus() {
        assertEquals(StorageAccessPolicy.Zone.RESTRICTED_DATA, zone("$root/Android/data"))
        assertEquals(StorageAccessPolicy.Zone.RESTRICTED_DATA, zone("$root/Android/data/"))
        assertEquals(StorageAccessPolicy.Zone.RESTRICTED_OBB, zone("$root/Android/obb"))
        assertEquals(StorageAccessPolicy.Zone.RESTRICTED_OBB, zone("$root/Android/obb/"))
    }

    @Test
    fun ownAppDirectoriesRemainDirectlyAccessible() {
        assertEquals(
            StorageAccessPolicy.Zone.OWN_APP_DATA,
            zone("$root/Android/data/$packageName")
        )
        assertEquals(
            StorageAccessPolicy.Zone.OWN_APP_DATA,
            zone("$root/Android/data/$packageName/files/export.txt")
        )
        assertEquals(
            StorageAccessPolicy.Zone.OWN_APP_OBB,
            zone("$root/Android/obb/$packageName")
        )
        // 仅包名前缀相同、实际属于其他应用的目录仍应受限。
        assertEquals(
            StorageAccessPolicy.Zone.RESTRICTED_DATA,
            zone("$root/Android/data/${packageName}.other")
        )
    }

    @Test
    fun androidMediaAndLookalikeDirectoriesAreNotRestricted() {
        assertEquals(StorageAccessPolicy.Zone.GENERAL, zone("$root/Android"))
        assertEquals(StorageAccessPolicy.Zone.GENERAL, zone("$root/Android/media/$packageName"))
        assertEquals(StorageAccessPolicy.Zone.GENERAL, zone("$root/Android/database"))
        assertEquals(StorageAccessPolicy.Zone.GENERAL, zone("$root/Android/data2"))
        assertEquals(StorageAccessPolicy.Zone.GENERAL, zone("$root/Download/Android/data"))
        assertEquals(StorageAccessPolicy.Zone.GENERAL, zone("$root"))
        assertEquals(StorageAccessPolicy.Zone.GENERAL, zone("$root/DCIM/Camera"))
    }

    @Test
    fun dotSegmentsCannotBypassRestriction() {
        assertEquals(
            StorageAccessPolicy.Zone.RESTRICTED_DATA,
            zone("$root/Android/data/$packageName/../com.example.other")
        )
        assertEquals(
            StorageAccessPolicy.Zone.GENERAL,
            zone("$root/Android/data/com.example.other/../../media")
        )
        assertEquals(
            StorageAccessPolicy.Zone.RESTRICTED_DATA,
            zone("$root/DCIM/../Android/data/com.example.other")
        )
    }

    @Test
    fun android10AndBelowKeepLegacyDirectAccess() {
        assertEquals(
            StorageAccessPolicy.Zone.GENERAL,
            zone("$root/Android/data/com.example.other", apiLevel = 29)
        )
        assertEquals(
            StorageAccessPolicy.Zone.GENERAL,
            zone("$root/Android/obb/com.example.other", apiLevel = 29)
        )
        assertEquals(
            StorageAccessPolicy.Zone.OWN_APP_DATA,
            zone("$root/Android/data/$packageName", apiLevel = 29)
        )
    }

    @Test
    fun ownAppDataDirectoryIsBuiltUnderAndroidDataPackage() {
        assertEquals(
            "$root/Android/data/$packageName",
            StorageAccessPolicy.ownAppDataDirectory(root, packageName)
        )
    }
}
