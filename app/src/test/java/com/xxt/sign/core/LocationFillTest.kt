package com.xxt.sign.core

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.view.LayoutInflater
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import com.xxt.sign.App
import com.xxt.sign.R
import com.xxt.sign.databinding.DialogLocationBinding
import com.xxt.sign.net.CxApi
import com.xxt.sign.sign.SignPlanner
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 位置弹窗两模式（固定坐标 + 获取当前坐标并填入 / 使用当前位置）与占位坐标过滤回归测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = App::class)
class LocationFillTest {

    @Test
    fun dialogHasTwoModeToggleAndFixedAutofillControls() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val themed = ContextThemeWrapper(base, R.style.Theme_XXTSign)
        val binding = DialogLocationBinding.inflate(LayoutInflater.from(themed))

        assertNotNull(binding.toggleLocationMode)
        assertNotNull(binding.btnModeFixed)
        assertNotNull(binding.btnModeRealtime)
        assertNotNull(binding.groupFixed)
        assertNotNull(binding.groupRealtime)
        assertNotNull(binding.btnFillCurrentLocation)
        assertNotNull(binding.btnPasteOrConvert)
        assertNotNull(binding.btnSystemCoordSource)
        assertNotNull(binding.tvLocStatus)
        assertNotNull(binding.tvSubmitPreview)
        assertEquals("固定坐标", binding.btnModeFixed.text.toString())
        assertEquals("使用当前位置", binding.btnModeRealtime.text.toString())
        assertEquals("获取当前坐标并填入", binding.btnFillCurrentLocation.text.toString())

        val res = base.resources
        assertEquals(0, res.getIdentifier("swUseCurrent", "id", base.packageName))
    }

    @Test
    fun isValidCoordRejectsPlaceholdersAndOutOfRange() {
        assertTrue(LocationHelper.isValidCoord(31.891270, 118.896994))
        assertFalse(LocationHelper.isValidCoord(0.0, 0.0))
        assertFalse(LocationHelper.isValidCoord(-1.0, -1.0))
        assertFalse(LocationHelper.isValidCoord(91.0, 118.9))
        assertFalse(LocationHelper.isValidCoord(31.9, 181.0))
        assertFalse(LocationHelper.isValidCoord(Double.NaN, 118.9))
        assertFalse(LocationHelper.isValidCoord(31.9, Double.POSITIVE_INFINITY))
    }

    @Test
    fun bestCachedSkipsZeroAndMinusOnePlaceholdersAndConvertsToBd09() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadow = shadowOf(lm)

        fun loc(provider: String, lat: Double, lon: Double) = Location(provider).apply {
            latitude = lat
            longitude = lon
            accuracy = 10f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }

        shadow.setLastKnownLocation(LocationManager.GPS_PROVIDER, loc(LocationManager.GPS_PROVIDER, 0.0, 0.0))
        shadow.setLastKnownLocation(LocationManager.NETWORK_PROVIDER, loc(LocationManager.NETWORK_PROVIDER, -1.0, -1.0))
        assertNull(LocationHelper.bestCached(lm))

        shadow.setLastKnownLocation(
            LocationManager.NETWORK_PROVIDER,
            loc(LocationManager.NETWORK_PROVIDER, 31.891270, 118.896994)
        )
        val cached = LocationHelper.bestCached(lm)
        assertNotNull(cached)

        val bd = LocationHelper.toBd09Fix(cached!!, Settings.COORD_WGS84)
        assertNotNull(bd)
        val expected = GeoCoord.wgsToBd09(31.891270, 118.896994)
        assertEquals(LocationHelper.formatCoord(expected.lat), bd!!.latText)
        assertEquals(LocationHelper.formatCoord(expected.lon), bd.lonText)
    }

    @Test
    fun signPlannerRequirementRespectsBothModesAndMatchedFavoriteName() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Settings.init(ctx)
        Settings.useCurrentLocation = false
        Settings.latitude = ""
        Settings.longitude = ""

        val detected = SignPlanner.Detected(
            aid = "1001",
            courseId = "c1",
            classId = "cl1",
            courseName = "高数",
            otherId = CxApi.TYPE_LOCATION,
            isSignOut = false,
            label = "位置签到",
            accountIds = listOf("a"),
            accountNames = listOf("张三"),
            detail = JSONObject()
        )

        // 固定坐标模式且未填或为占位值 → 需要打开位置弹窗
        assertEquals(SignPlanner.Requirement.LOCATION, detected.requirement)
        Settings.latitude = "0"
        Settings.longitude = "0"
        assertEquals(SignPlanner.Requirement.LOCATION, detected.requirement)

        // 填入有效固定坐标并匹配收藏名
        Settings.latitude = "31.895262"
        Settings.longitude = "118.909803"
        Settings.favoriteLocations = listOf(
            Settings.FavoriteLocation("一教302", "31.895262", "118.909803", Settings.COORD_BD09)
        )
        assertEquals(SignPlanner.Requirement.NONE, detected.requirement)
        assertEquals("一教302", Settings.matchedFavoriteName())

        // 使用当前位置模式 → 即使清空固定坐标也不缺坐标（签到时实时取）
        Settings.latitude = ""
        Settings.longitude = ""
        Settings.useCurrentLocation = true
        assertEquals(SignPlanner.Requirement.NONE, detected.requirement)
    }
}
