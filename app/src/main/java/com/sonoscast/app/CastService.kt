package com.sonoscast.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.VolumeProvider
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class CastService : Service() {
    companion object {
        private const val TAG = "SonosCast"
        const val ACTION_START = "com.sonoscast.app.START"
        const val ACTION_STOP = "com.sonoscast.app.STOP"
        private const val CHANNEL = "cast"
        private const val NOTIF_ID = 1
        private const val SYSTEM_STOP_MSG = "Transmisión detenida por el sistema — toca para reanudar"

        fun startIntent(ctx: Context, code: Int, data: Intent, devices: List<SonosDevice>, mode: UriMode) =
            Intent(ctx, CastService::class.java).apply {
                action = ACTION_START
                putExtra("code", code)
                putExtra("data", data)
                putExtra("names", devices.map { it.name }.toTypedArray())
                putExtra("models", devices.map { it.model }.toTypedArray())
                putExtra("uuids", devices.map { it.uuid }.toTypedArray())
                putExtra("ips", devices.map { it.ip }.toTypedArray())
                putExtra("mode", mode.name)
            }

        fun stopIntent(ctx: Context) = Intent(ctx, CastService::class.java).apply { action = ACTION_STOP }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: AudioStreamServer? = null
    private var record: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var session: MediaSession? = null
    private var provider: VolumeProvider? = null
    private var devices: List<SonosDevice> = emptyList()
    private val volumes = ConcurrentHashMap<String, Int>()
    private var savedVolume = -1
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiLockLL: WifiManager.WifiLock? = null
    @Volatile private var active = false
    @Volatile private var capturing = false

    private val projCb = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.d(TAG, "projection stopped")
            if (active) {
                stopAll(SYSTEM_STOP_MSG)
                postResumeNotification()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!active) begin(intent!!) else Log.d(TAG, "already running")
            ACTION_STOP -> if (active) stopAll("Detenido") else stopSelf()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun begin(i: Intent) {
        val names = i.getStringArrayExtra("names") ?: emptyArray()
        val models = i.getStringArrayExtra("models") ?: emptyArray()
        val uuids = i.getStringArrayExtra("uuids") ?: emptyArray()
        val ips = i.getStringArrayExtra("ips") ?: emptyArray()
        devices = names.indices.map { SonosDevice(names[it], models[it], uuids[it], ips[it]) }
        if (devices.isEmpty()) { stopSelf(); return }
        val mode = try { UriMode.valueOf(i.getStringExtra("mode") ?: "") } catch (_: Exception) { UriMode.HTTP_WAV }

        // Android 14: must be foreground (mediaProjection type) before getMediaProjection()
        createChannel()
        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        active = true
        CastState.running.value = true
        CastState.status.value = "Iniciando..."
        acquireLocks()

        try {
            val data = i.getParcelableExtra<Intent>("data") ?: throw IllegalStateException("sin datos de captura")
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(i.getIntExtra("code", 0), data)
                ?: throw IllegalStateException("no se pudo obtener MediaProjection")
            proj.registerCallback(projCb, Handler(Looper.getMainLooper()))
            projection = proj

            val ip = phoneIp() ?: throw IllegalStateException("sin IP de Wi-Fi")
            CastState.phoneIp.value = ip
            val srv = AudioStreamServer()
            srv.start()
            server = srv
            startCapture(proj, srv)
            createSession()
            if (Prefs.mutePhone(this)) {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                } catch (e: Exception) {
                    Log.d(TAG, "mute failed: $e")
                }
            }
            requestTileRefresh()

            val url = mode.url(ip)
            val devs = devices
            scope.launch {
                CastState.status.value = "Conectando con las bocinas..."
                val r = SonosController.startCast(devs, url)
                if (!r.ok) {
                    Log.d(TAG, "startCast failed: ${r.body}")
                    stopAll("Error al iniciar en Sonos: ${r.body.take(120)}")
                    return@launch
                }
                val okMsg = "Transmitiendo a " + devs.joinToString { it.name }
                CastState.status.value = okMsg
                launch { watchdog(devs[0], url, okMsg) }
                setupVolume(devs)
            }
            scope.launch {
                while (isActive && active) {
                    CastState.clients.value = server?.clientCount ?: 0
                    delay(1000)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "begin failed: $e")
            stopAll("Error: ${e.message}")
        }
    }

    private fun startCapture(proj: MediaProjection, srv: AudioStreamServer) {
        val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(44100)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val min = AudioRecord.getMinBufferSize(44100, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(min * 2, 8192))
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
        record = rec
        rec.startRecording()
        capturing = true
        thread(name = "capture", isDaemon = true) {
            val buf = ByteArray(4096)
            while (capturing) {
                val n = try { rec.read(buf, 0, buf.size) } catch (e: Exception) { -1 }
                if (n > 0) srv.write(buf, n) else if (n < 0) break
            }
            Log.d(TAG, "capture loop ended")
        }
    }

    private fun phoneIp(): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return null
        return cm.getLinkProperties(net)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address }?.hostAddress
    }

    private fun createSession() {
        try {
            val vp = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, 30) {
                override fun onSetVolumeTo(volume: Int) = applyVolume { _, _ -> volume }
                override fun onAdjustVolume(direction: Int) = applyVolume { _, old -> old + direction * 3 }
            }
            provider = vp
            val ms = MediaSession(this, "SonosCast")
            ms.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0, 1f).build())
            ms.setPlaybackToRemote(vp)
            ms.isActive = true
            session = ms
        } catch (e: Exception) {
            Log.d(TAG, "media session failed: $e")
        }
    }

    private fun setupVolume(devs: List<SonosDevice>) {
        for (d in devs) SonosController.getVolume(d.ip)?.let { volumes[d.uuid] = it }
        volumes[devs[0].uuid]?.let { v -> Handler(Looper.getMainLooper()).post { provider?.currentVolume = v } }
    }

    private fun postResumeNotification() {
        try {
            val pi = PendingIntent.getActivity(
                this, 2, Intent(this, StartCastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_cast)
                .setContentTitle("Sonos Cast")
                .setContentText(SYSTEM_STOP_MSG)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(2, n)
        } catch (e: Exception) {
            Log.d(TAG, "resume notif: $e")
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SonosCast:cast").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.d(TAG, "wakelock: $e")
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            // LOW_LATENCY only applies while the screen is on; HIGH_PERF keeps Wi-Fi out of
            // power-save while locked. Hold both.
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SonosCast:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            wifiLockLL = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SonosCast:wifiLL").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.d(TAG, "wifilock: $e")
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLockLL?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
        wifiLockLL = null
    }

    private suspend fun watchdog(coord: SonosDevice, url: String, name: String) {
        delay(8000)
        val backoffs = longArrayOf(4000, 8000, 15000)
        var zero = 0
        var attempts = 0
        var lastAttempt = 0L
        while (active) {
            if ((server?.clientCount ?: 0) > 0) {
                if (attempts > 0) CastState.status.value = name
                zero = 0
                attempts = 0
            } else {
                val st = SonosController.getTransportState(coord.ip)
                zero++
                Log.d(TAG, "watchdog: no clients (#$zero), transport=$st")
                val wait = backoffs[minOf(attempts, backoffs.size - 1)]
                if (zero >= 2 && System.currentTimeMillis() - lastAttempt >= wait) {
                    Log.d(TAG, "watchdog: reconnecting Sonos (attempt ${attempts + 1})")
                    CastState.status.value = "Reconectando…"
                    lastAttempt = System.currentTimeMillis()
                    attempts++
                    val r = SonosController.restartStream(coord.ip, url)
                    if (!r.ok) Log.d(TAG, "restart failed: ${r.body}")
                }
            }
            delay(2000)
        }
    }

    private fun requestTileRefresh() {
        try {
            TileService.requestListeningState(this, ComponentName(this, CastTileService::class.java))
        } catch (e: Exception) {
            Log.d(TAG, "tile refresh: $e")
        }
    }

    private fun applyVolume(calc: (SonosDevice, Int) -> Int) {
        val devs = devices
        scope.launch {
            var first: Int? = null
            for (d in devs) {
                val old = volumes[d.uuid] ?: SonosController.getVolume(d.ip) ?: 30
                val nv = calc(d, old).coerceIn(0, 100)
                if (SonosController.setVolume(d.ip, nv).ok) volumes[d.uuid] = nv
                if (first == null) first = nv
            }
            first?.let { v -> provider?.currentVolume = v }
        }
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Transmisión", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(): Notification {
        val stopPi = PendingIntent.getService(this, 0, stopIntent(this), PendingIntent.FLAG_IMMUTABLE)
        val openPi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val action = Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_cast), "Detener", stopPi).build()
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Sonos Cast")
            .setContentText("Transmitiendo a " + devices.joinToString { it.name })
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(action)
            .build()
    }

    @Synchronized
    private fun stopAll(finalStatus: String) {
        if (!active) return
        active = false
        capturing = false
        val devs = devices
        try { projection?.unregisterCallback(projCb) } catch (_: Exception) {}
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
        try { server?.stop() } catch (_: Exception) {}
        server = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { session?.isActive = false; session?.release() } catch (_: Exception) {}
        session = null
        provider = null
        releaseLocks()
        if (savedVolume >= 0) {
            try {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
            } catch (e: Exception) {
                Log.d(TAG, "restore volume failed: $e")
            }
            savedVolume = -1
        }
        CastState.running.value = false
        requestTileRefresh()
        CastState.clients.value = 0
        CastState.phoneIp.value = null
        CastState.status.value = finalStatus
        scope.launch {
            withTimeoutOrNull(5000) {
                try { SonosController.stopCast(devs) } catch (e: Exception) { Log.d(TAG, "stopCast: $e") }
            }
            withContext(Dispatchers.Main) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        if (active) stopAll("Detenido")
        super.onDestroy()
        // scope cancelled after the stop task finishes its work is not guaranteed; cancel lazily
        scope.launch { delay(6000); scope.cancel() }
    }
}
