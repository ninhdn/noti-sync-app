package com.personal.notisync.core

import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.personal.notisync.data.FilterMode

data class NotificationCandidate(
    val packageName: String,
    val appName: String,
    val title: String,
    val body: String,
    val flags: Int,
    val isOngoing: Boolean,
    val isSyncedExtra: Boolean,
    val timestamp: Long,
)

sealed class FilterDecision {
    data object Allow : FilterDecision()
    data class Skip(val reason: String) : FilterDecision()
}

object NotificationFilter {
    const val EXTRA_IS_SYNCED_NOTIFICATION = "com.personal.notisync.IS_SYNCED_NOTIFICATION"
    const val EXTRA_SYNC_ID = "com.personal.notisync.SYNC_ID"

    private val SYSTEM_NOISE_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.miui.securitycenter",
        "com.xiaomi.xmsf",
        "com.android.providers.downloads",
    )

    fun shouldForward(
        candidate: NotificationCandidate,
        ownPackageName: String,
        filterMode: FilterMode,
        selectedPackages: Set<String>,
    ): FilterDecision {
        // 1. Anti-Loop: ignore own app package & any notification tagged as already synced
        if (candidate.packageName == ownPackageName) {
            return FilterDecision.Skip("self_package")
        }
        if (candidate.isSyncedExtra) {
            return FilterDecision.Skip("synced_extra")
        }

        // 2. Noise filtering: ongoing, foreground service, group summary, system noise
        if (candidate.isOngoing ||
            (candidate.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (candidate.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        ) {
            return FilterDecision.Skip("ongoing")
        }
        if ((candidate.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
            return FilterDecision.Skip("group_summary")
        }
        if (candidate.packageName in SYSTEM_NOISE_PACKAGES) {
            return FilterDecision.Skip("system_noise")
        }
        if (candidate.title.isBlank() && candidate.body.isBlank()) {
            return FilterDecision.Skip("empty")
        }

        // 3. App Whitelist / Blacklist
        return when (filterMode) {
            FilterMode.WHITELIST -> {
                if (candidate.packageName in selectedPackages) {
                    FilterDecision.Allow
                } else {
                    FilterDecision.Skip("not_whitelisted")
                }
            }
            FilterMode.BLACKLIST -> {
                if (candidate.packageName in selectedPackages) {
                    FilterDecision.Skip("blacklisted")
                } else {
                    FilterDecision.Allow
                }
            }
        }
    }

    fun extractCandidate(
        context: Context,
        sbn: StatusBarNotification,
    ): NotificationCandidate? {
        val notification = sbn.notification ?: return null
        val extras: Bundle = notification.extras ?: Bundle.EMPTY

        val pkg = sbn.packageName.orEmpty()
        if (pkg.isBlank()) return null

        val appName = resolveAppName(context, pkg)
        val rawTitle = extractTitle(extras)
        val rawBody = extractBody(extras)

        val isSyncedExtra = extras.getBoolean(EXTRA_IS_SYNCED_NOTIFICATION, false)
        val timestamp = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis()

        return NotificationCandidate(
            packageName = pkg,
            appName = appName,
            title = rawTitle,
            body = rawBody,
            flags = notification.flags,
            isOngoing = sbn.isOngoing,
            isSyncedExtra = isSyncedExtra,
            timestamp = timestamp,
        )
    }

    private fun extractTitle(extras: Bundle): String {
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val bigTitle = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim()

        return when {
            !convTitle.isNullOrEmpty() && !title.isNullOrEmpty() && convTitle != title ->
                "$convTitle ($title)"
            !title.isNullOrEmpty() -> title
            !bigTitle.isNullOrEmpty() -> bigTitle
            !convTitle.isNullOrEmpty() -> convTitle
            else -> ""
        }
    }

    @Suppress("DEPRECATION")
    private fun extractBody(extras: Bundle): String {
        // 1. Check MessagingStyle messages array (Zalo, Messenger, Telegram, SMS)
        val rawMessages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
        } else {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
                ?.filterIsInstance<Bundle>()
                ?.toTypedArray()
        }
        if (!rawMessages.isNullOrEmpty()) {
            val formatted = rawMessages.takeLast(3).mapNotNull { msgBundle ->
                val text = msgBundle.getCharSequence("text")?.toString()?.trim()
                val sender = msgBundle.getCharSequence("sender")?.toString()?.trim()
                when {
                    text.isNullOrEmpty() -> null
                    !sender.isNullOrEmpty() -> "$sender: $text"
                    else -> text
                }
            }
            if (formatted.isNotEmpty()) {
                return formatted.joinToString("\n")
            }
        }

        // 2. Check BigText (OTP, bank transaction details, emails)
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        if (!bigText.isNullOrEmpty()) return bigText

        // 3. Standard text
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        if (!text.isNullOrEmpty()) return text

        // 4. InboxStyle textLines
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
        if (!lines.isNullOrEmpty()) {
            return lines.takeLast(4).joinToString("\n")
        }

        return extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
    }

    private fun resolveAppName(context: Context, packageName: String): String {
        return runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        }.getOrElse {
            KNOWN_APP_NAMES[packageName] ?: packageName.substringAfterLast('.')
        }
    }

    private val KNOWN_APP_NAMES = mapOf(
        "com.zing.zalo" to "Zalo",
        "com.facebook.orca" to "Messenger",
        "org.telegram.messenger" to "Telegram",
        "com.whatsapp" to "WhatsApp",
        "com.tencent.mm" to "WeChat",
        "com.google.android.gm" to "Gmail",
        "com.google.android.apps.messaging" to "Tin nhắn",
        "com.android.mms" to "SMS",
        "com.VCB" to "VCB Digibank",
        "vn.com.techcombank.bb.app" to "Techcombank",
        "com.mbmobile" to "MB Bank",
        "com.mservice.momotransfer" to "MoMo",
    )
}
