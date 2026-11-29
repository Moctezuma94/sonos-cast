package com.sonoscast.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var devices = mutableListOf<SonosDevice>()
    private val selected = mutableSetOf<String>()

    private lateinit var list: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var btnCast: MaterialButton
    private lateinit var btnSearch: MaterialButton
    private lateinit var editIp: EditText
    private lateinit var modeGroup: RadioGroup

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projLauncher.launch(mpm.createScreenCaptureIntent())
        } else {
            toast("Se necesita el permiso de audio")
        }
    }

    private val projLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val chosen = devices.filter { it.uuid in selected }
            val mode = if (modeGroup.checkedRadioButtonId == R.id.mode2) UriMode.RADIO_WAV else UriMode.HTTP_WAV
            ContextCompat.startForegroundService(this, CastService.startIntent(this, r.resultCode, data, chosen, mode))
        } else {
            toast("Captura cancelada")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        list = findViewById(R.id.deviceList)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        btnCast = findViewById(R.id.btnCast)
        btnSearch = findViewById(R.id.btnSearch)
        editIp = findViewById(R.id.editIp)
        modeGroup = findViewById(R.id.modeGroup)

        loadPrefs()
        if (Prefs.loadMode(this) == UriMode.RADIO_WAV) modeGroup.check(R.id.mode2)
        modeGroup.setOnCheckedChangeListener { _, id ->
            Prefs.saveMode(this, if (id == R.id.mode2) UriMode.RADIO_WAV else UriMode.HTTP_WAV)
        }
        val mute = findViewById<CheckBox>(R.id.checkMute)
        mute.isChecked = Prefs.mutePhone(this)
        mute.setOnCheckedChangeListener { _, on -> Prefs.saveMutePhone(this, on) }
        renderList()

        // silent background refresh; merges with saved/manual devices
        ui.launch {
            val found = try { SonosDiscovery.discover(this@MainActivity) } catch (_: Exception) { emptyList() }
            if (found.isNotEmpty()) mergeDevices(found)
        }

        btnSearch.setOnClickListener { search() }
        findViewById<MaterialButton>(R.id.btnAddIp).setOnClickListener { addByIp() }
        btnCast.setOnClickListener { onCastClicked() }

        ui.launch {
            combine(CastState.status, CastState.running, CastState.phoneIp, CastState.clients) { s, r, ip, c ->
                btnCast.text = if (r) "Detener" else "Transmitir"
                buildString {
                    append(s)
                    if (r && ip != null) append("\nIP del teléfono: $ip  |  Clientes: $c")
                }
            }.collect { status.text = it }
        }
    }

    override fun onResume() {
        super.onResume()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val btn = findViewById<MaterialButton>(R.id.btnBattery)
        btn.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE
        btn.setOnClickListener {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                toast("No disponible en este dispositivo")
            }
        }
    }

    override fun onDestroy() {
        ui.cancel()
        super.onDestroy()
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun loadPrefs() {
        devices = Prefs.loadDevices(this)
        selected.addAll(Prefs.loadSelected(this))
    }

    private fun saveDevices() = Prefs.saveDevices(this, devices)

    private fun saveSelected() = Prefs.saveSelected(this, selected)

    private fun mergeDevices(found: List<SonosDevice>) {
        for (d in found) {
            val idx = devices.indexOfFirst { it.uuid == d.uuid }
            if (idx >= 0) devices[idx] = d else devices.add(d)
        }
        devices.sortBy { it.name.lowercase() }
        saveDevices()
        renderList()
    }

    private fun renderList() {
        list.removeAllViews()
        for (d in devices) {
            val row = layoutInflater.inflate(R.layout.row_device, list, false)
            val check = row.findViewById<CheckBox>(R.id.check)
            val seek = row.findViewById<SeekBar>(R.id.volume)
            check.text = "${d.name} (${d.model})"
            check.isChecked = d.uuid in selected
            check.setOnCheckedChangeListener { _, on ->
                if (on) selected.add(d.uuid) else selected.remove(d.uuid)
                saveSelected()
            }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {
                    val v = s?.progress ?: return
                    ui.launch { withContext(Dispatchers.IO) { SonosController.setVolume(d.ip, v) } }
                }
            })
            list.addView(row)
            ui.launch {
                val v = withContext(Dispatchers.IO) { SonosController.getVolume(d.ip) }
                if (v != null) {
                    seek.progress = v
                    seek.isEnabled = true
                }
            }
        }
    }

    private fun search() {
        progress.visibility = View.VISIBLE
        btnSearch.isEnabled = false
        ui.launch {
            val found = try { SonosDiscovery.discover(this@MainActivity) } catch (_: Exception) { emptyList() }
            progress.visibility = View.INVISIBLE
            btnSearch.isEnabled = true
            if (found.isEmpty()) {
                toast("No se encontraron bocinas. Prueba agregar por IP.")
            } else {
                mergeDevices(found)
            }
        }
    }

    private fun addByIp() {
        val ip = editIp.text.toString().trim()
        if (ip.isEmpty()) return
        progress.visibility = View.VISIBLE
        ui.launch {
            val d = try { SonosDiscovery.fetchByIp(ip) } catch (_: Exception) { null }
            progress.visibility = View.INVISIBLE
            if (d == null) {
                toast("No se pudo conectar con $ip")
            } else {
                val idx = devices.indexOfFirst { it.uuid == d.uuid }
                if (idx >= 0) devices[idx] = d else devices.add(d)
                devices.sortBy { it.name.lowercase() }
                saveDevices()
                renderList()
                editIp.setText("")
            }
        }
    }

    private fun onCastClicked() {
        if (CastState.running.value) {
            startService(CastService.stopIntent(this))
            return
        }
        if (devices.none { it.uuid in selected }) {
            toast("Selecciona al menos una bocina")
            return
        }
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        permLauncher.launch(perms.toTypedArray())
    }
}
