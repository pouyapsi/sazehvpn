package com.sazeh.vpn

import android.app.*
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.*
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer

private const val TAG        = "SazehVpnService"
private const val CHANNEL_ID = "sazeh_vpn"
private const val NOTIF_ID   = 1001

class SazehVpnService : VpnService() {

    companion object {
        const val ACTION_START      = "com.sazeh.vpn.START"
        const val ACTION_STOP       = "com.sazeh.vpn.STOP"
        const val EXTRA_PROFILE_ID  = "profile_id"

        @Volatile var isRunning      = false
        @Volatile var activeProtocol = ""
        @Volatile var latencyMs      = -1L
        @Volatile var bytesUp        = 0L
        @Volatile var bytesDown      = 0L

        var onStatusUpdate: ((Status) -> Unit)? = null

        data class Status(
            val state: String,       // CONNECTED | DISCONNECTED | CONNECTING
            val protocol: String,
            val latencyMs: Long,
            val bytesUp: Long,
            val bytesDown: Long,
            val errorMsg: String = "",
        )
    }

    private var tunFd: ParcelFileDescriptor? = null
    private var engine: MultiProtocolEngine? = null
    private val svcScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var cfg: ConfigManager

    override fun onCreate() {
        super.onCreate()
        cfg = ConfigManager(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_START -> {
                startFg("Connecting…")
                val pid = intent.getStringExtra(EXTRA_PROFILE_ID)
                svcScope.launch { startVpn(pid) }
                START_STICKY
            }
            ACTION_STOP -> { stopVpn(); START_NOT_STICKY }
            else        -> START_NOT_STICKY
        }
    }

    override fun onRevoke() = stopVpn()
    override fun onDestroy() { stopVpn(); svcScope.cancel(); super.onDestroy() }

    // ── VPN start / stop ──────────────────────────────────────────────────────

    private suspend fun startVpn(profileId: String?) {
        val profile = if (profileId != null) cfg.profiles.firstOrNull { it.id == profileId }
                      else cfg.activeProfile
        if (profile == null) { updateNotif("No profile"); stopSelf(); return }

        push(Status("CONNECTING", "", -1, 0, 0))

        // Create engine first, then set listener to avoid forward reference
        val eng = MultiProtocolEngine(profile)
        engine = eng
        eng.setStatusListener { msg ->
            activeProtocol = engine?.activeProto?.displayName ?: ""
            latencyMs      = engine?.latencyMs ?: -1L
            updateNotif(msg)
            push(Status("CONNECTING", activeProtocol, latencyMs, bytesUp, bytesDown))
        }

        if (!eng.connect()) {
            val err = "Could not connect to any server endpoint.\nCheck that the server is running and the config is correct."
            push(Status("DISCONNECTED", "", -1, 0, 0, err))
            updateNotif("Connection failed"); stopSelf(); return
        }

        // Build TUN interface
        val tun = Builder()
            .setSession("SazehVPN")
            .addAddress("10.89.0.1", 24)
            .addRoute("0.0.0.0", 0)
            .apply {
                profile.dns.forEach { dns ->
                    runCatching { addDnsServer(InetAddress.getByName(dns)) }
                }
            }
            .setMtu(profile.mtu)
            .establish()

        if (tun == null) {
            val err = "Failed to establish VPN tunnel (TUN interface error).\nTry restarting the app."
            push(Status("DISCONNECTED", "", -1, 0, 0, err))
            updateNotif("TUN interface failed"); eng.disconnect(); stopSelf(); return
        }

        tunFd = tun; isRunning = true
        activeProtocol = eng.activeProto?.displayName ?: ""
        push(Status("CONNECTED", activeProtocol, latencyMs, bytesUp, bytesDown))
        updateNotif("Connected · ${activeProtocol}")

        val tunIn  = FileInputStream(tun.fileDescriptor)
        val tunOut = FileOutputStream(tun.fileDescriptor)
        val buf    = ByteBuffer.allocate(32_768)

        // Device → Server
        svcScope.launch {
            while (isActive && isRunning) {
                buf.clear()
                val n = tunIn.channel.read(buf)
                if (n <= 0) { delay(5); continue }
                runCatching { eng.send(buf.array().copyOf(n)) }
                bytesUp += n
            }
        }

        // Server → Device
        svcScope.launch {
            while (isActive && isRunning) {
                runCatching {
                    val data = eng.recv()
                    if (data.isNotEmpty()) { tunOut.write(data); bytesDown += data.size }
                }.onFailure { delay(50) }
                push(Status("CONNECTED", activeProtocol, eng.latencyMs, bytesUp, bytesDown))
            }
        }
    }

    private fun stopVpn() {
        isRunning = false
        svcScope.coroutineContext.cancelChildren()
        engine?.disconnect(); engine = null
        runCatching { tunFd?.close() }; tunFd = null
        activeProtocol = ""; latencyMs = -1L
        push(Status("DISCONNECTED", "", -1, bytesUp, bytesDown))
        bytesUp = 0; bytesDown = 0
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    private fun push(s: Status) { onStatusUpdate?.invoke(s) }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun startFg(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "SazehVPN", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        startForeground(NOTIF_ID, buildNotif(text))
    }

    private fun updateNotif(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif(text))
    }

    private fun buildNotif(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, SazehVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SazehVPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .addAction(Notification.Action.Builder(null, "Disconnect", stopIntent).build())
            .build()
    }
}
