package com.xxt.sign.net

import com.xxt.sign.core.GeoCoord
import com.xxt.sign.core.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 学习通官方位置签到坐标系（BD-09 / `bd09ll`）转换与整串粘贴解析单测。
 */
class Bd09SubmitTest {

    @Test
    fun keepsDigitsWhenAlreadyBd09OrRaw() {
        val bd = CxApi.resolveBd09Location(" 31.8952620 ", " 118.9098030 ", Settings.COORD_BD09)
        assertNotNull(bd)
        assertEquals("31.8952620", bd!!.lat)
        assertEquals("118.9098030", bd.lon)

        val raw = CxApi.resolveBd09Location("31.895262", "118.909803", Settings.COORD_NONE)
        assertNotNull(raw)
        assertEquals("31.895262", raw!!.lat)
        assertEquals("118.909803", raw.lon)
    }

    @Test
    fun convertsGcj02AndWgs84ToBd09() {
        val wgsLat = 31.891270
        val wgsLon = 118.896994
        val gcj = GeoCoord.wgsToGcj(wgsLat, wgsLon)

        val fromWgs = CxApi.resolveBd09Location("$wgsLat", "$wgsLon", Settings.COORD_WGS84)
        val fromGcj = CxApi.resolveBd09Location("${gcj.lat}", "${gcj.lon}", Settings.COORD_GCJ02)
        assertNotNull(fromWgs)
        assertNotNull(fromGcj)

        // 同一物理点的 WGS-84 与 GCJ-02 换算到 BD-09 应当重合（误差 < 1 米）
        val diff = GeoCoord.distanceMeters(
            fromWgs!!.lat.toDouble(), fromWgs.lon.toDouble(),
            fromGcj!!.lat.toDouble(), fromGcj.lon.toDouble()
        )
        assertTrue("WGS→BD09 与 GCJ→BD09 应重合，实际差 $diff 米", diff < 1.0)

        // 反解回 WGS-84 应落回原点
        val backGcj = GeoCoord.bd09ToGcj(fromWgs.lat.toDouble(), fromWgs.lon.toDouble())
        val backWgs = GeoCoord.gcjToWgs(backGcj.lat, backGcj.lon)
        val roundTripErr = GeoCoord.distanceMeters(wgsLat, wgsLon, backWgs.lat, backWgs.lon)
        assertTrue("往返误差过大：$roundTripErr 米", roundTripErr < 5.0)
    }

    @Test
    fun parsesSmartPastedCoordPairsInBothOrders() {
        // 百度/高德拾取器常见的「经度,纬度」顺序
        val lonLat = CxApi.parseCoordPair("118.909803,31.895262")
        assertEquals("31.895262" to "118.909803", lonLat)

        // 标准「纬度, 经度」顺序及中文逗号/空格分隔
        val latLon = CxApi.parseCoordPair("31.895262, 118.909803")
        assertEquals("31.895262" to "118.909803", latLon)

        val cnComma = CxApi.parseCoordPair("118.909803，31.895262")
        assertEquals("31.895262" to "118.909803", cnComma)

        val spaces = CxApi.parseCoordPair("31.895262   118.909803")
        assertEquals("31.895262" to "118.909803", spaces)

        // 非法或占位值拒绝
        assertNull(CxApi.parseCoordPair("0,0"))
        assertNull(CxApi.parseCoordPair("-1,-1"))
        assertNull(CxApi.parseCoordPair("31.895262"))
        assertNull(CxApi.parseCoordPair("abc,def"))
    }
}
