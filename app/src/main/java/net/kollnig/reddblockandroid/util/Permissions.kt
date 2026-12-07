package net.kollnig.reddblockandroid.util

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import net.kollnig.reddblockandroid.service.BlockerService

fun Context.isAccessibilityServiceEnabled(): Boolean {
    val service = ComponentName(this, BlockerService::class.java)
    val enabledServices = Settings.Secure.getString(
        contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    )
    return enabledServices?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
}
