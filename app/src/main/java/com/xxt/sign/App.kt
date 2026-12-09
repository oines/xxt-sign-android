package com.xxt.sign

import android.app.Application
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.Settings
import com.xxt.sign.study.StudyCheckStore
import com.xxt.sign.study.CourseAuditStore
import com.xxt.sign.study.StudyCourseStore

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ctx = this
        // 日志先初始化：后面所有初始化动作的日志都要能落盘
        com.xxt.sign.core.LogStore.init(this)
        AccountStore.init(this)
        Settings.init(this)
        // 1.10.25 误删过坐标纠偏，升级时复位一次（详见 Settings.migrateCoordShiftOnce）
        Settings.migrateCoordShiftOnce()
        // 抓包开关存在 Settings 里，必须放在 Settings.init 之后
        com.xxt.sign.core.SignTrace.init(this)
        StudyCheckStore.init(this)
        StudyCourseStore.init(this)
        CourseAuditStore.init(this)
    }

    companion object {
        lateinit var ctx: Application
            private set
    }
}
