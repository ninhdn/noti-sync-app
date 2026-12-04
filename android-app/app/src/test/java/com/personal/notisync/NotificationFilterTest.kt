package com.personal.notisync

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.core.app.ApplicationProvider
import com.personal.notisync.core.FilterDecision
import com.personal.notisync.core.NotificationCandidate
import com.personal.notisync.core.NotificationFilter
import com.personal.notisync.data.FilterMode
import com.personal.notisync.data.PrefsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationFilterTest {

    private fun baseCandidate(
        pkg: String = "com.zing.zalo",
        title: String = "Minh Anh",
        body: String = "Tối nay 7h nhé",
        flags: Int = 0,
        isOngoing: Boolean = false,
        isSyncedExtra: Boolean = false,
    ) = NotificationCandidate(
        packageName = pkg,
        appName = "Zalo",
        title = title,
        body = body,
        flags = flags,
        isOngoing = isOngoing,
        isSyncedExtra = isSyncedExtra,
        timestamp = 1764879600000L,
    )

    @Test
    fun blocksOwnPackageAndSyncedExtraAntiLoop() {
        val own = NotificationFilter.shouldForward(
            candidate = baseCandidate(pkg = "com.personal.notisync"),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.BLACKLIST,
            selectedPackages = emptySet(),
        )
        assertEquals(FilterDecision.Skip("self_package"), own)

        val extra = NotificationFilter.shouldForward(
            candidate = baseCandidate(isSyncedExtra = true),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.WHITELIST,
            selectedPackages = setOf("com.zing.zalo"),
        )
        assertEquals(FilterDecision.Skip("synced_extra"), extra)
    }

    @Test
    fun blocksOngoingGroupSummarySystemNoiseAndEmpty() {
        val ongoing = NotificationFilter.shouldForward(
            candidate = baseCandidate(isOngoing = true),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.WHITELIST,
            selectedPackages = setOf("com.zing.zalo"),
        )
        assertEquals(FilterDecision.Skip("ongoing"), ongoing)

        val summary = NotificationFilter.shouldForward(
            candidate = baseCandidate(flags = Notification.FLAG_GROUP_SUMMARY),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.WHITELIST,
            selectedPackages = setOf("com.zing.zalo"),
        )
        assertEquals(FilterDecision.Skip("group_summary"), summary)

        val sysUi = NotificationFilter.shouldForward(
            candidate = baseCandidate(pkg = "com.android.systemui"),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.BLACKLIST,
            selectedPackages = emptySet(),
        )
        assertEquals(FilterDecision.Skip("system_noise"), sysUi)

        val empty = NotificationFilter.shouldForward(
            candidate = baseCandidate(title = "  ", body = ""),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.WHITELIST,
            selectedPackages = setOf("com.zing.zalo"),
        )
        assertEquals(FilterDecision.Skip("empty"), empty)
    }

    @Test
    fun enforcesWhitelistAndBlacklistModes() {
        val allowedWhitelist = NotificationFilter.shouldForward(
            candidate = baseCandidate(pkg = "com.zing.zalo"),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.WHITELIST,
            selectedPackages = PrefsManager.DEFAULT_WHITELIST_PACKAGES,
        )
        assertEquals(FilterDecision.Allow, allowedWhitelist)

        val skippedWhitelist = NotificationFilter.shouldForward(
            candidate = baseCandidate(pkg = "com.zhiliaoapp.musically"),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.WHITELIST,
            selectedPackages = PrefsManager.DEFAULT_WHITELIST_PACKAGES,
        )
        assertEquals(FilterDecision.Skip("not_whitelisted"), skippedWhitelist)

        val skippedBlacklist = NotificationFilter.shouldForward(
            candidate = baseCandidate(pkg = "com.spotify.music"),
            ownPackageName = "com.personal.notisync",
            filterMode = FilterMode.BLACKLIST,
            selectedPackages = setOf("com.spotify.music"),
        )
        assertEquals(FilterDecision.Skip("blacklisted"), skippedBlacklist)
    }

    @Test
    fun extractsMessagingStyleAndBigTextFromStatusBarNotification() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sender = Person.Builder().setName("Nguyễn Văn A").build()
        val notification = NotificationCompat.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(
                NotificationCompat.MessagingStyle(sender)
                    .setConversationTitle("Nhóm Dự Án")
                    .addMessage("Mã xác nhận 992811", 1764879600000L, sender)
            )
            .build()

        val sbn = buildMockSbn("com.zing.zalo", notification)
        val candidate = NotificationFilter.extractCandidate(context, sbn)
        assertNotNull(candidate)
        assertTrue(candidate!!.body.contains("992811"))
        assertTrue(candidate.title.contains("Nhóm Dự Án"))
    }

    @Suppress("DEPRECATION")
    private fun buildMockSbn(pkg: String, notification: Notification): StatusBarNotification {
        return StatusBarNotification(
            pkg,
            pkg,
            101,
            null,
            1000,
            0,
            0,
            notification,
            android.os.Process.myUserHandle(),
            1764879600000L,
        )
    }
}
