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
) {
    Column(Modifier.fillMaxSize()) {
        AppBar("More", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        if (Repo.car != null) LineRow("Car", onClick = onCar) {
            Repo.car?.let { car -> car.odometerMiles?.let { Value(car.distance(it)) } }
        }
        // Says only whether there are credentials; the secret is never shown.
        LineRow("Tesla account", onClick = onTesla) { Value(if (Store.clientId.isNotBlank() && Store.hasSecret) "Set" else "Not set") }
        if (!Repo.demo) {
            if (Store.carCount > 1) LineRow("Switch car", onClick = onCars) { Value("${Store.carCount} cars") }
            LineRow("Cost this month", onClick = onCost) { Value(Usage.text()) }
            SettingRow("Charge notifications", Store.chargeNotices) { on ->
                Store.saveChargeNotices(on)
                val car = Repo.car
                if (on && car != null) ChargeWatch.follow(Store.app, car) else ChargeWatch.cancel(Store.app)
            }
            LineRow("Bluetooth", onClick = onBluetooth) { Value(if (Store.bluetoothAdded) "Added" else "Experimental") }
            SettingRow("Buzz when done", Store.buzz) { Store.saveBuzz(it) }
        }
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
        AppBar("Tesla", onBack)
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
            if (!Repo.demo) {
                Spacer(Modifier.height(16.dp))
                if (Repo.signedOut) {
                    val context = LocalContext.current
                    WideButton("Sign in") { Login.start(context) }
                } else {
                    WideButton("Sign out") {
                        Repo.signOut()
                        onBack()
                    }
                }
            }
        }
    }
}
