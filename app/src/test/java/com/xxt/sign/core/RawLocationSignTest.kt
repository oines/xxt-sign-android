package com.xxt.sign.core

import android.content.Context
import android.view.LayoutInflater
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import com.xxt.sign.App
import com.xxt.sign.R
import com.xxt.sign.databinding.DialogLocationBinding
import com.xxt.sign.net.CxApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 位置签到「固定原样提交」与「获取当前坐标并填入」回归测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = App::class)
class RawLocationSignTest {

    @Test
    fun settingsHardcodeRawSubmissionEvenWithLegacyPrefs() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("xxt_prefs", Context.MODE_PRIVATE).edit()
            .putString("coordSource", Settings.COORD_GCJ02)
            .putString("submitForm", Settings.SUBMIT_GCJ)
            .commit()

        Settings.init(ctx)

        assertEquals(Settings.COORD_NONE, Settings.coordSource)
        assertEquals(Settings.SUBMIT_RAW, Settings.submitForm)

        // 即使外部再次写入非原样值，读取结果仍固定为原样提交
        Settings.coordSource = Settings.COORD_BD09
        Settings.submitForm = Settings.SUBMIT_WGS
        assertEquals(Settings.COORD_NONE, Settings.coordSource)
        assertEquals(Settings.SUBMIT_RAW, Settings.submitForm)
    }

    @Test
    fun resolveRawLocationSubmitsExactCoordinatesWithoutConversion() {
        val loc = CxApi.resolveRawLocation(" 31.889088 ", " 118.902002 ", "教学楼A")
        assertNotNull(loc)
        assertEquals("31.889088", loc!!.lat)
        assertEquals("118.902002", loc.lon)
        assertEquals("教学楼A", loc.address)

        // 无效或占位坐标会被过滤
        assertNull(CxApi.resolveRawLocation("", "118.902002"))
        assertNull(CxApi.resolveRawLocation("-1", "-1"))
        assertNull(CxApi.resolveRawLocation("95.0", "118.9"))
        assertNull(CxApi.resolveRawLocation("31.8", "181.0"))
        assertNull(CxApi.resolveRawLocation("NaN", "118.9"))
    }

    @Test
    fun locationDialogHasAutofillButtonAndNoCoordSystemPickers() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val themed = ContextThemeWrapper(base, R.style.Theme_XXTSign)
        val binding = DialogLocationBinding.inflate(LayoutInflater.from(themed))

        assertNotNull(binding.btnGetCurrentLocation)
        assertNotNull(binding.tvLocStatus)
        assertNotNull(binding.etLat)
        assertNotNull(binding.etLon)
        assertEquals("获取当前坐标并填入", binding.btnGetCurrentLocation.text.toString())

        // 确认旧的坐标系与提交形式选择按钮已被移除
        val res = base.resources
        assertEquals(0, res.getIdentifier("btnCoordSource", "id", base.packageName))
        assertEquals(0, res.getIdentifier("btnSubmitForm", "id", base.packageName))
    }

    @Test
    fun formatCoordUsesSixDecimalUsLocale() {
        assertEquals("31.889088", LocationHelper.formatCoord(31.8890884))
        assertEquals("118.902002", LocationHelper.formatCoord(118.902002))
    }
}
