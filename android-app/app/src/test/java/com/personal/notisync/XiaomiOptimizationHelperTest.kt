package com.personal.notisync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.personal.notisync.device.XiaomiOptimizationHelper
import com.personal.notisync.model.DevicePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class XiaomiOptimizationHelperTest {

    @Test
    fun detectsPocoX4GtGlobalAndXiaomi15ProChinaRom() {
        val poco = XiaomiOptimizationHelper.detectDeviceProfile(
            manufacturer = "Xiaomi",
            model = "22041216G",
            device = "xaga",
            miuiRegion = "VN",
        )
        assertEquals(DevicePreset.POCO_X4_GT, poco.preset)
        assertTrue(poco.isXiaomiOrPoco)
        assertFalse(poco.isLikelyChinaRom)

        val mi15Cn = XiaomiOptimizationHelper.detectDeviceProfile(
            manufacturer = "Xiaomi",
            model = "24101PNB7C",
            device = "haotian",
            miuiRegion = "CN",
        )
        assertEquals(DevicePreset.XIAOMI_15_PRO_CN, mi15Cn.preset)
        assertTrue(mi15Cn.isXiaomiOrPoco)
        assertTrue(mi15Cn.isLikelyChinaRom)
    }

    @Test
    fun optimizationIntentsAlwaysReturnSafeResolvableFallbacks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertNotNull(XiaomiOptimizationHelper.notificationListenerSettingsIntent())
        assertNotNull(XiaomiOptimizationHelper.appInfoSettingsIntent(context))
        assertNotNull(XiaomiOptimizationHelper.ignoreBatteryOptimizationIntent(context))
        assertNotNull(XiaomiOptimizationHelper.miuiAutostartIntent(context))
        assertNotNull(XiaomiOptimizationHelper.miuiBatterySaverIntent(context))
        assertNotNull(XiaomiOptimizationHelper.miuiOtherPermissionsIntent(context))
    }
}
