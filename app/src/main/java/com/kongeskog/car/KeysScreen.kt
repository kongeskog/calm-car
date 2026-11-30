package com.kongeskog.car

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldMMD

/** What is not about driving the car today: its details, the Tesla account, and what the month has cost. */
@Composable
fun SettingsScreen(
    onBack: () -> Unit, onCar: () -> Unit, onTesla: () -> Unit, onBluetooth: () -> Unit, onCars: () -> Unit, onCost: () -> Unit,
    onUnits: () -> Unit, onQuickControls: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        AppBar("More", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        if (Repo.car != null) LineRow("Car", bold = Repo.car?.updateReady == true, onClick = onCar) {
            Repo.car?.let { car ->
                if (car.updateReady) Value("Update ready")
                else car.odometerMiles?.let { Value(car.distance(it)) }
            }
        }
        // Says only whether there are credentials; the secret is never shown.
        // The two ways of reaching the car. Either is enough, and with both, Bluetooth is tried first.
        LineRow("Bluetooth", onClick = onBluetooth) { Value(if (Store.bluetoothAdded) "On" else "Not set") }
        LineRow("Tesla account", onClick = onTesla) { Value(if (Store.clientId.isNotBlank() && Store.hasSecret) "Set" else "Not set") }
        // What only Tesla's servers can do: several cars, a bill, and a look at the car while the app is shut.
        if (!Repo.demo && Store.clientId.isNotBlank()) {
            if (Store.carCount > 1) LineRow("Switch car", onClick = onCars) { Value("${Store.carCount} cars") }
            LineRow("Cost this month", onClick = onCost) { Value(Usage.text()) }
            SettingRow("Charge notifications", Store.chargeNotices) { on ->
                Store.saveChargeNotices(on)
                val car = Repo.car
                if (on && car != null) ChargeWatch.follow(Store.app, car) else ChargeWatch.cancel(Store.app)
            }
        }
        if (!Repo.unset) {
            LineRow("Units", onClick = onUnits) {
                val (miles, fahrenheit, _) = Repo.car?.let { Triple(it.miles, it.fahrenheit, it.psi) } ?: Repo.units()
                Value("${if (miles) "mi" else "km"} · ${if (fahrenheit) "°F" else "°C"}")
            }
            LineRow("Quick controls", onClick = onQuickControls)
            SettingRow("Show car", Store.showCar) { Store.saveShowCar(it) }
            SettingRow("Vibrate when car responds", Store.buzz) { Store.saveBuzz(it) }
            SettingRow("Show on home screen", Store.shareSummary) { Store.saveShareSummary(it) }
        }
        SettingRow("Status bar", Store.statusBar) { Store.saveStatusBar(it) }
        LineRow("Version") { Value(BuildConfig.VERSION_NAME) }
        }
    }
}

/**
 * Where the Tesla client ID and secret are typed or pasted, for a phone that was not set up from the PC.
 * Saving a different client ID signs out.
 */
@Composable
fun KeysScreen(onBack: () -> Unit) {
    var id by remember { mutableStateOf(Store.clientId) }
    // A stored secret is never shown again; leaving the field empty keeps it.
    var secret by remember { mutableStateOf("") }
    val plain = KeyboardOptions(
        capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password,
    )
    Column(Modifier.fillMaxSize()) {
        AppBar("Client ID and secret", onBack)
        Column(Modifier.padding(16.dp)) {
            TextMMD("Client ID", style = MaterialTheme.typography.bodyLarge)
            TextFieldMMD(
                value = id, onValueChange = { id = it }, modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyLarge, singleLine = true,
                keyboardOptions = plain.copy(imeAction = ImeAction.Next),
            )
            Spacer(Modifier.height(24.dp))
            TextMMD("Client secret", style = MaterialTheme.typography.bodyLarge)
            TextFieldMMD(
                value = secret, onValueChange = { secret = it }, modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyLarge, singleLine = true,
                keyboardOptions = plain.copy(imeAction = ImeAction.Done),
            )
            Spacer(Modifier.height(24.dp))
            WideButton("Save") {
                Store.saveCredentials(id, secret.ifBlank { if (id.trim() == Store.clientId) Store.clientSecret else "" })
                Repo.init()
                Repo.resume()
                onBack()
            }
        }
    }
}

/** Where the car's VIN is typed, for a phone that reaches the car over Bluetooth with no Tesla account to ask. */
@Composable
fun VinScreen(onBack: () -> Unit) {
    var typed by remember { mutableStateOf(Store.vin) }
    val vin = tidyVin(typed)
    Column(Modifier.fillMaxSize()) {
        AppBar("VIN", onBack)
        Column(Modifier.padding(16.dp)) {
            TextMMD("VIN, 17 characters", style = MaterialTheme.typography.bodyLarge)
            TextFieldMMD(
                value = typed, onValueChange = { typed = it.uppercase() }, modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyLarge, singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password, imeAction = ImeAction.Done,
                ),
            )
            Spacer(Modifier.height(12.dp))
            TextMMD("On the car's screen: Controls, then Software.", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(24.dp))
            WideButton("Save", enabled = vin != null) {
                if (vin != null && vin != Store.vin) {
                    Store.chooseCar(vin)
                    Repo.init()
                }
                onBack()
            }
        }
    }
}
