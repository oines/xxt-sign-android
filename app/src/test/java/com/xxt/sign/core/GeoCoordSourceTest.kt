package com.xxt.sign.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坐标系换算的回归测试。
 *
 * ## 核心事实：学习通要的是 WGS-84
 *
 * 真机实测（2026-11-26）：提交 GCJ-02 坐标 `31.889100,118.902199`
 * （离教室真实距离 112 米），学习通报「**超出签到范围 1001 米**」。
 *
 * 把同一个值当 WGS 转一次 GCJ 后，离教室 431 米 —— 说明**服务端自己会做
 * 一次 WGS→GCJ 再算距离**。若我们提交的已经是 GCJ，它就多转了一次。
 *
 * 反过来「原样提交系统 GPS 的 WGS 值」可以签到成功。
 *
 * 所以 [GeoCoord.toPlatform] 统一输出 **WGS-84**：
 *
 * | 用户声明 | 提交前动作 |
 * |---|---|
 * | WGS-84 / 不转换 | 原样 |
 * | GCJ-02 | GCJ→WGS 反解 |
 * | BD-09 | BD→GCJ→WGS |
 */
class GeoCoordSourceTest {

    private val lat = 31.889088
    private val lon = 118.902002

    /** 默认（不转换）：原样返回，一个数字都不许动 */
    @Test
    fun `不转换时原样返回`() {
        val r = GeoCoord.toPlatform(lat, lon, Settings.COORD_NONE)
        assertEquals(lat, r.lat, 0.0)
        assertEquals(lon, r.lon, 0.0)
    }

    /** 声明是 WGS-84：原样提交（平台自己会转） */
    @Test
    fun `WGS-84 输入原样返回`() {
        val r = GeoCoord.toPlatform(lat, lon, Settings.COORD_WGS84)
        assertEquals(lat, r.lat, 0.0)
        assertEquals(lon, r.lon, 0.0)
    }

    /** 声明是 GCJ-02：必须反解成 WGS，位移约 531 米 */
    @Test
    fun `GCJ-02 输入会反解成 WGS`() {
        val r = GeoCoord.toPlatform(lat, lon, Settings.COORD_GCJ02)
        val moved = GeoCoord.distanceMeters(lat, lon, r.lat, r.lon)
        assertTrue("应约 531 米，实际 $moved", moved in 450.0..650.0)
        // 反解后再正解，必须回到原点（平台就是这么干的）
        val back = GeoCoord.wgsToGcj(r.lat, r.lon)
        val err = GeoCoord.distanceMeters(lat, lon, back.lat, back.lon)
        assertTrue("往返误差应 < 0.1 米，实际 $err", err < 0.1)
    }

    /** BD-09：先转 GCJ 再转 WGS，往返必须闭合 */
    @Test
    fun `BD-09 输入能换算成 WGS`() {
        val bd = GeoCoord.gcjToBd09(lat, lon)
        val wgs = GeoCoord.toPlatform(bd.lat, bd.lon, Settings.COORD_BD09)
        // 再由 WGS 正解回 GCJ（平台动作），应接近原始的 GCJ 值
        val backGcj = GeoCoord.wgsToGcj(wgs.lat, wgs.lon)
        val err = GeoCoord.distanceMeters(lat, lon, backGcj.lat, backGcj.lon)
        assertTrue("BD→WGS→GCJ 往返误差应 < 5 米，实际 $err", err < 5.0)
    }

    /** 关键的「少转一次」回归：GCJ 输入必须真的发生位移 */
    @Test
    fun `GCJ 输入不能原样提交`() {
        val r = GeoCoord.toPlatform(lat, lon, Settings.COORD_GCJ02)
        assertTrue(
            "GCJ-02 声明必须反解成 WGS，否则平台会多转一次（历史 1001 米事故）",
            r.lat != lat || r.lon != lon
        )
    }

    /** 事故数值复核：提交值离教室 112 米 */
    @Test
    fun `事故提交值离教室约一百一十米`() {
        val d = GeoCoord.distanceMeters(31.889100, 118.902199, 31.889037, 118.903384)
        assertTrue("应约 112 米，实际 $d", d in 100.0..125.0)
    }

    /** 事故成因复核：平台把 GCJ 当 WGS 再转一次 → 离教室 431 米量级 */
    @Test
    fun `平台多转一次会到四百米量级`() {
        val doubleShifted = GeoCoord.wgsToGcj(31.889100, 118.902199)
        val d = GeoCoord.distanceMeters(doubleShifted.lat, doubleShifted.lon, 31.889037, 118.903384)
        assertTrue("应约 431 米，实际 $d", d in 380.0..480.0)
    }
}
