package com.kongeskog.car

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * What happened while waiting by the car, newest last. Shown on the Bluetooth page when the status bar is
 * on, and written to `approach.log` in the app's own folder, where `adb pull` can fetch it:
 * the exchange with the car is not documented, and this is how it gets learned.
 */
object Approach {
    val recent = mutableStateListOf<String>()
    private val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private const val KEPT = 40
    private const val LARGEST = 512 * 1024L

    fun note(context: Context, text: String) {
        val line = "${LocalDateTime.now().format(clock)} $text"
        Log.i("Car", "approach: $text")
        recent.add(line)
        while (recent.size > KEPT) recent.removeAt(0)
        runCatching {
            val file = File(context.getExternalFilesDir(null), "approach.log")
            if (file.length() > LARGEST) file.delete()
            file.appendText(line + "\n")
        }
    }
}

/**
 * Keeps the app alive and listening for the car while "Unlock on approach" is on.
 *
 * MuditaOS runs MediaTek DuraSpeed, which stops any app it has not whitelisted five minutes after the
 * screen goes off unless the app holds a foreground service. So this runs for as long as the setting is
 * on, not only near the car. Its notification is silent and of low importance, which MuditaOS keeps out
 * of the status bar.
 */
@SuppressLint("MissingPermission") // only started once Bluetooth.granted, and checked again before each scan
class PhoneKeyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching: kotlinx.coroutines.Job? = null
    @Volatile private var attending = false
    @Volatile private var boostUntil = 0L
    @Volatile private var scanningBalanced = false
    @Volatile private var inPause = false
    private var lastScanStart = 0L
    private var wakeWait: (() -> Unit)? = null
    private lateinit var wake: PowerManager.WakeLock

    private fun boostScan() {
        val now = android.os.SystemClock.elapsedRealtime()
        boostUntil = now + BOOST_MS
        if (attending || !canListen()) return
        // Switch out of LOW_POWER or backoff pause into a faster scan without hitting Android's 5-in-30s limit.
        if (inPause || (!scanningBalanced && now - lastScanStart > SCAN_RESTART_MIN_MS)) {
            stayAwake(5_000)
            wakeWait?.invoke()
        }
    }

    private fun stayAwake(ms: Long) {
        if (::wake.isInitialized) runCatching { wake.acquire(ms) }
    }

    private fun letSleep() {
        if (::wake.isInitialized && wake.isHeld) runCatching { wake.release() }
    }

    private fun refreshIntent(): PendingIntent = PendingIntent.getBroadcast(
        this, 0, Intent(ACTION_REFRESH).setPackage(packageName),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * Wakes the service after [delayMs] of real elapsed time (not CPU uptime). Coroutine delays pause while
     * the phone sleeps, which previously let Android's 30-minute BLE scan timer downgrade the scan to
     * opportunistic mode before it was refreshed.
     */
    private fun scheduleRefresh(delayMs: Long) {
        val at = android.os.SystemClock.elapsedRealtime() + delayMs
        getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, refreshIntent())
    }

    private fun cancelRefresh() {
        getSystemService(AlarmManager::class.java).cancel(refreshIntent())
    }

    /**
     * Bluetooth going off, as with the Offline+ switch, silently ends any listening under way, and nothing
     * says so. So when it comes back on, the wait for the car is started afresh. Location turning back on
     * and the real-time scan refresh alarm also wake the wait loop here.
     */
    private val systemEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    if (state == BluetoothAdapter.STATE_ON) {
                        Approach.note(context, "Bluetooth is back on")
                        stayAwake(5_000)
                        startWatching()
                    } else if (state == BluetoothAdapter.STATE_OFF) {
                        Approach.note(context, "Bluetooth went off")
                    }
                }
                LocationManager.MODE_CHANGED_ACTION -> {
                    if (canListen() && !attending) {
                        Approach.note(context, "Location is back on")
                        stayAwake(5_000)
                        wakeWait?.invoke()
                    }
                }
                ACTION_REFRESH -> {
                    stayAwake(5_000)
                    wakeWait?.invoke()
                }
                Intent.ACTION_SCREEN_ON -> boostScan()
                Intent.ACTION_USER_PRESENT -> {
                    movedAt = android.os.SystemClock.elapsedRealtime()
                    boostScan()
                }
            }
        }
    }

    /**
     * When the phone was last picked up and carried, by the phone's own clock. The sensor is a low-power one
     * in the sensor chip that fires once when walking or riding begins and has to be set again each time.
     */
    private var movedAt = android.os.SystemClock.elapsedRealtime()
    private val motion = object : android.hardware.TriggerEventListener() {
        override fun onTrigger(event: android.hardware.TriggerEvent?) {
            movedAt = android.os.SystemClock.elapsedRealtime()
            watchMotion()
            boostScan()
        }
    }

    private fun watchMotion() {
        val sensors = getSystemService(android.hardware.SensorManager::class.java)
        val sensor = sensors?.getDefaultSensor(android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION)
        // A phone with no such sensor can never be called still.
        hasMotion = sensor != null && sensors.requestTriggerSensor(motion, sensor)
    }

    private var hasMotion = false

    /** True when the phone has lain where it is for a while. */
    private fun still() = hasMotion && android.os.SystemClock.elapsedRealtime() - movedAt > STILL_MS

    private fun startWatching() {
        watching?.cancel()
        watching = scope.launch { watch() }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        Store.init(this)
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "car:phone_key")
            .apply { setReferenceCounted(false) }
        show()
        watchMotion()
        registerReceiver(
            systemEvents,
            IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(LocationManager.MODE_CHANGED_ACTION)
                addAction(ACTION_REFRESH)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
        )
        startWatching()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!wanted(this)) {
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        show()
        if (!attending) {
            stayAwake(5_000)
            wakeWait?.invoke()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        cancelRefresh()
        runCatching { unregisterReceiver(systemEvents) }
        runCatching {
            val sensors = getSystemService(android.hardware.SensorManager::class.java)
            sensors.cancelTriggerSensor(motion, sensors.getDefaultSensor(android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION))
        }
        scope.cancel()
        letSleep()
        super.onDestroy()
    }

    private fun show() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Phone key", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                setShowBadge(false)
            },
        )
        startForeground(
            NOTICE,
            Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_car).setContentTitle("Car")
                .setContentText("Phone key active").setOngoing(true).setShowWhen(false).build(),
        )
    }

    private var scanFailed = false

    /** Pauses in real elapsed time so deep sleep cannot stretch a retry or post-disconnect wait into hours. */
    private suspend fun pause(ms: Long) {
        if (ms <= 5_000) {
            stayAwake(ms + 2_000)
            delay(ms)
            return
        }
        inPause = true
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                wakeWait = { if (cont.isActive) cont.resume(Unit) }
                cont.invokeOnCancellation {
                    wakeWait = null
                    cancelRefresh()
                }
                scheduleRefresh(ms)
                letSleep()
            }
        } finally {
            inPause = false
            wakeWait = null
            cancelRefresh()
        }
    }

    /** Waits for the car, stays with it while it is near, and starts over when it has gone. */
    private suspend fun watch() {
        Approach.note(this, "waiting for the car")
        var failedConnects = 0
        while (currentCoroutineContext().isActive) {
            val vin = Store.vin
            if (!wanted(this) || vin.isBlank()) {
                pause(60_000)
                continue
            }
            scanFailed = false
            val car = hear(vin)
            if (car == null) {
                failedConnects = 0
                pause(if (!scanFailed && canListen()) 1_000 else 60_000)
                continue
            }
            var connected = false
            attending = true
            try {
                Bluetooth.attend(
                    this, vin, car, { Store.approachMoved && still() },
                    onConnected = {
                        connected = true
                        letSleep()
                        Repo.bleConnected(vin)
                    },
                    onStatus = { Repo.heard(vin, it) },
                ) { Approach.note(this, it) }
            } finally {
                attending = false
            }
            val waitMs = if (connected) {
                failedConnects = 0
                2_000L
            } else {
                failedConnects++
                when (failedConnects) {
                    1 -> 2_000L
                    2 -> 5_000L
                    else -> 10_000L
                }
            }
            // Straight back to listening: short pauses stay awake, longer edge-of-range backoff sleeps on an alarm.
            pause(waitMs)
            Approach.note(this, "waiting for the car")
        }
    }

    /**
     * Listens for the car's announcement and returns the car when it is heard. Null when a long listen ends
     * without it, or the phone cannot listen just now. The filter is what lets Android go on listening with the
     * screen off; low power is enough, as the car announces itself several times a second.
     */
    private fun canListen() =
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true &&
            getSystemService(LocationManager::class.java)?.isLocationEnabled != false

    private suspend fun hear(vin: String): android.bluetooth.BluetoothDevice? {
        if (!canListen()) return null
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return null
        val name = bleName(vin)
        var listener: ScanCallback? = null
        return try {
            suspendCancellableCoroutine<android.bluetooth.BluetoothDevice?> { found ->
                val callback = object : ScanCallback() {
                    override fun onScanResult(type: Int, result: ScanResult) {
                        if (!result.isConnectable) return
                        if (found.isActive) {
                            // Keep the CPU awake from scan delivery through GATT connect and initial status.
                            stayAwake(30_000)
                            runCatching { scanner.stopScan(this) }
                            found.resume(result.device)
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        scanFailed = true
                        Approach.note(this@PhoneKeyService, "Bluetooth scan failed ($errorCode)")
                        if (found.isActive) found.resume(null)
                    }
                }
                listener = callback
                wakeWait = { if (found.isActive) found.resume(null) }
                found.invokeOnCancellation {
                    wakeWait = null
                    cancelRefresh()
                    runCatching { scanner.stopScan(callback) }
                }
                val now = android.os.SystemClock.elapsedRealtime()
                val boostLeft = boostUntil - now
                val balanced = boostLeft > 2_000L
                scanningBalanced = balanced
                lastScanStart = now
                // Refresh on real elapsed time, before Android's 30-minute opportunistic downgrade,
                // or drop back to LOW_POWER once a motion/screen-on boost ends.
                scheduleRefresh(if (balanced) boostLeft.coerceAtMost(BOOST_MS) else LISTEN_MS)
                try {
                    scanner.startScan(
                        listOf(ScanFilter.Builder().setDeviceName(name).build()),
                        ScanSettings.Builder()
                            .setScanMode(if (balanced) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER)
                            .build(),
                        callback,
                    )
                    letSleep()
                } catch (e: Exception) {
                    scanFailed = true
                    Approach.note(this@PhoneKeyService, "Bluetooth scan error: ${e.message ?: e.javaClass.simpleName}")
                    if (found.isActive) found.resume(null)
                }
            }
        } finally {
            scanningBalanced = false
            wakeWait = null
            cancelRefresh()
            listener?.let { runCatching { scanner.stopScan(it) } }
        }
    }

    companion object {
        private const val CHANNEL = "phone_key"
        private const val NOTICE = 2
        private const val ACTION_REFRESH = "com.kongeskog.car.REFRESH_SCAN"

        /**
         * A scan is restarted this often in real time; Android downgrades scans older than 30 minutes to
         * opportunistic, and inexact alarms can batch up to +75% (15m + 11m15s = 26m15s < 30m).
         */
        private const val LISTEN_MS = 15 * 60_000L

        /** How long after motion or screen-on to scan in BALANCED mode before dropping back to LOW_POWER. */
        private const val BOOST_MS = 60_000L

        /** Minimum spacing between scan restarts when boosting out of LOW_POWER, well under Android's 5-in-30s limit. */
        private const val SCAN_RESTART_MIN_MS = 10_000L

        /** How long after being carried the phone still counts as on the move. */
        private const val STILL_MS = 5 * 60_000L

        @Volatile private var running = false

        fun wanted(context: Context) = Store.approach && Store.bluetoothAdded && Bluetooth.granted(context)

        /**
         * Whether the service can hear the car however it was started. Android counts finding a Bluetooth
         * device as using location, and a service started at boot, with no screen open, only may with this.
         */
        fun always(context: Context) =
            context.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

        /**
         * Starts the service when the setting, the key and the permission are all there, and stops it otherwise.
         * It is started again even when running: a start from an open screen is what lets a service that
         * came up at boot hear the car, when the phone has not been told to allow that all the time.
         */
        fun sync(context: Context) {
            if (wanted(context)) {
                try {
                    context.startForegroundService(Intent(context, PhoneKeyService::class.java))
                } catch (e: Exception) {
                    // Android 12 may refuse while the app is in the background; the next time it opens will do.
                    Log.i("Car", "phone key service not started: $e")
                }
            } else if (running) {
                runCatching { context.stopService(Intent(context, PhoneKeyService::class.java)) }
            }
        }
    }
}

/** Starts the phone key again after the phone has been restarted or the app has been updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Store.init(context)
        PhoneKeyService.sync(context)
    }
}
