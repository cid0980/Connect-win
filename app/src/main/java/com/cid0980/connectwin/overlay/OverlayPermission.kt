package com.cid0980.connectwin.overlay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * The one thing that cannot be automated: the user must tap
 * "Display over other apps" -> allow, once, on the phone.
 *
 * Everything else (drag, frames, bubble) is inert until this returns true.
 */
object OverlayPermission {

    fun has(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** Deep-links straight to this app's toggle, not the generic settings list. */
    fun request(context: Context) {
        val i = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
    }

    /**
     * Some OEM skins (MIUI, EMUI, One UI) additionally require an
     * "autostart"/"background activity" toggle or the overlay gets killed.
     * We surface a hint rather than trying to open vendor-specific screens.
     */
    fun oemHint(): String? = when {
        android.os.Build.MANUFACTURER.contains("xiaomi", true) ||
            android.os.Build.BRAND.contains("redmi", true) -> "Also enable Autostart in MIUI settings."
        android.os.Build.MANUFACTURER.contains("huawei", true) -> "Also allow Background activity in EMUI settings."
        android.os.Build.MANUFACTURER.contains("samsung", true) -> "Also exclude Connect-win from Sleeping apps in Battery settings."
        else -> null
    }
}
