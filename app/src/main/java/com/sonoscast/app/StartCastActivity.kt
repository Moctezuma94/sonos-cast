package com.sonoscast.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** Invisible activity: one-tap start/stop of casting using the saved selection. */
class StartCastActivity : AppCompatActivity() {
    private val projLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val sel = Prefs.loadSelected(this)
            val chosen = Prefs.loadDevices(this).filter { it.uuid in sel }
            ContextCompat.startForegroundService(
                this, CastService.startIntent(this, r.resultCode, data, chosen, Prefs.loadMode(this))
            )
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (CastState.running.value) {
            startService(CastService.stopIntent(this))
            finish()
            return
        }
        val sel = Prefs.loadSelected(this)
        val hasSel = Prefs.loadDevices(this).any { it.uuid in sel }
        val permsOk = granted(Manifest.permission.RECORD_AUDIO) &&
            (Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS))
        if (!hasSel || !permsOk) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
