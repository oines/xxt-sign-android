package com.xxt.sign.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.xxt.sign.core.Account
import com.xxt.sign.core.LogStore
import com.xxt.sign.databinding.ItemAccountBinding

class AccountAdapter(
    private val onRefresh: (Account) -> Unit,
    private val onRelogin: (Account) -> Unit,
    private val onDelete: (Account) -> Unit,
    private val onStudySelect: (Account) -> Unit
) : RecyclerView.Adapter<AccountAdapter.VH>() {

    private var data: List<Account> = emptyList()
    private var studySelectedId: String = ""

    fun submit(list: List<Account>, selectedStudyId: String = studySelectedId) {
        data = list
        studySelectedId = selectedStudyId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemAccountBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = data.size

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(data[position])

    inner class VH(private val b: ItemAccountBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(a: Account) {
            b.tvName.text = a.display
            val sb = StringBuilder()
            if (a.name.isNotBlank()) sb.append(a.maskedPhone).append(" · ")
            sb.append(when (a.authType) {
                Account.AUTH_SMS -> "短信验证码"
                Account.AUTH_WEB -> "网页登录"
                else -> "密码登录"
            })
            sb.append(" · ").append(when (a.status) {
                Account.Status.VALID -> "已登录"
                Account.Status.EXPIRED -> "登录已失效"
                Account.Status.UNAVAILABLE -> "状态待确认"
                Account.Status.UNCHECKED -> if (a.hasSession) "待验证" else "未登录"
            })
            if (a.lastLoginAt > 0) sb.append("\n上次登录 ${LogStore.fullTime(a.lastLoginAt)}")
            if (a.lastError.isNotBlank()) sb.append("\n⚠ ${a.lastError}")
            else if (a.name.isBlank() && a.hasSession) sb.append("\n未获取到真实姓名，可刷新资料")
            b.btnRefreshProfile.setOnClickListener { onRefresh(a) }
            b.tvDetail.text = sb.toString()
            b.btnRelogin.setOnClickListener { onRelogin(a) }
            b.btnDelete.setOnClickListener { onDelete(a) }

            b.rbStudy.setOnCheckedChangeListener(null)
            b.rbStudy.isChecked = a.id == studySelectedId
            b.rbStudy.setOnClickListener { onStudySelect(a) }
        }
    }
}
