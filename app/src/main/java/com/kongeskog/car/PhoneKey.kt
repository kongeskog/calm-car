package com.kongeskog.car

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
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
import kotlinx.coroutines.withTimeoutOrNull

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

    /**
     * Bluetooth going off, as with the Offline+ switch, silently ends any listening under way, and nothing
     * says so. So when it comes back on, the wait for the car is started afresh.
     */
    private val bluetoothSwitch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
            if (state == android.bluetooth.BluetoothAdapter.STATE_ON) {
                Approach.note(context, "Bluetooth is back on")
                startWatching()
            } else if (state == android.bluetooth.BluetoothAdapter.STATE_OFF) {
                Approach.note(context, "Bluetooth went off")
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
        show()
        watchMotion()
        registerReceiver(bluetoothSwitch, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
        startWatching()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!wanted(this)) {
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        show()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        runCatching { unregisterReceiver(bluetoothSwitch) }
        runCatching {
            val sensors = getSystemService(android.hardware.SensorManager::class.java)
            sensors.cancelTriggerSensor(motion, sensors.getDefaultSensor(android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION))
        }
        scope.cancel()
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

    /** Waits for the car, stays with it while it is near, and starts over when it has gone. */
    private suspend fun watch() {
        Approach.note(this, "waiting for the car")
        while (currentCoroutineContext().isActive) {
            val vin = Store.vin
            if (!wanted(this) || vin.isBlank()) {
                delay(60_000)
                continue
            }
            scanFailed = false
            val car = hear(vin)
            if (car == null) {
                delay(if (!scanFailed && canListen()) 1_000 else 60_000)
                continue
            }
            Bluetooth.attend(this, vin, car, { Store.approachMoved && still() }, { Repo.heard(vin, it) }) { Approach.note(this, it) }
            // Straight back to listening: a pause here can stretch to minutes while the phone sleeps.
            delay(2_000)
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
            getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled != false

    private suspend fun hear(vin: String): android.bluetooth.BluetoothDevice? {
        if (!canListen()) return null
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return null
        val name = bleName(vin)
        var listener: ScanCallback? = null
        return try {
            withTimeoutOrNull(LISTEN_MS) {
                suspendCancellableCoroutine<android.bluetooth.BluetoothDevice?> { found ->
                    val callback = object : ScanCallback() {
                        override fun onScanResult(type: Int, result: ScanResult) {
                            if (found.isActive) {
                                runCatching { scanner.stopScan(this) }
                                found.resume(result.device)
                            }
                        }

                        override fun onScanFailed(errorCode: Int) {
                            scanFailed = true
                            if (found.isActive) found.resume(null)
                        }
                    }
                    listener = callback
                    found.invokeOnCancellation { runCatching { scanner.stopScan(callback) } }
                    scanner.startScan(
                        listOf(ScanFilter.Builder().setDeviceName(name).build()),
                        ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), callback,
                    )
                }
            }
        } finally {
            listener?.let { runCatching { scanner.stopScan(it) } }
        }
    }

    companion object {
        private const val CHANNEL = "phone_key"
        private const val NOTICE = 2

        /** A scan is restarted this often; Android quietly downgrades ones that run for longer. */
        private const val LISTEN_MS = 25 * 60_000L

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

/** Starts the phone key again after the phone has been restarted. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Store.init(context)
        PhoneKeyService.sync(context)
    }
}
