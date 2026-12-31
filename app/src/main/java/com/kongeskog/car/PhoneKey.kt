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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
    private var deferredBoost: Job? = null
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val connectingVins = ConcurrentHashMap.newKeySet<String>()
    private val backoffs = ConcurrentHashMap<String, ApproachBackoff>()
    private val queuedHeard = ConcurrentHashMap<String, Detected>()
    private val scanLimiter get() = bleScanLimiter
    private val watchSignal = Channel<Unit>(Channel.CONFLATED)

    private data class Detected(val vin: String, val device: BluetoothDevice, val rssi: Int?)

    @Volatile private var boostUntil = 0L
    @Volatile private var lowLatencyUntil = 0L
    @Volatile private var activeScanMode = -1
    @Volatile private var inPause = false
    @Volatile private var scanFailUntil = 0L
    @Volatile private var watchingVins: Set<String> = emptySet()
    private var wakeWait: (() -> Unit)? = null
    private lateinit var wake: PowerManager.WakeLock

    private fun desiredScanMode(now: Long): Int = when {
        lowLatencyUntil - now > 1_000L -> ScanSettings.SCAN_MODE_LOW_LATENCY
        boostUntil - now > 2_000L -> ScanSettings.SCAN_MODE_BALANCED
        else -> ScanSettings.SCAN_MODE_LOW_POWER
    }

    private fun modeRank(mode: Int): Int = when (mode) {
        ScanSettings.SCAN_MODE_LOW_POWER -> 0
        ScanSettings.SCAN_MODE_BALANCED -> 1
        ScanSettings.SCAN_MODE_LOW_LATENCY -> 2
        else -> -1
    }

    private fun wakeCoordinator() {
        watchSignal.trySend(Unit)
        wakeWait?.invoke()
    }

    private fun clearBackoff(
        vins: Collection<String> = Store.approachVins,
        resetFailures: Boolean = false,
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        vins.forEach { vin ->
            if (activeJobs.containsKey(vin)) return@forEach
            val existing = backoffs[vin] ?: return@forEach
            if (resetFailures && now - existing.lastFailedAt < RETRY_FLOOR_MS) {
                backoffs[vin] = existing.copy(tries = 0, retryAfter = existing.lastFailedAt + RETRY_FLOOR_MS)
            } else {
                backoffs.remove(vin)
            }
        }
    }

    /** Called when the app returns to the foreground: clears stale connect backoff and boosts scanning. */
    internal fun onForegroundResume() {
        scope.launch {
            clearBackoff(resetFailures = true)
            Bluetooth.boostLockedPriority(Store.approachVins)
            boostScan(lowLatency = true)
        }
    }

    /** Called when a foreground [Bluetooth.look] scan hears an approach-enabled car directly. */
    internal fun onCarHeard(vin: String, device: BluetoothDevice, rssi: Int?) {
        scope.launch {
            if (vin !in Store.approachVins || activeJobs.containsKey(vin)) return@launch
            backoffs.remove(vin)
            queuedHeard[vin] = Detected(vin, device, rssi)
            stayAwake(CONNECT_WAKE_MS)
            wakeCoordinator()
        }
    }

    private fun boostScan(lowLatency: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        boostUntil = maxOf(boostUntil, now + BOOST_MS)
        if (lowLatency) lowLatencyUntil = maxOf(lowLatencyUntil, now + LOW_LATENCY_MS)
        val wanted = Store.approachVins
        if (wanted.all { activeJobs.containsKey(it) } || !canListen()) return
        if (connectingVins.isNotEmpty()) return
        if (inPause) {
            val failLeft = scanFailUntil - now
            if (failLeft <= 0L) {
                deferredBoost?.cancel()
                deferredBoost = null
                stayAwake(5_000)
                wakeCoordinator()
            } else if (deferredBoost?.isActive != true) {
                scheduleDeferredBoost(failLeft)
            }
            return
        }
        val desired = desiredScanMode(now)
        if (modeRank(activeScanMode) >= modeRank(desired)) return
        val waitMs = scanLimiter.waitMsForBoostRestart(now)
        if (waitMs == 0L) {
            deferredBoost?.cancel()
            deferredBoost = null
            stayAwake(5_000)
            wakeCoordinator()
        } else if (deferredBoost?.isActive != true) {
            scheduleDeferredBoost(waitMs)
        }
    }

    private fun scheduleDeferredBoost(delayMs: Long) {
        deferredBoost?.cancel()
        stayAwake(delayMs + 3_000L)
        deferredBoost = scope.launch {
            delay(delayMs)
            val now = android.os.SystemClock.elapsedRealtime()
            val canWake = inPause && now >= scanFailUntil
            val wantUpgrade = activeScanMode != -1 && modeRank(desiredScanMode(now)) > modeRank(activeScanMode)
            if ((canWake || wantUpgrade) && connectingVins.isEmpty() && canListen()) {
                stayAwake(5_000)
                wakeCoordinator()
            }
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
                        scanLimiter.clear()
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
                    val now = android.os.SystemClock.elapsedRealtime()
                    val scanAge = now - activeScanStartedAt
                    val desired = desiredScanMode(now)
                    if (activeScanVins.isNotEmpty() && activeScanMode == desired && desired != ScanSettings.SCAN_MODE_LOW_POWER && scanAge + 2_000L < LISTEN_MS) {
                        // Motion or retry extended the active boost; push the refresh alarm forward without restarting the scan.
                        val modeLeft = if (desired == ScanSettings.SCAN_MODE_LOW_LATENCY) lowLatencyUntil - now else boostUntil - now
                        scheduleRefresh(modeLeft.coerceAtMost(LISTEN_MS - scanAge).coerceAtLeast(2_000L))
                    } else {
                        stayAwake(5_000)
                        wakeCoordinator()
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    clearBackoff(resetFailures = true)
                    Bluetooth.boostLockedPriority(Store.approachVins)
                    boostScan()
                }
                Intent.ACTION_USER_PRESENT -> {
                    movedAt = android.os.SystemClock.elapsedRealtime()
                    clearBackoff(resetFailures = true)
                    Bluetooth.boostLockedPriority(Store.approachVins)
                    boostScan(lowLatency = true)
                }
            }
        }
    }

    private var movedAt = android.os.SystemClock.elapsedRealtime()
    private val motion = object : android.hardware.TriggerEventListener() {
        override fun onTrigger(event: android.hardware.TriggerEvent?) {
            movedAt = android.os.SystemClock.elapsedRealtime()
            watchMotion()
            clearBackoff(resetFailures = true)
            Bluetooth.boostLockedPriority(Store.approachVins)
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
        deferredBoost?.cancel()
        deferredBoost = null
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        connectingVins.clear()
        backoffs.clear()
        queuedHeard.clear()
        scanFailUntil = 0L
        watching = scope.launch { watch() }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        activeInstance = this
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
        if (backgroundRestricted(this)) {
            Approach.note(this, "background restricted: allow unrestricted battery for phone key")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!wanted(this)) {
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        show()
        val fromForeground = intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true
        val promoted = fromForeground && !startedFromForeground
        if (fromForeground) {
            startedFromForeground = true
            val now = android.os.SystemClock.elapsedRealtime()
            boostUntil = maxOf(boostUntil, now + BOOST_MS)
            lowLatencyUntil = maxOf(lowLatencyUntil, now + LOW_LATENCY_MS)
            clearBackoff(resetFailures = true)
        }
        val wantedNow = Store.approachVins
        // Interrupt the coordinator when the watched car set changed, while paused, or when promoting a
        // boot/update-started service to foreground so Android 12 starts a scan under foreground permissions.
        if (wantedNow != watchingVins || inPause || promoted) {
            stayAwake(5_000)
            wakeCoordinator()
        } else if (fromForeground) {
            boostScan(lowLatency = true)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        if (activeInstance === this) activeInstance = null
        startedFromForeground = false
        pausedState = false
        watchedVinsState = emptySet()
        activeScanVins = emptySet()
        activeScanStartedAt = 0L
        deferredBoost?.cancel()
        deferredBoost = null
        cancelRefresh()
        runCatching { unregisterReceiver(systemEvents) }
        runCatching {
            val sensors = getSystemService(android.hardware.SensorManager::class.java)
            sensors.cancelTriggerSensor(motion, sensors.getDefaultSensor(android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION))
        }
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        connectingVins.clear()
        backoffs.clear()
        queuedHeard.clear()
        Approach.note(
            this,
            if (backgroundRestricted(this)) "phone key stopped (background restricted)" else "phone key stopped",
        )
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

    /** Waits for an exact short duration while keeping the CPU awake (never subject to AlarmManager batching). */
    private suspend fun waitExact(ms: Long) {
        stayAwake(ms + 2_000L)
        kotlinx.coroutines.withTimeoutOrNull(ms) { watchSignal.receive() }
    }

    /** Pauses for long idle waits (Bluetooth/Location off or scan error) in real elapsed time. */
    private suspend fun pause(ms: Long) {
        if (ms <= 5_000) {
            waitExact(ms)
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
            scanFailUntil = 0L
            wakeWait = null
            cancelRefresh()
        }
    }

    private fun launchAttend(vin: String, device: BluetoothDevice, rssi: Int?) {
        if (activeJobs.containsKey(vin)) return
        connectingVins.add(vin)
        stayAwake(CONNECT_WAKE_MS)
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            var connected = false
            try {
                Bluetooth.attend(
                    this@PhoneKeyService, vin, device, { Store.approachMoved && still() },
                    rssi = rssi,
                    onConnected = {
                        connected = true
                        connectingVins.remove(vin)
                        // Wake coordinator so it either scans for remaining cars or lets the CPU sleep once all are connected.
                        wakeCoordinator()
                        Repo.bleConnected(vin)
                    },
                    onStatus = { Repo.heard(vin, it) },
                ) { Approach.note(this@PhoneKeyService, tag(vin, it)) }
            } finally {
                connectingVins.remove(vin)
                // Only record backoff / re-wake if this job was still the active one (not replaced by startWatching or toggled off).
                if (activeJobs.remove(vin, job)) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val next = nextApproachBackoff(backoffs[vin], connected = connected, rssi = rssi, now = now)
                    backoffs[vin] = next
                    // After a live disconnect or an early close-range connect hiccup, scan briefly in
                    // LOW_LATENCY (0ms blind gap) so the next ad reconnects within ~1-2s; edge-of-range
                    // drops only boost to BALANCED so sitting near a wall never burns continuous scan power.
                    if (connected || (next.tries <= 3 && (rssi == null || rssi >= WEAK_RSSI_DBM))) {
                        boostUntil = maxOf(boostUntil, now + RETRY_BOOST_MS)
                        lowLatencyUntil = maxOf(lowLatencyUntil, now + LOW_LATENCY_MS)
                    } else if (next.tries <= 2) {
                        boostUntil = maxOf(boostUntil, now + RETRY_BOOST_MS)
                    }
                    if (vin in Store.approachVins) {
                        Approach.note(this@PhoneKeyService, tag(vin, "waiting for the car"))
                    }
                    wakeCoordinator()
                } else if (connectingVins.isEmpty()) {
                    wakeCoordinator()
                }
            }
        }
        if (activeJobs.putIfAbsent(vin, job) == null) {
            job.start()
        } else {
            connectingVins.remove(vin)
            job.cancel()
        }
    }

    /**
     * Multi-vehicle coordinator: scans with hardware filters for all disconnected approach-enabled VINs,
     * stops scanning cleanly before each GATT connect handshake (preventing MediaTek GATT 133 races), holds
     * the wake lock throughout connect+status, and stops scanning completely once every enabled vehicle is connected.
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
                    connectingVins.remove(vin)
                    backoffs.remove(vin)
                    queuedHeard.remove(vin)
                }
            }
            queuedHeard.keys.toList().forEach { if (it !in wanted) queuedHeard.remove(it) }
            if (!wanted(this) || wanted.isEmpty()) {
                stopForeground(true)
                stopSelf()
                return
            }

            // Never run a BLE scan or release the connect wakelock while a GATT handshake is in flight.
            if (connectingVins.isNotEmpty()) {
                stayAwake(CONNECT_WAKE_MS)
                watchSignal.receive()
                continue
            }

            // Connect immediately to a car already spotted by a foreground probe after a brief settle gap.
            val queued = queuedHeard.keys.firstOrNull { it in wanted && !activeJobs.containsKey(it) }
                ?.let { queuedHeard.remove(it) }
            if (queued != null) {
                stayAwake(CONNECT_WAKE_MS)
                delay(SCAN_TO_CONNECT_SETTLE_MS)
                launchAttend(queued.vin, queued.device, queued.rssi)
                continue
            }

            val disconnected = wanted.filter { !activeJobs.containsKey(it) }
            if (disconnected.isEmpty()) {
                // Every approach-enabled vehicle is truly connected (connectingVins is empty): zero BLE scan power needed.
                letSleep()
                watchSignal.receive()
                continue
            }

            if (!canListen()) {
                pause(60_000L)
                continue
            }

            // Stay safely below Android's 5-scans-in-30s limit without ever entering an inexact AlarmManager blackout.
            val scanWait = scanLimiter.waitMsForScan(android.os.SystemClock.elapsedRealtime())
            if (scanWait > 0L) {
                waitExact(scanWait)
                continue
            }

            scanFailed = false
            scannerUnavailable = false
            val detected = scanFor(disconnected)
            if (detected != null) {
                stayAwake(CONNECT_WAKE_MS)
                // Give the BLE controller a brief moment to flush stopScan before connectGatt (prevents GATT 133).
                delay(SCAN_TO_CONNECT_SETTLE_MS)
                launchAttend(detected.vin, detected.device, detected.rssi)
                continue
            }
            if (scanFailed) {
                scanFailUntil = android.os.SystemClock.elapsedRealtime() + SCAN_FAIL_MIN_WAIT_MS
                pause(SCAN_FAIL_PAUSE_MS)
            } else if (scannerUnavailable) {
                waitExact(3_000L)
            }
        }
    }

    private var scannerUnavailable = false

    private fun canListen() =
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true &&
            getSystemService(LocationManager::class.java)?.isLocationEnabled != false

    /**
     * Scans with one hardware [ScanFilter] per disconnected VIN. Evaluates per-VIN backoff right inside
     * [ScanCallback.onScanResult] so walking closer (higher RSSI) bypasses weak-signal backoff immediately
     * instead of sitting blind in an AlarmManager pause. Stops the scan before returning the detected car.
     */
    private suspend fun scanFor(disconnected: List<String>): Detected? {
        if (!canListen() || disconnected.isEmpty()) return null
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            // Can happen briefly right as Bluetooth comes back on; pause instead of busy-looping.
            scannerUnavailable = true
            return null
        }
        val nameToVin = disconnected.associateBy { bleName(it) }
        val filters = nameToVin.keys.map { ScanFilter.Builder().setDeviceName(it).build() }
        var listener: ScanCallback? = null
        return try {
            suspendCancellableCoroutine { done ->
                val finished = AtomicBoolean(false)
                fun finish(result: Detected?) {
                    if (!finished.compareAndSet(false, true)) return
                    if (done.isActive) done.resume(result)
                }

                val callback = object : ScanCallback() {
                    override fun onScanResult(type: Int, result: ScanResult) {
                        if (!result.isConnectable) return
                        val vin = resolveScannedVin(
                            pending = disconnected,
                            nameToVin = nameToVin,
                            advertisedName = result.scanRecord?.deviceName,
                            cachedName = result.device.name,
                        ) ?: return
                        if (activeJobs.containsKey(vin)) return
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (!shouldAttemptApproachConnect(backoffs[vin], result.rssi, now)) return
                        stayAwake(CONNECT_WAKE_MS)
                        runCatching { scanner.stopScan(this) }
                        finish(Detected(vin, result.device, result.rssi))
                    }

                    override fun onScanFailed(errorCode: Int) {
                        scanFailed = true
                        Approach.note(this@PhoneKeyService, "Bluetooth scan failed ($errorCode)")
                        finish(null)
                    }
                }
                listener = callback
                wakeWait = { finish(null) }
                done.invokeOnCancellation {
                    wakeWait = null
                    cancelRefresh()
                    runCatching { scanner.stopScan(callback) }
                }
                val now = android.os.SystemClock.elapsedRealtime()
                val mode = desiredScanMode(now)
                activeScanMode = mode
                scanLimiter.recordStart(now)
                val refreshMs = when (mode) {
                    ScanSettings.SCAN_MODE_LOW_LATENCY -> (lowLatencyUntil - now).coerceIn(2_000L, LOW_LATENCY_MS)
                    ScanSettings.SCAN_MODE_BALANCED -> (boostUntil - now).coerceIn(2_000L, BOOST_MS)
                    else -> LISTEN_MS
                }
                scheduleRefresh(refreshMs)
                try {
                    scanner.startScan(
                        filters,
                        ScanSettings.Builder()
                            .setScanMode(mode)
                            .build(),
                        callback,
                    )
                    activeScanVins = disconnected.toSet()
                    activeScanStartedAt = now
                    letSleep()
                } catch (e: Exception) {
                    scanFailed = true
                    Approach.note(this@PhoneKeyService, "Bluetooth scan error: ${e.message ?: e.javaClass.simpleName}")
                    finish(null)
                }
            }
        } finally {
            activeScanMode = -1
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
        private const val EXTRA_FOREGROUND = "fg"

        /**
         * A scan is restarted this often in real time; Android downgrades scans older than 30 minutes to
         * opportunistic, and inexact alarms can batch up to +75% (15m + 11m15s = 26m15s < 30m).
         */
        private const val LISTEN_MS = 15 * 60_000L

        /** Settle delay after stopping BLE scan before calling connectGatt (avoids MediaTek GATT 133 races). */
        private const val SCAN_TO_CONNECT_SETTLE_MS = 100L

        /** Wakelock duration held while a passive GATT connect + initial status handshake is in flight. */
        private const val CONNECT_WAKE_MS = 30_000L

        /** Pause after a BLE scan failure before trying again. */
        private const val SCAN_FAIL_PAUSE_MS = 30_000L

        /** Minimum time before motion/screen-on breaks out of a scan-error pause. */
        private const val SCAN_FAIL_MIN_WAIT_MS = 10_000L

        /** How long after motion or screen-on to scan in BALANCED mode before dropping back to LOW_POWER. */
        private const val BOOST_MS = 60_000L

        /** Brief BALANCED boost after a disconnect or early failed connect for fast recovery. */
        private const val RETRY_BOOST_MS = 25_000L

        /** Short continuous LOW_LATENCY burst (0ms blind gap) right after unlock, disconnect, or a reachable connect drop. */
        private const val LOW_LATENCY_MS = 15_000L

        /** How long after being carried the phone still counts as on the move. */
        private const val STILL_MS = 5 * 60_000L

        @Volatile private var running = false
        @Volatile private var activeInstance: PhoneKeyService? = null
        @Volatile private var startedFromForeground = false
        @Volatile private var pausedState = false
        @Volatile private var watchedVinsState: Set<String> = emptySet()
        @Volatile private var activeScanVins: Set<String> = emptySet()
        @Volatile private var activeScanStartedAt = 0L

        /** Whether the service currently has an active connection or connect attempt for [vin]. */
        fun isAttending(vin: String): Boolean =
            running && vin.isNotBlank() && activeInstance?.activeJobs?.containsKey(vin) == true

        /** Whether the service is currently running a BLE scan that includes [vin]. */
        fun isScanning(vin: String): Boolean =
            running && vin.isNotBlank() && vin in activeScanVins

        /**
         * True when Android/MuditaOS has set `RUN_ANY_IN_BACKGROUND=ignore` ("Restricted" battery mode),
         * which demotes foreground services on app pause and kills [PhoneKeyService] ~60s after leaving Car.
         */
        fun backgroundRestricted(context: Context): Boolean =
            context.getSystemService(android.app.ActivityManager::class.java)?.isBackgroundRestricted == true

        /** Hands a car spotted by a foreground [Bluetooth.look] scan directly to the phone-key service. */
        fun onCarHeard(vin: String, device: BluetoothDevice, rssi: Int? = null) {
            if (!running || vin.isBlank()) return
            activeInstance?.onCarHeard(vin, device, rssi)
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
         * and stops it otherwise.
         *
         * Always calls `startForegroundService` from the foreground if the service originally came up from
         * [BootReceiver] (boot or app update), so Android 12 grants while-in-use permissions to the foreground
         * service. Once foreground-promoted and watching the same car set, avoids redundant service starts and
         * simply clears backoff / boosts the active scan on resume.
         */
        fun sync(context: Context, fromForeground: Boolean = false) {
            if (wanted(context)) {
                val needStart = shouldStartPhoneKeyService(
                    running = running,
                    paused = pausedState,
                    wantedVins = Store.approachVins,
                    watchedVins = watchedVinsState,
                    fromForeground = fromForeground,
                    startedFromForeground = startedFromForeground,
                )
                if (!needStart) {
                    if (fromForeground) activeInstance?.onForegroundResume()
                    return
                }
                try {
                    val intent = Intent(context, PhoneKeyService::class.java).putExtra(EXTRA_FOREGROUND, fromForeground)
                    context.startForegroundService(intent)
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

private const val BACKOFF_DECAY_MS = 60_000L
private const val RETRY_FLOOR_MS = 1_000L
private const val MIN_CONNECT_RSSI_DBM = -91
private const val STRONG_RSSI_DBM = -80
private const val WEAK_RSSI_DBM = -85
private const val RSSI_JUMP_DBM = 4

internal data class ApproachBackoff(
    val tries: Int,
    val lastFailedAt: Long,
    val retryAfter: Long,
    val lastRssi: Int?,
)

/**
 * Computes the next per-VIN approach backoff after an attend job ends.
 * Failures older than [BACKOFF_DECAY_MS] decay back to zero so earlier edge-of-range drops inside a building
 * never penalize a later walk-up.
 */
internal fun nextApproachBackoff(
    previous: ApproachBackoff?,
    connected: Boolean,
    rssi: Int?,
    now: Long,
): ApproachBackoff {
    if (connected) {
        return ApproachBackoff(tries = 0, lastFailedAt = now, retryAfter = now + 2_000L, lastRssi = null)
    }
    val decayedTries = if (previous != null && now - previous.lastFailedAt <= BACKOFF_DECAY_MS) previous.tries else 0
    val tries = decayedTries + 1
    val close = rssi != null && rssi >= WEAK_RSSI_DBM
    val waitMs = if (close) {
        when (tries) {
            1 -> 1_200L
            2 -> 2_000L
            3 -> 4_000L
            else -> 8_000L
        }
    } else {
        when (tries) {
            1 -> 2_000L
            2 -> 4_000L
            else -> 10_000L
        }
    }
    return ApproachBackoff(tries = tries, lastFailedAt = now, retryAfter = now + waitMs, lastRssi = rssi)
}

/**
 * Decides whether a scanned advertisement for a VIN should initiate a connect attempt right now.
 * Ignores unreachable ghost advertisements below [MIN_CONNECT_RSSI_DBM] (e.g. -93..-100 dBm through walls),
 * and while inside a failed-connect backoff window, bypasses backoff once [RETRY_FLOOR_MS] has elapsed if
 * the signal jumped stronger by [RSSI_JUMP_DBM] dB (walking closer) or is strong close-range on early tries.
 */
internal fun shouldAttemptApproachConnect(
    backoff: ApproachBackoff?,
    rssi: Int?,
    now: Long,
): Boolean {
    if (rssi != null && rssi < MIN_CONNECT_RSSI_DBM) return false
    if (backoff == null || now >= backoff.retryAfter) return true
    if (now - backoff.lastFailedAt < RETRY_FLOOR_MS) return false
    // Normal post-disconnect cooldown (tries == 0) is always honored so walk-away lock does not immediately bounce.
    if (backoff.tries == 0) return false
    if (rssi != null) {
        if (backoff.lastRssi != null && rssi >= backoff.lastRssi + RSSI_JUMP_DBM) return true
        if (backoff.tries <= 3 && rssi >= STRONG_RSSI_DBM) return true
    }
    return false
}

/** Process-wide BLE scan start tracker shared by [PhoneKeyService] and [BleLink] so scans stay under Android's 5-in-30s cap. */
internal val bleScanLimiter = ScanRateLimiter()

/**
 * Tracks BLE scan starts over a sliding 30-second window so boosts can switch to BALANCED immediately
 * whenever budget is free (never dropping a boost just because a scan started a few seconds earlier),
 * while staying safely under Android's 5-starts-in-30s scan throttle.
 */
internal class ScanRateLimiter(
    private val windowMs: Long = 30_500L,
    private val maxStarts: Int = 4,
    private val minBoostGapMs: Long = 1_000L,
) {
    private val starts = ArrayDeque<Long>()

    private fun prune(now: Long) {
        while (starts.isNotEmpty() && now - starts.first() >= windowMs) starts.removeFirst()
    }

    @Synchronized
    fun waitMsForScan(now: Long): Long {
        prune(now)
        if (starts.size < maxStarts) return 0L
        return (starts.first() + windowMs - now).coerceAtLeast(1L)
    }

    @Synchronized
    fun waitMsForBoostRestart(now: Long): Long {
        prune(now)
        val last = starts.lastOrNull()
        val gapWait = if (last != null && now - last < minBoostGapMs) minBoostGapMs - (now - last) else 0L
        val budgetLimit = (maxStarts - 1).coerceAtLeast(1)
        val budgetWait = if (starts.size >= budgetLimit) {
            (starts[starts.size - budgetLimit] + windowMs - now).coerceAtLeast(1L)
        } else {
            0L
        }
        return maxOf(gapWait, budgetWait)
    }

    @Synchronized
    fun recordStart(now: Long) {
        prune(now)
        starts.addLast(now)
    }

    @Synchronized
    fun clear() {
        starts.clear()
    }
}

private val TESLA_BLE_NAME = Regex("^S[0-9a-fA-F]{16}C$")

/**
 * Resolves which pending VIN a hardware-filtered BLE [ScanResult] belongs to.
 *
 * When scanning for a single car, Android (and MediaTek stacks in particular) can deliver a result whose
 * `scanRecord.deviceName` is null and whose cached `device.name` is the bonded Classic Bluetooth name
 * (e.g. `"Tesla Model 3 Appa"`). Because the hardware [ScanFilter] already matched that VIN's local name,
 * we accept it as long as it does not advertise a different car's `S<16hex>C` beacon.
 */
internal fun resolveScannedVin(
    pending: List<String>,
    nameToVin: Map<String, String>,
    advertisedName: String?,
    cachedName: String?,
): String? {
    advertisedName?.let { nameToVin[it] }?.let { return it }
    cachedName?.let { nameToVin[it] }?.let { return it }
    if (pending.size == 1) {
        val otherTeslaBeacon = advertisedName != null && TESLA_BLE_NAME.matches(advertisedName)
        if (!otherTeslaBeacon) return pending[0]
    }
    return null
}

/**
 * Decides whether [PhoneKeyService.sync] must issue `startForegroundService`.
 * Always returns true when promoting a boot/update-started service from a foreground activity so Android 12
 * grants while-in-use permissions (`allowWhileInUsePermissionInFgs`).
 */
internal fun shouldStartPhoneKeyService(
    running: Boolean,
    paused: Boolean,
    wantedVins: Set<String>,
    watchedVins: Set<String>,
    fromForeground: Boolean,
    startedFromForeground: Boolean,
): Boolean {
    if (!running || paused || wantedVins != watchedVins) return true
    if (fromForeground && !startedFromForeground) return true
    return false
}

/** Starts the phone key again after the phone has been restarted or the app has been updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Store.init(context)
        PhoneKeyService.sync(context)
    }
}
