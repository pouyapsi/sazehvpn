package com.sazeh.vpn

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.DecimalFormat

class MainActivity : AppCompatActivity() {

    private lateinit var cfg: ConfigManager

    // Views
    private lateinit var tvStatus:    TextView
    private lateinit var tvProtocol:  TextView
    private lateinit var tvPing:      TextView
    private lateinit var tvUp:        TextView
    private lateinit var tvDown:      TextView
    private lateinit var tvServer:    TextView
    private lateinit var btnConnect:  Button
    private lateinit var spinner:     Spinner
    private lateinit var btnImport:   Button
    private lateinit var btnDelete:   Button
    private lateinit var progress:    ProgressBar

    private val fmt = DecimalFormat("#.##")

    // VPN permission
    private val vpnPerm = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { if (it.resultCode == Activity.RESULT_OK) startVpn() else toast("VPN permission denied") }

    // File picker
    private val filePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { importConfig(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        cfg = ConfigManager(this)
        bindViews()
        setupSpinner()
        btnConnect.setOnClickListener { if (SazehVpnService.isRunning) stopVpn() else requestVpn() }
        btnImport.setOnClickListener  { filePicker.launch("*/*") }
        btnDelete.setOnClickListener  { deleteProfile() }
        listenStatus()
        syncUi()

        // Handle .svpn file opened via Files app
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.let { importConfig(it) }
    }

    // ── Views ─────────────────────────────────────────────────────────────────

    private fun bindViews() {
        tvStatus   = findViewById(R.id.tv_status)
        tvProtocol = findViewById(R.id.tv_protocol)
        tvPing     = findViewById(R.id.tv_ping)
        tvUp       = findViewById(R.id.tv_upload)
        tvDown     = findViewById(R.id.tv_download)
        tvServer   = findViewById(R.id.tv_server)
        btnConnect = findViewById(R.id.btn_connect)
        spinner    = findViewById(R.id.spinner_profiles)
        btnImport  = findViewById(R.id.btn_import)
        btnDelete  = findViewById(R.id.btn_delete)
        progress   = findViewById(R.id.progress_bar)
    }

    // ── Profile spinner ───────────────────────────────────────────────────────

    private fun setupSpinner() {
        refreshSpinner()
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                cfg.activeProfileId = cfg.profiles.getOrNull(pos)?.id
                updateServerLabel()
            }
            override fun onNothingSelected(a: AdapterView<*>?) {}
        }
    }

    private fun refreshSpinner() {
        val names = cfg.profiles.map { it.name }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val idx = cfg.profiles.indexOfFirst { it.id == cfg.activeProfileId }
        if (idx >= 0) spinner.setSelection(idx)
        updateServerLabel()
    }

    /** Always shows masked hostnames — never raw IPs */
    private fun updateServerLabel() {
        val p = cfg.activeProfile
        if (p == null) { tvServer.text = "No profile"; return }
        tvServer.text = p.endpoints.joinToString("  ·  ") {
            "${it.maskedHost}:${it.port} [${it.protocol.tag}]"
        }
    }

    // ── Config import ─────────────────────────────────────────────────────────

    private fun importConfig(uri: Uri) {
        runCatching {
            val bytes = contentResolver.openInputStream(uri)?.readBytes()
                ?: error("Cannot read file")
            val name  = uri.lastPathSegment ?: ""
            val profile = cfg.importFromBytes(bytes, isSvpn = name.endsWith(".svpn"))
            cfg.activeProfileId = profile.id
            refreshSpinner()
            toast("Imported: ${profile.name} (${profile.endpoints.size} endpoints)")
        }.onFailure {
            AlertDialog.Builder(this)
                .setTitle("Import Failed")
                .setMessage(it.message)
                .setPositiveButton("OK", null).show()
        }
    }

    private fun deleteProfile() {
        val p = cfg.activeProfile ?: return
        AlertDialog.Builder(this)
            .setTitle("Delete \"${p.name}\"?")
            .setPositiveButton("Delete") { _, _ ->
                cfg.removeProfile(p.id); refreshSpinner()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ── VPN connect / disconnect ──────────────────────────────────────────────

    private fun requestVpn() {
        if (cfg.activeProfile == null) { toast("Import a config first"); return }
        val i = VpnService.prepare(this)
        if (i != null) vpnPerm.launch(i) else startVpn()
    }

    private fun startVpn() {
        setUiState("CONNECTING")
        startService(Intent(this, SazehVpnService::class.java).apply {
            action = SazehVpnService.ACTION_START
            putExtra(SazehVpnService.EXTRA_PROFILE_ID, cfg.activeProfileId)
        })
    }

    private fun stopVpn() {
        startService(Intent(this, SazehVpnService::class.java).apply {
            action = SazehVpnService.ACTION_STOP
        })
    }

    // ── Status listener ───────────────────────────────────────────────────────

    private fun listenStatus() {
        SazehVpnService.onStatusUpdate = { s ->
            runOnUiThread {
                setUiState(s.state)
                tvProtocol.text = s.protocol.ifEmpty { "—" }
                tvPing.text     = if (s.latencyMs >= 0) "${s.latencyMs} ms" else "—"
                tvUp.text       = fmtBytes(s.bytesUp)
                tvDown.text     = fmtBytes(s.bytesDown)
            }
        }
    }

    private fun setUiState(state: String) {
        when (state) {
            "CONNECTED" -> {
                tvStatus.text = "CONNECTED"
                tvStatus.setTextColor(getColor(R.color.accent))
                btnConnect.text = "DISCONNECT"
                btnConnect.backgroundTintList = getColorStateList(R.color.danger)
                progress.visibility = View.GONE
            }
            "CONNECTING" -> {
                tvStatus.text = "CONNECTING…"
                tvStatus.setTextColor(getColor(R.color.warning))
                btnConnect.text = "CANCEL"
                btnConnect.backgroundTintList = getColorStateList(R.color.surface2)
                progress.visibility = View.VISIBLE
            }
            "DISCONNECTED" -> {
                tvStatus.text = "DISCONNECTED"
                tvStatus.setTextColor(getColor(R.color.danger))
                btnConnect.text = "CONNECT"
                btnConnect.backgroundTintList = getColorStateList(R.color.accent)
                progress.visibility = View.GONE
                tvProtocol.text = "—"; tvPing.text = "—"
                tvUp.text = "0 B"; tvDown.text = "0 B"
            }
        }
    }

    private fun syncUi() {
        if (SazehVpnService.isRunning) setUiState("CONNECTED")
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun fmtBytes(b: Long) = when {
        b < 1024        -> "$b B"
        b < 1024 * 1024 -> "${fmt.format(b / 1024.0)} KB"
        else            -> "${fmt.format(b / 1_048_576.0)} MB"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
