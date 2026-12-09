package com.xxt.sign.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.core.SignTrace
import com.xxt.sign.databinding.FragmentLogBinding
import kotlinx.coroutines.launch

class LogFragment : Fragment() {

    private var _b: FragmentLogBinding? = null
    private val b get() = _b!!

    private val adapter = LogAdapter()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, s: Bundle?): View {
        _b = FragmentLogBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.recycler.layoutManager = LinearLayoutManager(requireContext())
        b.recycler.adapter = adapter
        b.btnClear.setOnClickListener {
            LogStore.clear()
            SignTrace.clear()
            renderTraceHint()
        }
        b.swSignTrace.isChecked = Settings.signTraceEnabled
        b.swSignTrace.setOnCheckedChangeListener { _, checked ->
            Settings.signTraceEnabled = checked
            SignTrace.setEnabled(checked)
            renderTraceHint()
        }
        renderTraceHint()
        viewLifecycleOwner.lifecycleScope.launch {
            LogStore.items.collect { adapter.submit(it) }
        }
    }

    /** 提示抓包落在哪、怎么读；关闭时也说明一行 */
    private fun renderTraceHint() {
        val binding = _b ?: return
        binding.tvSignTraceHint.text = if (Settings.signTraceEnabled) {
            val path = SignTrace.traceFilePath().ifBlank { "（外部目录不可用，已退回私有目录）" }
            "已开启：写 $path\nadb shell cat \"$path\"\n" +
                "Cookie / Authorization 不落盘；姓名、学号、设备码、地址已打码。读完记得关掉并「清空」。"
        } else {
            "关闭：不写盘。遇到「签到环境异常」可临时打开，用 adb 读 trace 排查；" +
                "Cookie / Authorization 不落盘，姓名、学号、设备码、地址会打码。"
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _b = null
    }
}
