package com.personal.notisync

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.personal.notisync.core.AndroidNotificationDisplayer
import com.personal.notisync.device.XiaomiOptimizationHelper
import com.personal.notisync.model.DevicePreset
import com.personal.notisync.service.BootReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Android15CompatibilityTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun tc04c_android15Api35Xiaomi15ProSpecialUseServiceAndBootReceiver() {
        val profile = XiaomiOptimizationHelper.detectDeviceProfile(
            manufacturer = "Xiaomi",
            model = "24101PNB7C",
            device = "haotian",
            miuiRegion = "CN",
        )
        assertEquals(DevicePreset.XIAOMI_15_PRO_CN, profile.preset)
        assertTrue(profile.isLikelyChinaRom)

        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        assertTrue(
            pkgInfo.requestedPermissions.orEmpty()
                .contains("android.permission.FOREGROUND_SERVICE_SPECIAL_USE"),
        )

        val realDisplayer = AndroidNotificationDisplayer(context)
        val id = realDisplayer.showSyncedNotification(
            syncId = "api35_test_1",
            peerDeviceName = "POCO X4 GT",
            appName = "Zalo",
            title = "Test API 35",
            body = "Nội dung kiểm thử Android 15",
            wakeScreen = true,
        )
        assertTrue(id >= 1000)

        val receiver = BootReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
    }
}
