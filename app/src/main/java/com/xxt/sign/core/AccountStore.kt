package com.xxt.sign.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray

/** 读档失败时保留原记录、禁止写入，避免随后添加账号覆盖旧数据。 */
object AccountStore {

    private lateinit var sp: SharedPreferences

    private val _accounts = MutableStateFlow<List<Account>>(emptyList())
    val accounts: StateFlow<List<Account>> = _accounts

    var locked = false
        private set

    fun init(c: Context) {
        sp = c.getSharedPreferences("xxt_prefs", Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_ACCOUNTS, "[]") ?: "[]"
        locked = false
        try {
            val arr = JSONArray(AccountVault.decrypt(raw))
            val loaded = (0 until arr.length()).map { Account.from(arr.getJSONObject(it)) }
            _accounts.value = loaded
            if (loaded.isNotEmpty() && !AccountVault.isEncrypted(raw)) {
                check(persist(loaded))
            }
            val backup = sp.getString(KEY_BACKUP, null)
            if (!backup.isNullOrBlank() && !AccountVault.isEncrypted(backup)) {
                sp.edit().putString(KEY_BACKUP, AccountVault.encrypt(backup)).apply()
            }
        } catch (_: Exception) {
            locked = true
            _accounts.value = emptyList()
            LogStore.add("账号存储暂时不可用，原数据已保留。请解锁设备后重启应用。", false)
        }
    }

    /** 是否存在读档失败备份（可在界面提示用户） */
    fun hasCorruptBackup(): Boolean =
        locked || !sp.getString(KEY_BACKUP, null).isNullOrBlank()

    private fun persist(list: List<Account>, allowEmpty: Boolean = false): Boolean {
        if (locked || (list.isEmpty() && !allowEmpty && _accounts.value.isNotEmpty())) return false
        val encoded = try {
            AccountVault.encrypt(JSONArray(list.map { it.toJson() }).toString())
        } catch (_: Exception) {
            LogStore.add("无法加密账号数据，原记录已保留", false)
            return false
        }
        sp.edit().putString(KEY_ACCOUNTS, encoded).apply()
        _accounts.value = list
        return true
    }

    /** 仅在凭据已验证、账号未变更且身份一致时提交。返回空串表示成功。 */
    @Synchronized
    fun saveLogin(original: Account?, verified: Account): String {
        if (!verified.hasSession || verified.status != Account.Status.VALID) return "登录尚未确认，请重新登录"
        val list = _accounts.value.toMutableList()
        val index = list.indexOfFirst { it.id == verified.id }
        if (original != null) {
            if (original.id != verified.id || index < 0 || list[index] != original) return "账号已删除或变更，请重新打开"
            if (original.phone != verified.phone || (original.uid.isNotBlank() && original.uid != verified.uid))
                return "登录身份与原账号不符，未保存"
        } else if (index >= 0) return "账号已存在，请使用重新登录"
        if (list.any { it.id != verified.id && (it.phone == verified.phone || it.uid == verified.uid) })
            return "账号已存在，请在原账号上重新登录"
        val saved = verified.copy(name = verified.name.ifBlank {
            original?.takeIf { it.uid == verified.uid }?.name.orEmpty()
        })
        if (index >= 0) list[index] = saved else list.add(saved)
        return if (persist(list)) "" else "账号保存失败，请解锁设备后重试"
    }

    /** 异步任务只更新自己读取的版本，不能恢复已删除的账号或覆盖新登录。 */
    @Synchronized
    fun updateIfCurrent(original: Account, updated: Account): Boolean {
        val list = _accounts.value.toMutableList()
        val index = list.indexOf(original)
        if (index < 0 || original.id != updated.id || original.phone != updated.phone) return false
        if (original.uid.isNotBlank() && original.uid != updated.uid) return false
        if (original == updated) return true
        list[index] = updated.copy()
        return persist(list)
    }

    @Synchronized
    fun rememberFaceIfPresent(id: String, objectId: String) {
        if (_accounts.value.any { it.id == id }) Settings.setFaceObjectId(id, objectId)
    }

    /** 只有用户显式删除才允许把列表写空 */
    @Synchronized
    fun remove(id: String): Boolean {
        if (!persist(_accounts.value.filterNot { it.id == id }, allowEmpty = true)) return false
        Settings.clearFaceObjectId(id)
        return true
    }

    /**
     * 返回 Store 中存储实例的副本。
     * 必须返回副本：调用方（CxSession）会就地修改字段，
     * 如果改的是 Store 里那个实例，StateFlow 会因为新旧值 equals 相等而静默不发射，
     * 界面就永远停在“未登录”。
     */
    fun get(id: String): Account? = _accounts.value.firstOrNull { it.id == id }?.copy()

    /** 保留旧版备份键；备份与主记录分别加密。 */
    private const val KEY_BACKUP = "accounts_corrupt_backup"

    private const val KEY_ACCOUNTS = "accounts"
}
