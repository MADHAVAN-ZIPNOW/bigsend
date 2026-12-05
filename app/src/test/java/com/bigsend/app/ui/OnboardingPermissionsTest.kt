package com.bigsend.app.ui

import android.Manifest
import com.bigsend.app.ui.screens.PermissionHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingPermissionsTest {
    private val loc = Manifest.permission.ACCESS_FINE_LOCATION
    private val nearby = Manifest.permission.NEARBY_WIFI_DEVICES
    private val cam = Manifest.permission.CAMERA
    private val notif = Manifest.permission.POST_NOTIFICATIONS

    @Test fun oldAndroidUsesLocationAndNoNotificationPrompt() {
        for (sdk in listOf(26, 29, 32)) {
            assertEquals("sdk $sdk", listOf(loc, cam), PermissionHelper.needed(sdk))
            assertTrue(PermissionHelper.nearbyIsLocation(sdk))
            assertFalse(PermissionHelper.needsNotificationPermission(sdk))
        }
    }

    @Test fun android13UsesNearbyDevicesAndNotifications() {
        for (sdk in listOf(33, 34)) {
            assertEquals("sdk $sdk", listOf(nearby, cam, notif), PermissionHelper.needed(sdk))
            assertFalse(PermissionHelper.nearbyIsLocation(sdk))
            assertTrue(PermissionHelper.needsNotificationPermission(sdk))
        }
    }

    @Test fun locationIsNeverAskedOnAndroid13Plus() {
        assertFalse(PermissionHelper.needed(33).contains(loc))
        assertFalse(PermissionHelper.needed(34).contains(loc))
        assertFalse(PermissionHelper.needed(32).contains(nearby))
    }
}
