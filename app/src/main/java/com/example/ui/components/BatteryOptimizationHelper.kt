package com.example.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory

fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

/**
 * Opens Android's standard battery-optimization settings list (Play-compliant alternative
 * to the restricted `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` direct dialog), falling
 * back to App Info settings if unavailable on a device/OEM build.
 */
fun openBatteryOptimizationPrompt(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val pkgUri = Uri.parse("package:${context.packageName}")
    val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val listLaunched = runCatching {
        context.startActivity(listIntent)
        true
    }.getOrDefault(false)
    if (listLaunched) {
        AppEventLogger.info(EventCategory.UI_ACTION, "Opened Android battery optimization settings list")
        com.example.diagnostics.BlackBoxLogger.logStructured(
            eventName = com.example.diagnostics.DiagnosticEventNames.BATTERY_OPTIMIZATION_SETTINGS_OPENED,
            severity = com.example.diagnostics.DiagnosticSeverity.INFO,
            category = com.example.diagnostics.BlackBoxCategory.SYSTEM_HEALTH,
            component = "BATTERY_HELPER",
            operation = "open_settings",
            outcome = com.example.diagnostics.DiagnosticOutcome.SUCCESS,
            reasonCode = "battery_list_opened",
            safeMessage = "Opened Android battery optimization settings list"
        )
        return
    }

    val detailsLaunched = runCatching {
        val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = pkgUri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(detailsIntent)
        true
    }.getOrDefault(false)
    com.example.diagnostics.BlackBoxLogger.logStructured(
        eventName = com.example.diagnostics.DiagnosticEventNames.BATTERY_OPTIMIZATION_SETTINGS_OPENED,
        severity = com.example.diagnostics.DiagnosticSeverity.INFO,
        category = com.example.diagnostics.BlackBoxCategory.SYSTEM_HEALTH,
        component = "BATTERY_HELPER",
        operation = "open_settings",
        outcome = if (detailsLaunched) com.example.diagnostics.DiagnosticOutcome.RECOVERED else com.example.diagnostics.DiagnosticOutcome.FAILURE,
        reasonCode = if (detailsLaunched) "app_info_fallback" else "unavailable",
        safeMessage = if (detailsLaunched) "Opened App Info settings (battery list fallback)" else "Battery optimization settings unavailable on device"
    )
    AppEventLogger.info(
        EventCategory.UI_ACTION,
        if (detailsLaunched) "Opened App Info settings (battery list fallback)" else "Battery optimization settings unavailable on device"
    )
}

/**
 * Opens OEM Auto-Start / Background Management settings (Tecno / HiOS / Infinix Phone Master,
 * Itel, Xiaomi, Oppo, Vivo, Huawei) with safe fallback to Android App Info settings.
 */
fun openOemAutoStartSettings(context: Context) {
    val candidates = listOf(
        // Tecno / Infinix / Transsion HiOS & XOS Phone Master
        "com.transsion.phonemaster" to "com.cyin.himgr.autostart.AutoStartActivity",
        "com.transsion.phonemaster" to "com.transsion.phonemaster.MainActivity",
        "com.itel.phonemaster" to "com.itel.phonemaster.MainActivity",
        "com.cyin.himgr" to "com.cyin.himgr.autostart.AutoStartActivity",
        // Common other OEMs
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
    )
    for ((pkg, cls) in candidates) {
        val launched = runCatching {
            val intent = Intent().apply {
                component = android.content.ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (launched) {
            AppEventLogger.info(EventCategory.UI_ACTION, "Opened OEM Auto-Start settings ($pkg)")
            return
        }
    }
    // Fallback: open Phone Master launcher if installed
    for (pkg in listOf("com.transsion.phonemaster", "com.itel.phonemaster", "com.cyin.himgr")) {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            val launched = runCatching {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
    }
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}

@Composable
fun rememberIsIgnoringBatteryOptimizations(): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var ignoring by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoring = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return ignoring
}
