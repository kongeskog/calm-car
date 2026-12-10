package com.kongeskog.car

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * What happened while waiting by the car(s), newest last. Shown on the Bluetooth page when the status bar is
 * on, and written to `approach.log` in the app's own folder, where `adb pull` can fetch it.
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
 * Keeps the app alive and listening for every vehicle with "Unlock on approach" enabled (simultaneously,
 * including multiple Teslas parked in the same garage).
 *
 * MuditaOS runs MediaTek DuraSpeed, which stops any app it has not whitelisted five minutes after the
 * screen goes off unless the app holds a foreground service. Its notification is silent and of low
 * importance, which MuditaOS keeps out of the status bar.
 */
@SuppressLint("MissingPermission") // only started once Bluetooth.granted, and checked again before each scan
class PhoneKeyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching: Job? = null
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val retryAfter = ConcurrentHashMap<String, Long>()
    private val failedConnects = ConcurrentHashMap<String, Int>()
    private val watchSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var boostUntil = 0L
    @Volatile private var scanningBalanced = false
    @Volatile private var inPause = false
    @Volatile private var watchingVins: Set<String> = emptySet()
    private var lastScanStart = 0L
    private var wakeWait: (() -> Unit)? = null
    private lateinit var wake: PowerManager.WakeLock

    private fun wakeCoordinator() {
        watchSignal.trySend(Unit)
        wakeWait?.invoke()
    }

    private fun boostScan() {
        val now = android.os.SystemClock.elapsedRealtime()
        boostUntil = now + BOOST_MS
        val wanted = Store.approachVins
        if (wanted.all { activeJobs.containsKey(it) } || !canListen()) return
        // Switch out of LOW_POWER or backoff pause into a faster scan without hitting Android's 5-in-30s limit.
        if (inPause || (!scanningBalanced && now - lastScanStart > SCAN_RESTART_MIN_MS)) {
            stayAwake(5_000)
            wakeCoordinator()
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
     * Wakes the service after [delayMs] of real elapsed time (not CPU uptime) so Android's 30-minute BLE
     * scan timer never downgrades the scan to opportunistic mode during deep sleep.
     */
    private fun scheduleRefresh(delayMs: Long) {
        val at = android.os.SystemClock.elapsedRealtime() + delayMs
        getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, refreshIntent())
    }

    private fun cancelRefresh() {
        getSystemService(AlarmManager::class.java).cancel(refreshIntent())
    }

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
                    if (canListen()) {
                        Approach.note(context, "Location is back on")
                        stayAwake(5_000)
                        wakeCoordinator()
                    }
                }
                ACTION_REFRESH -> {
                    stayAwake(5_000)
                    wakeCoordinator()
                }
                Intent.ACTION_SCREEN_ON -> boostScan()
                Intent.ACTION_USER_PRESENT -> {
                    movedAt = android.os.SystemClock.elapsedRealtime()
                    boostScan()
                }
            }
        }
    }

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
        hasMotion = sensor != null && sensors.requestTriggerSensor(motion, sensor)
    }

    private var hasMotion = false

    /** True when the phone has lain where it is for a while. */
    private fun still() = hasMotion && android.os.SystemClock.elapsedRealtime() - movedAt > STILL_MS

    private fun startWatching() {
        watching?.cancel()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        retryAfter.clear()
        failedConnects.clear()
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
        val wantedNow = Store.approachVins
        // Only interrupt the coordinator when the set of approach-enabled cars changed, or while paused
        // (e.g. after a scan error or permission grant). Never tear down a healthy active scan on app resume.
        if (wantedNow != watchingVins || inPause) {
            stayAwake(5_000)
            wakeCoordinator()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        pausedState = false
        watchedVinsState = emptySet()
        activeScanVins = emptySet()
        activeScanStartedAt = 0L
        cancelRefresh()
        runCatching { unregisterReceiver(systemEvents) }
        runCatching {
            val sensors = getSystemService(android.hardware.SensorManager::class.java)
            sensors.cancelTriggerSensor(motion, sensors.getDefaultSensor(android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION))
        }
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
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
        val count = Store.approachVins.size
        val text = if (count > 1) "Phone key active · $count cars" else "Phone key active"
        startForeground(
            NOTICE,
            Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_car).setContentTitle("Car")
                .setContentText(text).setOngoing(true).setShowWhen(false).build(),
        )
    }

    private fun tag(vin: String, text: String): String {
        if (Store.approachVins.size <= 1) return text
        val name = Store.savedCar(vin)?.customName?.takeIf { it.isNotBlank() }
            ?: Store.savedCar(vin)?.fleetName?.takeIf { it.isNotBlank() }
            ?: "…${vin.takeLast(4)}"
        return "[$name] $text"
    }

    private var scanFailed = false

    /** Pauses in real elapsed time so deep sleep cannot stretch a retry or post-disconnect wait into hours. */
    private suspend fun pause(ms: Long) {
        if (ms <= 5_000) {
            stayAwake(ms + 2_000)
            kotlinx.coroutines.withTimeoutOrNull(ms) { watchSignal.receive() }
            return
        }
        inPause = true
        pausedState = true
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
            pausedState = false
            wakeWait = null
            cancelRefresh()
        }
    }

    private fun launchAttend(vin: String, device: BluetoothDevice) {
        if (activeJobs.containsKey(vin)) return
        val job = scope.launch {
            var connected = false
            try {
                Bluetooth.attend(
                    this@PhoneKeyService, vin, device, { Store.approachMoved && still() },
                    onConnected = {
                        connected = true
                        letSleep()
                        Repo.bleConnected(vin)
                    },
                    onStatus = { Repo.heard(vin, it) },
                ) { Approach.note(this@PhoneKeyService, tag(vin, it)) }
            } finally {
                activeJobs.remove(vin)
                val waitMs = if (connected) {
                    failedConnects[vin] = 0
                    2_000L
                } else {
                    val tries = (failedConnects[vin] ?: 0) + 1
                    failedConnects[vin] = tries
                    when (tries) {
                        1 -> 2_000L
                        2 -> 5_000L
                        else -> 10_000L
                    }
                }
                retryAfter[vin] = android.os.SystemClock.elapsedRealtime() + waitMs
                if (vin in Store.approachVins) {
                    Approach.note(this@PhoneKeyService, tag(vin, "waiting for the car"))
                }
                wakeCoordinator()
            }
        }
        activeJobs[vin] = job
    }

    /**
     * Multi-vehicle coordinator: scans with hardware filters for all disconnected approach-enabled VINs,
     * spawns an independent [Bluetooth.attend] coroutine per heard car, and stops scanning completely
     * whenever every enabled vehicle is already connected.
     */
    private suspend fun watch() {
        Approach.note(this, "waiting for the car")
        while (currentCoroutineContext().isActive) {
            while (watchSignal.tryReceive().isSuccess) {}
            val wanted = Store.approachVins
            watchingVins = wanted
            watchedVinsState = wanted
            // Drop any connections for cars whose approach toggle was turned off or whose key was forgotten.
            for (vin in activeJobs.keys.toList()) {
                if (vin !in wanted) {
                    activeJobs.remove(vin)?.cancel()
                    retryAfter.remove(vin)
                    failedConnects.remove(vin)
                }
            }
            if (!wanted(this) || wanted.isEmpty()) {
                stopForeground(true)
                stopSelf()
                return
            }

            val now = android.os.SystemClock.elapsedRealtime()
            val pending = wanted.filter { !activeJobs.containsKey(it) && now >= (retryAfter[it] ?: 0L) }
            if (pending.isEmpty()) {
                val waiting = wanted.filter { !activeJobs.containsKey(it) }
                if (waiting.isNotEmpty()) {
                    val waitMs = waiting.minOf { ((retryAfter[it] ?: now) - now).coerceAtLeast(250L) }
                    pause(waitMs)
                } else {
                    // All approach-enabled vehicles are actively connected; zero BLE scan power needed.
                    letSleep()
                    watchSignal.receive()
                }
                continue
            }

            if (!canListen()) {
                pause(60_000L)
                continue
            }

            scanFailed = false
            scanFor(pending)
            if (scanFailed) pause(60_000L)
        }
    }

    private fun canListen() =
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true &&
            getSystemService(LocationManager::class.java)?.isLocationEnabled != false

    /**
     * Scans with one hardware [ScanFilter] per pending VIN. When a car is heard, launches its attend job
     * immediately; if multiple VINs were pending, keeps the scan open for a brief 1.5s coalescing window so
     * a second car in the same garage is caught in the same scan before narrowing the hardware filter.
     */
    private suspend fun scanFor(pending: List<String>) {
        if (!canListen() || pending.isEmpty()) return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        val nameToVin = pending.associateBy { bleName(it) }
        val filters = nameToVin.keys.map { ScanFilter.Builder().setDeviceName(it).build() }
        var listener: ScanCallback? = null
        var coalesceJob: Job? = null
        try {
            suspendCancellableCoroutine<Unit> { done ->
                fun finish() {
                    coalesceJob?.cancel()
                    if (done.isActive) done.resume(Unit)
                }

                val callback = object : ScanCallback() {
                    override fun onScanResult(type: Int, result: ScanResult) {
                        if (!result.isConnectable) return
                        val devName = result.scanRecord?.deviceName ?: result.device.name ?: return
                        val vin = nameToVin[devName] ?: return
                        if (activeJobs.containsKey(vin)) return
                        stayAwake(30_000)
                        launchAttend(vin, result.device)
                        if (pending.all { activeJobs.containsKey(it) }) {
                            runCatching { scanner.stopScan(this) }
                            finish()
                        } else if (coalesceJob == null) {
                            val cb = this
                            coalesceJob = scope.launch {
                                delay(COALESCE_MS)
                                runCatching { scanner.stopScan(cb) }
                                finish()
                            }
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        scanFailed = true
                        Approach.note(this@PhoneKeyService, "Bluetooth scan failed ($errorCode)")
                        finish()
                    }
                }
                listener = callback
                wakeWait = { finish() }
                done.invokeOnCancellation {
                    coalesceJob?.cancel()
                    wakeWait = null
                    cancelRefresh()
                    runCatching { scanner.stopScan(callback) }
                }
                val now = android.os.SystemClock.elapsedRealtime()
                val boostLeft = boostUntil - now
                val balanced = boostLeft > 2_000L
                scanningBalanced = balanced
                lastScanStart = now
                scheduleRefresh(if (balanced) boostLeft.coerceAtMost(BOOST_MS) else LISTEN_MS)
                try {
                    scanner.startScan(
                        filters,
                        ScanSettings.Builder()
                            .setScanMode(if (balanced) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER)
                            .build(),
                        callback,
                    )
                    activeScanVins = pending.toSet()
                    activeScanStartedAt = now
                    letSleep()
                } catch (e: Exception) {
                    scanFailed = true
                    Approach.note(this@PhoneKeyService, "Bluetooth scan error: ${e.message ?: e.javaClass.simpleName}")
                    finish()
                }
            }
        } finally {
            coalesceJob?.cancel()
            scanningBalanced = false
            activeScanVins = emptySet()
            activeScanStartedAt = 0L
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

        /** Brief window after hearing one car to catch a second car in the same garage within one scan. */
        private const val COALESCE_MS = 1_500L

        /** How long after motion or screen-on to scan in BALANCED mode before dropping back to LOW_POWER. */
        private const val BOOST_MS = 60_000L

        /** Minimum spacing between scan restarts when boosting out of LOW_POWER, well under Android's 5-in-30s limit. */
        private const val SCAN_RESTART_MIN_MS = 10_000L

        /** How long after being carried the phone still counts as on the move. */
        private const val STILL_MS = 5 * 60_000L

        @Volatile private var running = false
        @Volatile private var pausedState = false
        @Volatile private var watchedVinsState: Set<String> = emptySet()
        @Volatile private var activeScanVins: Set<String> = emptySet()
        @Volatile private var activeScanStartedAt = 0L

        /** How long the service has continuously been scanning for [vin] right now, or null if not scanning it. */
        fun scanningForMs(vin: String): Long? {
            if (!running || vin.isBlank() || vin !in activeScanVins) return null
            return (android.os.SystemClock.elapsedRealtime() - activeScanStartedAt).coerceAtLeast(0L)
        }

        fun wanted(context: Context) = Store.approachVins.isNotEmpty() && Bluetooth.granted(context)

        /**
         * Whether the service can hear the car however it was started. Android counts finding a Bluetooth
         * device as using location, and a service started at boot, with no screen open, only may with this.
         */
        fun always(context: Context) =
            context.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

        /**
         * Starts the service when at least one paired car has Unlock on approach on and Bluetooth is granted,
         * and stops it otherwise. Avoids redundant service-start IPCs and scan restarts on routine app resumes
         * when the running service is already watching the exact same set of cars.
         */
        fun sync(context: Context) {
            if (wanted(context)) {
                if (running && !pausedState && Store.approachVins == watchedVinsState) return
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
