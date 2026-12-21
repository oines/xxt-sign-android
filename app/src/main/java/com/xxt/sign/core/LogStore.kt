package com.xxt.sign.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 运行日志：内存环形列表（给日志页展示）+ **文件持久化（给排查用）**。
 *
 * ## 为什么要落盘
 *
 * 原来只存内存，App 一重启就没了；logcat 缓冲区又很容易被后续日志挤掉。
 * 真机排查时经常出现「用户刚复现完，我们却什么都看不到」。
 *
 * 落盘后可以直接 `adb pull /data/data/com.xxt.sign/files/runtime.log` 拿到完整现场，
 * 不用再让用户截图、也不用担心重启。
 *
 * 文件策略：单文件上限 [MAX_FILE_BYTES]，超了就把旧文件挪成 `.1`，
 * 只保留一代 —— 排查窗口够长，又不会无限占空间。
 */
object LogStore {
    private const val TAG = "XXTSign"

    data class Item(val time: Long, val text: String, val ok: Boolean)

    private val _items = MutableStateFlow<List<Item>>(emptyList())
    val items: StateFlow<List<Item>> = _items

    // 刷课时多个协程同时打日志，SimpleDateFormat 也不是线程安全的
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val fullFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    private const val MAX_FILE_BYTES = 2L * 1024 * 1024

    private var logFile: File? = null
    private val writeLock = Any()

    /** 在 Application.onCreate 里调用一次 */
    fun init(ctx: Context) {
        logFile = File(ctx.filesDir, "runtime.log")
    }

    private val phonePattern = Regex("""(?<!\d)(1\d{2})\d{4}(\d{4})(?!\d)""")

    @Synchronized
    fun add(text: String, ok: Boolean = true) {
        val safe = phonePattern.replace(text) { it.groupValues[1] + "****" + it.groupValues[2] }
        Log.i(TAG, safe)
        // 直接改 value 会丢并发写入：两个协程同时读到同一份旧列表，后写的那个覆盖先写的
        val list = _items.value.toMutableList()
        list.add(0, Item(System.currentTimeMillis(), safe, ok))
        while (list.size > 500) list.removeAt(list.size - 1)
        _items.value = list
        appendToFile(safe)
    }

    /** 追加一行到文件；任何异常都吞掉 —— 写日志绝不能影响主流程 */
    private fun appendToFile(text: String) {
        val f = logFile ?: return
        synchronized(writeLock) {
            runCatching {
                if (f.length() > MAX_FILE_BYTES) {
                    val old = File(f.parentFile, "runtime.log.1")
                    runCatching { old.delete() }
                    runCatching { f.renameTo(old) }
                }
                val line = fullFmt.format(Date()) + "  " + text.replace("\n", " ⏎ ") + "\n"
                f.appendText(line)
            }
        }
    }

    /** 日志文件路径（给「导出」/排查用） */
    fun filePath(): String = logFile?.absolutePath ?: ""

    @Synchronized
    fun clear() {
        _items.value = emptyList()
        runCatching { logFile?.delete() }
    }

    @Synchronized
    fun time(t: Long): String = fmt.format(Date(t))

    @Synchronized
    fun fullTime(t: Long): String = fullFmt.format(Date(t))
}
