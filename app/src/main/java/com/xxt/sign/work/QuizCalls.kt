package com.xxt.sign.work

import okhttp3.Call
import okhttp3.EventListener
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** 只取消本轮自己的请求，不影响其它页面共用的连接池。 */
class QuizCalls : EventListener() {
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false

    override fun callStart(call: Call) {
        calls.add(call)
        if (closed) call.cancel()
    }

    override fun callEnd(call: Call) { calls.remove(call) }
    override fun callFailed(call: Call, ioe: IOException) { calls.remove(call) }

    fun cancel() {
        closed = true
        calls.forEach { it.cancel() }
        calls.clear()
    }
}
