package me.rerere.rikkahub.personal.heartbeat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatCallPermissionPolicyTest {
    @Test
    fun recognizesMajorAndroidOemFamiliesFromManufacturerOrBrand() {
        assertEquals(HeartbeatCallPermissionOem.VIVO_IQOO, detectHeartbeatCallPermissionOem("vivo", "iQOO"))
        assertEquals(HeartbeatCallPermissionOem.XIAOMI, detectHeartbeatCallPermissionOem("Xiaomi", "POCO"))
        assertEquals(HeartbeatCallPermissionOem.OPPO_ONEPLUS_REALME, detectHeartbeatCallPermissionOem("OnePlus", "OnePlus"))
        assertEquals(HeartbeatCallPermissionOem.OPPO_ONEPLUS_REALME, detectHeartbeatCallPermissionOem("realme", "realme"))
        assertEquals(HeartbeatCallPermissionOem.HUAWEI_HONOR, detectHeartbeatCallPermissionOem("HUAWEI", "HONOR"))
        assertEquals(HeartbeatCallPermissionOem.SAMSUNG, detectHeartbeatCallPermissionOem("samsung", "SM-S938B"))
        assertEquals(HeartbeatCallPermissionOem.PIXEL_AOSP, detectHeartbeatCallPermissionOem("Google", "Pixel"))
        assertEquals(HeartbeatCallPermissionOem.PIXEL_AOSP, detectHeartbeatCallPermissionOem("AOSP", "Android"))
        assertEquals(HeartbeatCallPermissionOem.GENERIC, detectHeartbeatCallPermissionOem("Acme", "Phone"))
    }

    @Test
    fun vendorAcknowledgementCannotHideClosedStandardPermissions() {
        val oem = HeartbeatCallPermissionOem.VIVO_IQOO

        assertFalse(heartbeatVendorCallPermissionReady(oem, standardPermissionsReady = false, manuallyAcknowledged = true))
        assertFalse(heartbeatVendorCallPermissionReady(oem, standardPermissionsReady = true, manuallyAcknowledged = false))
        assertTrue(heartbeatVendorCallPermissionReady(oem, standardPermissionsReady = true, manuallyAcknowledged = true))
    }

    @Test
    fun pixelAndGenericAndroidDoNotRequireUnverifiableManufacturerAcknowledgement() {
        assertTrue(heartbeatVendorCallPermissionReady(HeartbeatCallPermissionOem.PIXEL_AOSP, false, false))
        assertTrue(heartbeatVendorCallPermissionReady(HeartbeatCallPermissionOem.GENERIC, false, false))
    }

    @Test
    fun settingsRoutesTryOemPagesBeforeTheApplicationDetailsFallback() {
        val candidates = heartbeatCallPermissionIntentCandidates(HeartbeatCallPermissionOem.XIAOMI)

        assertTrue(candidates.first().packageName == "com.miui.securitycenter")
        assertEquals("extra_pkgname", candidates.first().extraPackageNameKey)
        val selected = firstResolvableHeartbeatSettingsRoute(candidates) { it.applicationDetailsFallback }

        assertNotNull(selected)
        assertEquals("android.settings.APPLICATION_DETAILS_SETTINGS", selected?.action)
        assertTrue(firstResolvableHeartbeatSettingsRoute(candidates) { it.packageName == "com.miui.securitycenter" } === candidates.first())
    }

    @Test
    fun everyKnownOemHasAResolvableSystemFallbackCandidate() {
        HeartbeatCallPermissionOem.values().forEach { oem ->
            val candidates = heartbeatCallPermissionIntentCandidates(oem)
            assertTrue(candidates.any { it.applicationDetailsFallback })
            assertEquals("android.settings.SETTINGS", candidates.last().action)
        }
    }

    @Test
    fun majorManufacturersPreferTheirPermissionOrNotificationSettingsPages() {
        assertEquals("com.vivo.permissionmanager", heartbeatCallPermissionIntentCandidates(HeartbeatCallPermissionOem.VIVO_IQOO).first().packageName)
        assertEquals("com.miui.securitycenter", heartbeatCallPermissionIntentCandidates(HeartbeatCallPermissionOem.XIAOMI).first().packageName)
        assertEquals("com.coloros.safecenter", heartbeatCallPermissionIntentCandidates(HeartbeatCallPermissionOem.OPPO_ONEPLUS_REALME).first().packageName)
        assertEquals("com.huawei.systemmanager", heartbeatCallPermissionIntentCandidates(HeartbeatCallPermissionOem.HUAWEI_HONOR).first().packageName)
        val samsungNotifications = heartbeatCallPermissionIntentCandidates(HeartbeatCallPermissionOem.SAMSUNG).first()
        assertEquals("android.settings.APP_NOTIFICATION_SETTINGS", samsungNotifications.action)
        assertEquals("android.provider.extra.APP_PACKAGE", samsungNotifications.extraPackageNameKey)
    }
}
