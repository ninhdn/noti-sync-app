package com.personal.notisync.device

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.personal.notisync.model.DevicePreset

data class DetectedDeviceProfile(
    val preset: DevicePreset,
    val label: String,
    val isXiaomiOrPoco: Boolean,
    val isLikelyChinaRom: Boolean,
)

object XiaomiOptimizationHelper {

    fun detectDeviceProfile(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        model: String = Build.MODEL.orEmpty(),
        device: String = Build.DEVICE.orEmpty(),
        miuiRegion: String = readSystemProperty("ro.miui.region"),
    ): DetectedDeviceProfile {
        val mfg = manufacturer.trim().uppercase()
        val mdl = model.trim().uppercase()
        val dev = device.trim().uppercase()
        val region = miuiRegion.trim().uppercase()

        val isXiaomi = mfg.contains("XIAOMI") || mfg.contains("POCO") || mfg.contains("REDMI")

        if (mdl.contains("22041216") || dev == "XAGA" || mdl.contains("POCO X4 GT")) {
            return DetectedDeviceProfile(
                preset = DevicePreset.POCO_X4_GT,
                label = "POCO X4 GT (HyperOS Global)",
                isXiaomiOrPoco = true,
                isLikelyChinaRom = region == "CN",
            )
        }

        if (mdl.contains("24101PNB7") || dev == "HAOTIAN" || mdl.contains("XIAOMI 15 PRO")) {
            val isCn = mdl.endsWith("C") || region == "CN" || region.isEmpty()
            return DetectedDeviceProfile(
                preset = DevicePreset.XIAOMI_15_PRO_CN,
                label = if (isCn) "Xiaomi 15 Pro (HyperOS 2 Nội địa CN)" else "Xiaomi 15 Pro (Global)",
                isXiaomiOrPoco = true,
                isLikelyChinaRom = isCn,
            )
        }

        return DetectedDeviceProfile(
            preset = DevicePreset.CUSTOM,
            label = "$manufacturer $model".trim().ifBlank { "Android Device" },
            isXiaomiOrPoco = isXiaomi,
            isLikelyChinaRom = isXiaomi && (region == "CN" || mdl.endsWith("C")),
        )
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun notificationListenerSettingsIntent(): Intent {
        return Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun appInfoSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    @SuppressLint("BatteryLife")
    fun ignoreBatteryOptimizationIntent(context: Context): Intent {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return resolveOrFallback(context, direct, appInfoSettingsIntent(context))
    }

    fun miuiAutostartIntent(context: Context): Intent {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity",
                ),
            ),
            Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
        )
        return firstResolvable(context, candidates) ?: appInfoSettingsIntent(context)
    }

    fun miuiBatterySaverIntent(context: Context): Intent {
        val candidates = listOf(
            Intent().apply {
                component = ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                )
                putExtra("package_name", context.packageName)
                putExtra("package_label", "NotiSync Dual")
            },
            Intent("miui.intent.action.POWER_HIDE_MODE_APP_LIST").apply {
                putExtra("package_name", context.packageName)
            },
        )
        return firstResolvable(context, candidates) ?: ignoreBatteryOptimizationIntent(context)
    }

    fun miuiOtherPermissionsIntent(context: Context): Intent {
        val candidates = listOf(
            Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                setClassName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.permissions.PermissionsEditorActivity",
                )
                putExtra("extra_pkgname", context.packageName)
            },
            Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                putExtra("extra_pkgname", context.packageName)
            },
        )
        return firstResolvable(context, candidates) ?: appInfoSettingsIntent(context)
    }

    private fun firstResolvable(context: Context, intents: List<Intent>): Intent? {
        val pm = context.packageManager
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = runCatching {
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrNull()
            if (resolved != null) {
                return intent
            }
        }
        return null
    }

    private fun resolveOrFallback(
        context: Context,
        primary: Intent,
        fallback: Intent,
    ): Intent {
        return firstResolvable(context, listOf(primary)) ?: fallback
    }

    @SuppressLint("PrivateApi")
    private fun readSystemProperty(key: String): String {
        return runCatching {
            val sysPropClass = Class.forName("android.os.SystemProperties")
            val getMethod = sysPropClass.getMethod("get", String::class.java, String::class.java)
            getMethod.invoke(null, key, "") as? String ?: ""
        }.getOrDefault("")
    }
}
