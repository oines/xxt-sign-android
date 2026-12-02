package com.xxt.sign.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「提交坐标形式」的对照实验支撑。
 *
 * ## 背景数据（真机实测 2026-11-26）
 *
 * ```
 * 模拟定位注入(系统给的 WGS)   31.891317, 118.897072
 * 教室实际(GCJ-02)            31.889135, 118.902080
 * 两者相距                    531 米
 * 注入值转 GCJ                31.889135, 118.902080  ← 与教室差 0.1 米
 * ```
 *
 * 也就是说**坐标本身完全正确**，唯一的不确定是「学习通要 WGS 还是 GCJ」。
 * 三种提交形式就是为了一次性定论。
 */
class SubmitFormTest {

    /** 系统给的原始值（WGS） */
    private val sysLat = 31.891317
    private val sysLon = 118.897072

    /** 教室实际位置（GCJ） */
    private val roomLat = 31.889135
    private val roomLon = 118.902080

    /** 默认 WGS：原样发系统值 */
    @Test
    fun `提交WGS时原样发出`() {
        val wgs = GeoCoord.LatLng(sysLat, sysLon)
        val out = GeoCoord.applySubmitForm(wgs, wgs, Settings.SUBMIT_WGS)
        assertEquals(sysLat, out.lat, 0.0)
        assertEquals(sysLon, out.lon, 0.0)
    }

    /** 提交 GCJ：把系统 WGS 转成 GCJ，应精确落在教室点上 */
    @Test
    fun `提交GCJ时正好落在教室坐标上`() {
        val wgs = GeoCoord.LatLng(sysLat, sysLon)
        val out = GeoCoord.applySubmitForm(wgs, wgs, Settings.SUBMIT_GCJ)
        val err = GeoCoord.distanceMeters(roomLat, roomLon, out.lat, out.lon)
        assertTrue("与教室应差 1 米以内，实际 $err", err < 1.0)
    }

    /** 两种形式相差一个偏移量（531 米），这是判断平台口径的关键差距 */
    @Test
    fun `WGS与GCJ两种提交形式相差约五百米`() {
        val wgs = GeoCoord.LatLng(sysLat, sysLon)
        val a = GeoCoord.applySubmitForm(wgs, wgs, Settings.SUBMIT_WGS)
        val b = GeoCoord.applySubmitForm(wgs, wgs, Settings.SUBMIT_GCJ)
        val d = GeoCoord.distanceMeters(a.lat, a.lon, b.lat, b.lon)
        assertTrue("应约 531 米，实际 $d", d in 450.0..650.0)
    }

    /** 原样：不管归一化结果是什么，都发原始值 */
    @Test
    fun `原样提交不做任何处理`() {
        val original = GeoCoord.LatLng(31.889100, 118.902199)
        val wgs = GeoCoord.LatLng(sysLat, sysLon)
        val out = GeoCoord.applySubmitForm(wgs, original, Settings.SUBMIT_RAW)
        assertEquals(original.lat, out.lat, 0.0)
        assertEquals(original.lon, out.lon, 0.0)
    }

    /** 默认必须是 WGS —— 历史验证过这条路径能签到成功 */
    @Test
    fun `默认提交形式是WGS`() {
        assertEquals("wgs", Settings.SUBMIT_WGS)
    }
}
