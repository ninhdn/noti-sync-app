package com.personal.notisync.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.personal.notisync.model.DevicePreset
import java.util.UUID

enum class FilterMode {
    WHITELIST,
    BLACKLIST,
}

class PrefsManager(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME,
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    var deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = "dev_" + UUID.randomUUID().toString().replace("-", "").take(16)
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            return generated
        }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_ID, value.trim()).apply()
        }

    var deviceName: String
        get() {
            val saved = prefs.getString(KEY_DEVICE_NAME, null)
            if (!saved.isNullOrBlank()) return saved
            val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            return if (model.isBlank() || model.equals("unknown robolectric", ignoreCase = true)) {
                "Android Device"
            } else {
                model
            }
        }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()
        }

    var isChinaRomMode: Boolean
        get() = prefs.getBoolean(KEY_IS_CHINA_ROM, detectLikelyChinaRom())
        set(value) {
            prefs.edit().putBoolean(KEY_IS_CHINA_ROM, value).apply()
        }

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)?.trimEnd('/') ?: DEFAULT_SERVER_URL
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()
        }

    var roomId: String
        get() = prefs.getString(KEY_ROOM_ID, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_ROOM_ID, value.trim()).apply()
        }

    var aesKeyBase64: String
        get() = prefs.getString(KEY_AES_KEY, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_AES_KEY, value.trim()).apply()
        }

    var fcmToken: String
        get() = prefs.getString(KEY_FCM_TOKEN, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_FCM_TOKEN, value.trim()).apply()
        }

    var filterMode: FilterMode
        get() {
            val raw = prefs.getString(KEY_FILTER_MODE, FilterMode.WHITELIST.name)
            return runCatching { FilterMode.valueOf(raw ?: FilterMode.WHITELIST.name) }
                .getOrDefault(FilterMode.WHITELIST)
        }
        set(value) {
            prefs.edit().putString(KEY_FILTER_MODE, value.name).apply()
        }

    var selectedPackages: Set<String>
        get() {
            if (!prefs.contains(KEY_SELECTED_PACKAGES)) {
                return DEFAULT_WHITELIST_PACKAGES
            }
            return prefs.getStringSet(KEY_SELECTED_PACKAGES, emptySet())?.toSet() ?: emptySet()
        }
        set(value) {
            prefs.edit().putStringSet(KEY_SELECTED_PACKAGES, value.toSet()).apply()
        }

    var autoDismissOnNative: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DISMISS_NATIVE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_DISMISS_NATIVE, value).apply()
        }

    var wakeScreenOnReceive: Boolean
        get() = prefs.getBoolean(KEY_WAKE_SCREEN, true)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_SCREEN, value).apply()
        }

    var syncEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SYNC_ENABLED, value).apply()
        }

    var lastReceivedTimestamp: Long
        get() = prefs.getLong(KEY_LAST_RECEIVED_TS, 0L)
        set(value) {
            val current = prefs.getLong(KEY_LAST_RECEIVED_TS, 0L)
            if (value > current) {
                prefs.edit().putLong(KEY_LAST_RECEIVED_TS, value).apply()
            }
        }

    fun isPaired(): Boolean {
        return roomId.isNotBlank() && aesKeyBase64.isNotBlank() && serverUrl.isNotBlank()
    }

    fun savePairing(roomId: String, aesKeyBase64: String, serverUrl: String) {
        prefs.edit()
            .putString(KEY_ROOM_ID, roomId.trim())
            .putString(KEY_AES_KEY, aesKeyBase64.trim())
            .putString(KEY_SERVER_URL, serverUrl.trim().trimEnd('/'))
            .apply()
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_ROOM_ID)
            .remove(KEY_AES_KEY)
            .putLong(KEY_LAST_RECEIVED_TS, 0L)
            .apply()
    }

    fun applyDevicePreset(preset: DevicePreset) {
        when (preset) {
            DevicePreset.POCO_X4_GT -> {
                deviceName = "POCO X4 GT"
                isChinaRomMode = false
            }
            DevicePreset.XIAOMI_15_PRO_CN -> {
                deviceName = "Xiaomi 15 Pro (CN)"
                isChinaRomMode = true
            }
            DevicePreset.CUSTOM -> {
                isChinaRomMode = false
            }
        }
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "notisync_prefs"
        const val DEFAULT_SERVER_URL = "https://noti-sync-worker.example.workers.dev"

        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_IS_CHINA_ROM = "is_china_rom"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_ROOM_ID = "room_id"
        private const val KEY_AES_KEY = "aes_key_base64"
        private const val KEY_FCM_TOKEN = "fcm_token"
        private const val KEY_FILTER_MODE = "filter_mode"
        private const val KEY_SELECTED_PACKAGES = "selected_packages"
        private const val KEY_AUTO_DISMISS_NATIVE = "auto_dismiss_native"
        private const val KEY_WAKE_SCREEN = "wake_screen"
        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_LAST_RECEIVED_TS = "last_received_ts"

        val DEFAULT_WHITELIST_PACKAGES: Set<String> = setOf(
            "com.zing.zalo",
            "com.facebook.orca",
            "org.telegram.messenger",
            "com.whatsapp",
            "com.tencent.mm",
            "com.google.android.gm",
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.google.android.dialer",
            "com.android.incallui",
            "com.VCB",
            "vn.com.techcombank.bb.app",
            "com.mbmobile",
            "com.vnpay.bidv",
            "com.tpb.mb.gprsandroid",
            "com.acb.acbmobile",
            "com.mservice.momotransfer",
            "vn.zalopay",
        )

        private fun detectLikelyChinaRom(): Boolean {
            val model = Build.MODEL.orEmpty().uppercase()
            val device = Build.DEVICE.orEmpty().uppercase()
            return model.endsWith("C") && (model.startsWith("24101") || device == "HAOTIAN")
        }
    }
}
