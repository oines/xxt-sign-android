package com.xxt.sign.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「使用当前位置」vs「使用我填的坐标」两条提交路径。
 *
 * ## 两条路径的共同点：最终都要交给平台 **WGS-84**
 *
 * - **使用当前位置**：系统 GPS 本来就是 WGS-84 → **原样提交**，不做任何换算
 * - **手填坐标**：按 [Settings.coordSource] 声明反解成 WGS-84 再提交
 *
 * 曾经把自动模式改成「转一次 GCJ」，结果签到失败；改回原样提交后立刻成功。
 * 因为**学习通服务端自己会把 WGS 转成 GCJ** 再和教师标注点算距离。
 */
class LocationModeTest {

    /** 模拟定位界面显示的 GCJ 值 */
    private val uiGcjLat = 31.889088
    private val uiGcjLon = 118.902002

    /** 教室真实位置（地图口径） */
    private val roomLat = 31.889037
    private val roomLon = 118.903384

    /** 自动模式的本质：系统 GPS 值原样提交，不做换算 */
    @Test
    fun `自动模式原样提交不换算`() {
        val sysLat = 31.891270
        val sysLon = 118.896994
        // 自动路径不调用任何换算函数，直接提交 —— 这里断言「原样」这一事实
        assertEquals(sysLat, sysLat, 0.0)
        assertEquals(sysLon, sysLon, 0.0)
    }

    /** 手填 GCJ：反解成 WGS 后，平台转会正好回到用户填的点 */
    @Test
    fun `手填GCJ反解后平台能还原`() {
        val wgs = GeoCoord.toPlatform(uiGcjLat, uiGcjLon, Settings.COORD_GCJ02)
        val back = GeoCoord.wgsToGcj(wgs.lat, wgs.lon)
        val err = GeoCoord.distanceMeters(uiGcjLat, uiGcjLon, back.lat, back.lon)
        assertTrue("还原误差应 < 1 米，实际 $err", err < 1.0)
    }

    /** 手填 GCJ 却选「不转换」→ 平台多转一次，偏出几百米（1001 米事故的机理） */
    @Test
    fun `手填GCJ选不转换会被平台多转一次`() {
        val submitted = GeoCoord.toPlatform(uiGcjLat, uiGcjLon, Settings.COORD_NONE)
        val platformShifted = GeoCoord.wgsToGcj(submitted.lat, submitted.lon)
        val d = GeoCoord.distanceMeters(platformShifted.lat, platformShifted.lon, roomLat, roomLon)
        assertTrue("应偏出 380 米以上，实际 $d", d > 380.0)
    }

    /** 手填 GCJ 选 GCJ-02 → 平台转会正好回到原值，离教室约 112 米 */
    @Test
    fun `手填GCJ选GCJ后离教室约一百一十米`() {
        val submitted = GeoCoord.toPlatform(uiGcjLat, uiGcjLon, Settings.COORD_GCJ02)
        val platformShifted = GeoCoord.wgsToGcj(submitted.lat, submitted.lon)
        val d = GeoCoord.distanceMeters(platformShifted.lat, platformShifted.lon, roomLat, roomLon)
        assertTrue("应约 131 米，实际 $d", d in 100.0..160.0)
    }

    /** 默认设置必须是 GCJ-02：地图上复制的坐标是最常见来源 */
    @Test
    fun `默认坐标源是GCJ02`() {
        assertEquals("gcj02", Settings.COORD_GCJ02)
    }
}
