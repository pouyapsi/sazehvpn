package com.sazeh.vpn

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

// ─── Protocol types ───────────────────────────────────────────────────────────

enum class Protocol(val tag: String, val displayName: String) {
    SAZEH_V1  ("sazeh_v1",    "SazehV1 (AES-GCM/TCP)"),
    SAZEH_TLS ("sazeh_tls",   "SazehTLS (AES-GCM/TLS)"),
    SAZEH_HTTP("sazeh_http",  "SazehHTTP (obfuscated)");

    companion object {
        fun fromTag(tag: String) = entries.firstOrNull { it.tag == tag } ?: SAZEH_V1
    }
}

// ─── Server endpoint ──────────────────────────────────────────────────────────

data class ServerEndpoint(
    val host: String,
    val port: Int,
    val protocol: Protocol,
    val weight: Int = 1,
    val obfuscationKey: String = "",
) {
    /** Show only last IP octet or domain suffix — never expose full address */
    val maskedHost: String get() {
        return if (host.matches(Regex("""\d+\.\d+\.\d+\.\d+"""))) {
            "***.***.***.${host.substringAfterLast('.')}"
        } else {
            val dot = host.indexOf('.')
            if (dot > 0) "***${host.substring(dot)}" else "***"
        }
    }

    fun toJson() = JSONObject().apply {
        put("host", host)
        put("port", port)
        put("protocol", protocol.tag)
        put("weight", weight)
        put("obfuscation_key", obfuscationKey)
    }

    companion object {
        fun fromJson(obj: JSONObject) = ServerEndpoint(
            host           = obj.getString("host"),
            port           = obj.getInt("port"),
            protocol       = Protocol.fromTag(obj.optString("protocol", "sazeh_v1")),
            weight         = obj.optInt("weight", 1),
            obfuscationKey = obj.optString("obfuscation_key", ""),
        )
    }
}

// ─── VPN Profile ──────────────────────────────────────────────────────────────

data class VpnProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val endpoints: List<ServerEndpoint>,
    val dns: List<String> = listOf("1.1.1.1", "8.8.8.8"),
    val mtu: Int = 1500,
) {
    fun toJson() = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("endpoints", JSONArray(endpoints.map { it.toJson() }))
        put("dns", JSONArray(dns))
        put("mtu", mtu)
    }

    /** Export as base64-encoded .svpn string (safe to share) */
    fun toSvpn(): String =
        Base64.encodeToString(toJson().toString().toByteArray(Charsets.UTF_8), Base64.DEFAULT)

    companion object {
        fun fromJson(obj: JSONObject): VpnProfile {
            val eps = obj.getJSONArray("endpoints")
            val dnsArr = obj.optJSONArray("dns")
            return VpnProfile(
                id        = obj.optString("id", UUID.randomUUID().toString()),
                name      = obj.getString("name"),
                endpoints = (0 until eps.length()).map { ServerEndpoint.fromJson(eps.getJSONObject(it)) },
                dns       = if (dnsArr != null) (0 until dnsArr.length()).map { dnsArr.getString(it) }
                            else listOf("1.1.1.1", "8.8.8.8"),
                mtu       = obj.optInt("mtu", 1500),
            )
        }

        fun fromJsonString(json: String) = fromJson(JSONObject(json))

        fun fromSvpn(data: String): VpnProfile {
            val bytes = Base64.decode(data.trim(), Base64.DEFAULT)
            return fromJsonString(String(bytes, Charsets.UTF_8))
        }
    }
}

// ─── Config manager ───────────────────────────────────────────────────────────

class ConfigManager(context: Context) {

    private val file = File(context.filesDir, "profiles.json")
    var profiles: MutableList<VpnProfile> = mutableListOf()
        private set
    var activeProfileId: String? = null

    val activeProfile: VpnProfile?
        get() = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.firstOrNull()

    init { load() }

    fun importFromJsonString(json: String): VpnProfile {
        val p = VpnProfile.fromJsonString(json)
        profiles.removeAll { it.id == p.id }
        profiles.add(p)
        save()
        return p
    }

    fun importFromSvpnBytes(bytes: ByteArray): VpnProfile {
        val decoded = Base64.decode(bytes, Base64.DEFAULT)
        return importFromJsonString(String(decoded, Charsets.UTF_8))
    }

    fun importFromBytes(bytes: ByteArray, isSvpn: Boolean): VpnProfile =
        if (isSvpn) importFromSvpnBytes(bytes)
        else importFromJsonString(String(bytes, Charsets.UTF_8))

    fun removeProfile(id: String) {
        profiles.removeAll { it.id == id }
        if (activeProfileId == id) activeProfileId = null
        save()
    }

    private fun save() {
        val obj = JSONObject().apply {
            put("profiles", JSONArray(profiles.map { it.toJson() }))
            put("active_id", activeProfileId ?: "")
        }
        file.writeText(obj.toString(2))
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val obj = JSONObject(file.readText())
            val arr = obj.getJSONArray("profiles")
            profiles = (0 until arr.length())
                .map { VpnProfile.fromJson(arr.getJSONObject(it)) }
                .toMutableList()
            activeProfileId = obj.optString("active_id").ifEmpty { null }
        }
    }
}
