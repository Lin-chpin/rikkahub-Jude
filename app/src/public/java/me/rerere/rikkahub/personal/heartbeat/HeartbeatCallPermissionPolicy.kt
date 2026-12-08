package me.rerere.rikkahub.personal.heartbeat

internal enum class HeartbeatCallPermissionOem {
    VIVO_IQOO,
    XIAOMI,
    OPPO_ONEPLUS_REALME,
    HUAWEI_HONOR,
    SAMSUNG,
    PIXEL_AOSP,
    GENERIC,
}

internal data class HeartbeatSettingsIntentSpec(
    val action: String,
    val packageName: String? = null,
    val className: String? = null,
    val extraPackageNameKey: String? = null,
    val applicationDetailsFallback: Boolean = false,
)

internal fun detectHeartbeatCallPermissionOem(manufacturer: String, brand: String): HeartbeatCallPermissionOem {
    val identity = "$manufacturer $brand".lowercase()
    return when {
        "vivo" in identity || "iqoo" in identity -> HeartbeatCallPermissionOem.VIVO_IQOO
        "xiaomi" in identity || "redmi" in identity || "poco" in identity -> HeartbeatCallPermissionOem.XIAOMI
        "oppo" in identity || "oneplus" in identity || "realme" in identity -> HeartbeatCallPermissionOem.OPPO_ONEPLUS_REALME
        "huawei" in identity || "honor" in identity -> HeartbeatCallPermissionOem.HUAWEI_HONOR
        "samsung" in identity -> HeartbeatCallPermissionOem.SAMSUNG
        "pixel" in identity || "google" in identity || "aosp" in identity -> HeartbeatCallPermissionOem.PIXEL_AOSP
        else -> HeartbeatCallPermissionOem.GENERIC
    }
}

internal fun HeartbeatCallPermissionOem.requiresManualCallPermissionConfirmation(): Boolean = when (this) {
    HeartbeatCallPermissionOem.VIVO_IQOO,
    HeartbeatCallPermissionOem.XIAOMI,
    HeartbeatCallPermissionOem.OPPO_ONEPLUS_REALME,
    HeartbeatCallPermissionOem.HUAWEI_HONOR,
    HeartbeatCallPermissionOem.SAMSUNG
    -> true

    HeartbeatCallPermissionOem.PIXEL_AOSP,
    HeartbeatCallPermissionOem.GENERIC
    -> false
}

internal fun heartbeatVendorCallPermissionReady(
    oem: HeartbeatCallPermissionOem,
    standardPermissionsReady: Boolean,
    manuallyAcknowledged: Boolean,
): Boolean = !oem.requiresManualCallPermissionConfirmation() ||
    (standardPermissionsReady && manuallyAcknowledged)

internal fun heartbeatCallPermissionIntentCandidates(
    oem: HeartbeatCallPermissionOem,
): List<HeartbeatSettingsIntentSpec> {
    val vendor = when (oem) {
        HeartbeatCallPermissionOem.VIVO_IQOO -> listOf(
            HeartbeatSettingsIntentSpec(
                action = "android.intent.action.MAIN",
                packageName = "com.vivo.permissionmanager",
                className = "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity",
            ),
            HeartbeatSettingsIntentSpec(
                action = "android.intent.action.MAIN",
                packageName = "com.iqoo.secure",
                className = "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            ),
        )

        HeartbeatCallPermissionOem.XIAOMI -> listOf(
            HeartbeatSettingsIntentSpec(
                action = "miui.intent.action.APP_PERM_EDITOR",
                packageName = "com.miui.securitycenter",
                extraPackageNameKey = "extra_pkgname",
            ),
        )

        HeartbeatCallPermissionOem.OPPO_ONEPLUS_REALME -> listOf(
            HeartbeatSettingsIntentSpec(
                action = "com.coloros.safecenter.intent.action.APP_PERMISSIONS",
                packageName = "com.coloros.safecenter",
                extraPackageNameKey = "packageName",
            ),
            HeartbeatSettingsIntentSpec(
                action = "oplus.intent.action.OPLUS_APP_DETAIL_SETTING",
                packageName = "com.oplus.safecenter",
                extraPackageNameKey = "packageName",
            ),
        )

        HeartbeatCallPermissionOem.HUAWEI_HONOR -> listOf(
            HeartbeatSettingsIntentSpec(
                action = "huawei.intent.action.APP_DETAIL",
                packageName = "com.huawei.systemmanager",
                extraPackageNameKey = "packageName",
            ),
            HeartbeatSettingsIntentSpec(
                action = "com.hihonor.systemmanager.action.APP_DETAIL",
                packageName = "com.hihonor.systemmanager",
                extraPackageNameKey = "packageName",
            ),
        )

        HeartbeatCallPermissionOem.SAMSUNG -> listOf(
            HeartbeatSettingsIntentSpec(
                action = "android.settings.APP_NOTIFICATION_SETTINGS",
                extraPackageNameKey = "android.provider.extra.APP_PACKAGE",
            ),
        )

        HeartbeatCallPermissionOem.PIXEL_AOSP,
        HeartbeatCallPermissionOem.GENERIC
        -> emptyList()
    }
    return vendor + HeartbeatSettingsIntentSpec(
        action = "android.settings.APPLICATION_DETAILS_SETTINGS",
        applicationDetailsFallback = true,
    ) + HeartbeatSettingsIntentSpec(action = "android.settings.SETTINGS")
}

internal fun <T> firstResolvableHeartbeatSettingsRoute(
    candidates: List<T>,
    canResolve: (T) -> Boolean,
): T? = candidates.firstOrNull(canResolve)

internal class HeartbeatCallPermissionAcknowledgements(private val context: android.content.Context) {
    fun isAcknowledged(oem: HeartbeatCallPermissionOem): Boolean =
        preferences.getBoolean(key(oem), false)

    fun setAcknowledged(oem: HeartbeatCallPermissionOem, acknowledged: Boolean): Boolean =
        preferences.edit().putBoolean(key(oem), acknowledged).commit()

    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        android.content.Context.MODE_PRIVATE,
    )

    private fun key(oem: HeartbeatCallPermissionOem) = "manual_call_permission_${oem.name.lowercase()}"

    private companion object {
        const val PREFERENCES_NAME = "heartbeat_call_permissions"
    }
}
