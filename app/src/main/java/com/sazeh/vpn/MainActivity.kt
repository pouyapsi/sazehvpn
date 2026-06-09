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

    private lateinit var tvStatus:   TextView
    private lateinit var tvProtocol: TextView
    private lateinit var tvPing:     TextView
    private lateinit var tvUp:       TextView
    private lateinit var tvDown:     TextView
    private lateinit var tvServer:   TextView
    private lateinit var btnConnect: Button
    private lateinit var spinner:    Spinner
    private lateinit var btnImport:  Button
    private lateinit var btnDelete:  Button
    private lateinit var progress:   ProgressBar

    private val fmt = DecimalFormat("#.##")

    // VPN permission result
    private val vpnPerm = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) startVpn()
        else showError("VPN permission was denied.\nPlease grant permission to use SazehVPN.")
    }

    // File picker result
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

        // Handle .svpn file opened from Files app
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.let { importConfig(it) }
    }

    override fun onResume() {
        super.onResume()
        listenStatus()          // re-attach callback after coming back to foreground
        syncUi()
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

    // ── Spinner ───────────────────────────────────────────────────────────────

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
        val names = if (cfg.profiles.isEmpty()) listOf("No profile — tap Import")
                    else cfg.profiles.map { it.name }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val idx = cfg.profiles.indexOfFirst { it.id == cfg.activeProfileId }
        if (idx >= 0) spinner.setSelection(idx)
        updateServerLabel()
    }

    private fun updateServerLabel() {
        val p = cfg.activeProfile
        if (p == null) {
            tvServer.text = "No config imported yet"
            btnConnect.isEnabled = false
            return
        }
        btnConnect.isEnabled = true
        tvServer.text = p.endpoints.joinToString("  ·  ") {
            "${it.maskedHost}:${it.port} [${it.protocol.tag}]"
        }
    }

    // ── Config import ─────────────────────────────────────────────────────────

    private fun importConfig(uri: Uri) {
        runCatching {
            val bytes = contentResolver.openInputStream(uri)?.readBytes()
                ?: error("Cannot read file")
            val name    = uri.lastPathSegment ?: ""
            val isSvpn  = name.endsWith(".svpn", ignoreCase = true)
            val profile = cfg.importFromBytes(bytes, isSvpn = isSvpn)
            cfg.activeProfileId = profile.id
            refreshSpinner()
            AlertDialog.Builder(this)
                .setTitle("Config Imported")
                .setMessage("Profile \"${profile.name}\" loaded successfully.\n" +
                            "${profile.endpoints.size} endpoint(s) ready.\n\nTap CONNECT to start.")
                .setPositiveButton("OK", null)
                .show()
        }.onFailure {
            showError("Import failed:\n${it.message}\n\nMake sure the file is a valid .svpn or .json config.")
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
        if (cfg.activeProfile == null) {
            showError("No config imported.\n\nTap the IMPORT button to load a .svpn config file.")
            return
        }
        val intent = VpnService.prepare(this)
        if (intent != null) vpnPerm.launch(intent) else startVpn()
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

                // Show error dialog when connection fails
                if (s.state == "DISCONNECTED" && s.errorMsg.isNotEmpty()) {
                    showError("Connection failed:\n\n${s.errorMsg}")
                }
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
                btnConnect.isEnabled = true
            }
            "CONNECTING" -> {
                tvStatus.text = "CONNECTING…"
                tvStatus.setTextColor(getColor(R.color.warning))
                btnConnect.text = "CANCEL"
                btnConnect.backgroundTintList = getColorStateList(R.color.surface2)
                progress.visibility = View.VISIBLE
                btnConnect.isEnabled = true
            }
            "DISCONNECTED" -> {
                tvStatus.text = "DISCONNECTED"
                tvStatus.setTextColor(getColor(R.color.danger))
                btnConnect.text = "CONNECT"
                btnConnect.backgroundTintList = getColorStateList(R.color.accent)
                progress.visibility = View.GONE
                tvProtocol.text = "—"; tvPing.text = "—"
                tvUp.text = "0 B"; tvDown.text = "0 B"
                updateServerLabel()
            }
        }
    }

    private fun syncUi() {
        if (SazehVpnService.isRunning) setUiState("CONNECTED")
        else setUiState("DISCONNECTED")
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun showError(msg: String) {
        AlertDialog.Builder(this)
            .setTitle("SazehVPN")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun fmtBytes(b: Long) = when {
        b < 1024        -> "$b B"
        b < 1024 * 1024 -> "${fmt.format(b / 1024.0)} KB"
        else            -> "${fmt.format(b / 1_048_576.0)} MB"
    }
}
