package com.kongeskog.car

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.mudita.mmd.ThemeMMD

class MainActivity : ComponentActivity() {
    private var resumed by mutableStateOf(true)

    private fun wantsDemo(intent: Intent?): Boolean {
        if (intent == null) return false
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return false
        return intent.getBooleanExtra("demo", false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        // `adb shell am start -n com.kongeskog.car/.MainActivity --ez demo true` shows the made-up car for this
        // launch only, whatever the phone is set up with: for screenshots, and for trying things safely.
        Repo.init(forceDemo = wantsDemo(intent))
        setContent {
            ThemeMMD {
                CompositionLocalProvider(LocalResumed provides resumed) { App() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val demo = wantsDemo(intent)
        if (demo != Repo.demo) Repo.init(forceDemo = demo)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // The car is read when the app comes to the front and when asked, never on a timer.
        Repo.resume()
        Repo.onScreen(true)
        // For "85 ft away": asked once each time the app comes to the front, and kept on the phone.
        Whereabouts.look(this)
        PhoneKeyService.sync(this)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        Repo.onScreen(false)
        Whereabouts.stop()
    }
}

@Composable
private fun App() {
    val stack = remember { mutableStateListOf<Page>() }
    var quickControlsSlot by remember { mutableStateOf<Int?>(null) }
    fun pop() {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
    }
    val open: (Page) -> Unit = { stack.add(it) }
    val openQuickControls: (Int?) -> Unit = { slot ->
        quickControlsSlot = slot
        stack.add(Page.QUICK_CONTROLS)
    }
    BackHandler(stack.isNotEmpty()) { pop() }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        when (stack.lastOrNull()) {
            Page.CLIMATE -> ClimateScreen(::pop, open)
            Page.SEATS -> SeatsScreen(::pop)
            Page.KEEP -> KeepScreen(::pop)
            Page.SCHEDULES -> SchedulesScreen(::pop, open)
            Page.WARM_AT -> ScheduleScreen(Timed.WARM, ::pop)
            Page.CHARGE_AT -> ScheduleScreen(Timed.CHARGE, ::pop)
            Page.OVERHEAT -> OverheatScreen(::pop)
            Page.CHARGING -> ChargingScreen(::pop)
            Page.CONTROLS -> ControlsScreen(::pop, open)
            Page.CAR_PREVIEW -> CarPreviewScreen(::pop)
            Page.QUICK_CONTROLS -> QuickControlsScreen(quickControlsSlot, ::pop)
            Page.MEDIA -> MediaScreen(::pop)
            Page.CAR -> AboutCarScreen(::pop)
            Page.LOCATION -> LocationScreen(::pop)
            Page.SETTINGS -> SettingsScreen(::pop, onCar = { open(Page.CAR) }, onTesla = { open(Page.ACCOUNT) }, onBluetooth = { open(Page.BLUETOOTH) }, onCars = { open(Page.CARS) }, onUnits = { open(Page.UNITS) })
            Page.UNITS -> UnitsScreen(::pop)
            Page.VIN -> VinScreen(::pop)
            Page.COST -> CostScreen(::pop)
            Page.CARS -> CarsScreen(::pop)
            Page.BLUETOOTH -> BluetoothScreen(::pop, onVin = { open(Page.VIN) })
            Page.KEYS -> KeysScreen(::pop)
            Page.ACCOUNT -> AccountScreen(::pop, onKeys = { open(Page.KEYS) }, onCost = { open(Page.COST) })
            null -> HomeScreen(open, openQuickControls)
        }
    }
}
