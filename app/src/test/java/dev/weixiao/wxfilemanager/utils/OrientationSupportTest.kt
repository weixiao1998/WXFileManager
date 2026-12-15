package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrientationSupportTest {

    @Test
    fun android16LargeScreensIgnoreOrientationOverride() {
        assertFalse(OrientationSupport.canOverrideOrientation(36, 600))
        assertFalse(OrientationSupport.canOverrideOrientation(36, 800))
    }

    @Test
    fun phonesAndOlderVersionsKeepOrientationOverride() {
        assertTrue(OrientationSupport.canOverrideOrientation(36, 599))
        assertTrue(OrientationSupport.canOverrideOrientation(35, 800))
    }
}
