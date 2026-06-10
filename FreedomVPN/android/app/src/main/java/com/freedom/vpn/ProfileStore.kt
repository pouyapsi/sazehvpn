package com.freedom.vpn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class ProfileStore(ctx: Context) {
    private val file = File(ctx.filesDir, "freedom_profiles.json")
    private val prefs = ctx.getSharedPreferences("freedom_vpn", Context.MODE_PRIVATE)

    var profiles = mutableListOf<VpnProfile>()
        private set
    var activeId: String?
        get() = prefs.getString("active_id", null)
        set(v) = prefs.edit().putString("active_id", v).apply()

    var ipLockEnabled: Boolean
        get() = prefs.getBoolean("ip_lock", false)
        set(v) = prefs.edit().putBoolean("ip_lock", v).apply()

    val activeProfile get() = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()

    init { load() }

    fun add(p: VpnProfile) {
        profiles.removeAll { it.id == p.id }
        profiles.add(p)
        save()
    }

    fun remove(id: String) {
        profiles.removeAll { it.id == id }
        if (activeId == id) activeId = null
        save()
    }

    fun importText(text: String, filename: String = ""): VpnProfile {
        val list = ConfigImporter.importAny(text, filename)
        val p = list.first()
        add(p)
        return p
    }

    private fun save() {
        val o = JSONObject().apply {
            put("profiles", JSONArray(profiles.map { it.toJson() }))
        }
        file.writeText(o.toString(2))
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONObject(file.readText()).getJSONArray("profiles")
            profiles = (0 until arr.length()).map {
                VpnProfile.fromJson(arr.getJSONObject(it))
            }.toMutableList()
        }
    }
}
