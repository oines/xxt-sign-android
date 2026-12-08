package com.xxt.sign.net

import com.xxt.sign.core.GeoCoord
import com.xxt.sign.core.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 位置签到的提交口径：**先统一换算到 GCJ-02，再原样发出**。
 *
 * 这里盯的就是「填什么发什么」：坐标系选对时，提交值必须和填写值一字不差；
 * 只有真的换了坐标系才会改动数字（而且是 6 位小数）。
 */
class GcjSubmitTest {

    @Test
    fun keepsDigitsWhenAlreadyGcj() {
        val loc = CxApi.resolveGcjLocation("31.889088", "118.902002", Settings.COORD_GCJ02)
        assertNotNull(loc)
        assertEquals("31.889088", loc!!.lat)
        assertEquals("118.902002", loc.lon)
    }

    @Test
    fun noneMeansAlreadyGcjSoNothingChanges() {
        val loc = CxApi.resolveGcjLocation(" 31.8890880 ", " 118.9020020 ", Settings.COORD_NONE)
        assertNotNull(loc)
        // 只 trim，不重新格式化：用户能拿日志一行行对上
        assertEquals("31.8890880", loc!!.lat)
        assertEquals("118.9020020", loc.lon)
    }

    @Test
    fun convertsWgsToGcj() {
        val lat = 31.889088
        val lon = 118.902002
        val loc = CxApi.resolveGcjLocation("$lat", "$lon", Settings.COORD_WGS84)
        assertNotNull(loc)
        val outLat = loc!!.lat.toDouble()
        val outLon = loc.lon.toDouble()

        // 华东一带的偏移量约 500–800 米；转错方向或没转会立刻露馅
        val moved = GeoCoord.distanceMeters(lat, lon, outLat, outLon)
        assertTrue("偏移量异常：$moved 米", moved in 300.0..900.0)

        // 再反解回去应当落回原点（几米以内）
        val back = GeoCoord.gcjToWgs(outLat, outLon)
        val err = GeoCoord.distanceMeters(lat, lon, back.lat, back.lon)
        assertTrue("来回误差过大：$err 米", err < 5.0)
    }

    @Test
    fun convertsBd09ToGcj() {
        val lat = 31.889088
        val lon = 118.902002
        val loc = CxApi.resolveGcjLocation("$lat", "$lon", Settings.COORD_BD09)
        assertNotNull(loc)
        val moved = GeoCoord.distanceMeters(lat, lon, loc!!.lat.toDouble(), loc.lon.toDouble())
        assertTrue("BD-09 → GCJ-02 偏移量异常：$moved 米", moved in 200.0..1200.0)
    }

    @Test
    fun rejectsInvalidOrPlaceholderCoordinates() {
        assertNull(CxApi.resolveGcjLocation("", "118.902002", Settings.COORD_NONE))
        assertNull(CxApi.resolveGcjLocation("-1", "-1", Settings.COORD_NONE))
        // 老师没标点时服务端给 0,0（Null Island），必须当成占位值丢掉
        assertNull(CxApi.resolveGcjLocation("0", "0", Settings.COORD_NONE))
        assertNull(CxApi.resolveGcjLocation("0.0", "0.0", Settings.COORD_NONE))
        assertNull(CxApi.resolveRawLocation("0", "0"))
        assertNull(CxApi.resolveGcjLocation("95.0", "118.9", Settings.COORD_NONE))
        assertNull(CxApi.resolveGcjLocation("31.8", "181.0", Settings.COORD_NONE))
        assertNull(CxApi.resolveGcjLocation("NaN", "118.9", Settings.COORD_NONE))
    }

    @Test
    fun teacherCoordinatesAreUsedAsIs() {
        val loc = CxApi.resolveRawLocation("31.889100", "118.902199", "教学楼A")
        assertNotNull(loc)
        assertEquals("31.889100", loc!!.lat)
        assertEquals("118.902199", loc.lon)
        assertEquals("教学楼A", loc.address)
    }
}
