package com.kongeskog.car

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldMMD

/** What is not about driving the car today: vehicles, car details, Bluetooth, Tesla account, units. */
@Composable
fun SettingsScreen(
    onBack: () -> Unit, onCar: () -> Unit, onTesla: () -> Unit, onBluetooth: () -> Unit, onCars: () -> Unit,
    onUnits: () -> Unit,
) {
    val context = LocalContext.current
    val resumed = LocalResumed.current
    val kalmerInstalled = remember(context, resumed) { isKalmerInstalled(context) }
    val activeVin = Repo.activeVin()
    val carCount = if (Repo.demo) Repo.cars.size else Store.savedCars.size
    val activeLabel = Repo.car?.name ?: Store.savedCar(activeVin)?.displayName ?: "Car"
    Column(Modifier.fillMaxSize()) {
        AppBar("More", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (!Repo.unset) {
                LineRow("Cars", onClick = onCars) {
                    Value(if (carCount > 1) "$carCount cars" else activeLabel)
                }
            }
            if (Repo.car != null) LineRow("Car details", bold = Repo.car?.updateReady == true || Repo.car?.servicing == true, onClick = onCar) {
                Repo.car?.let { car ->
                    when {
                        car.inService -> Value("In service")
                        car.serviceMode -> Value("Service mode")
                        car.updateReady -> Value("Update ready")
                        else -> car.odometerMiles?.let { Value(car.distance(it)) }
                    }
                }
            }
            // The two ways of reaching the car. Either is enough, and with both, Bluetooth is tried first.
            val btRestricted = remember(context, resumed, Store.approachVins) {
                !Repo.demo && Store.approachVins.isNotEmpty() && PhoneKeyService.backgroundRestricted(context)
            }
            LineRow("Bluetooth", bold = btRestricted, onClick = onBluetooth) {
                Value(
                    when {
                        btRestricted -> "Restricted"
                        Store.bluetoothAdded(activeVin) -> "On"
                        else -> "Not set"
                    },
                )
            }
            val accountValue = when {
                Store.clientId.isBlank() -> "Not set"
                !Store.hasRefreshToken -> "Signed out"
                !Store.hasSecret -> "Missing secret"
                else -> "Signed in"
            }
            LineRow("Tesla account", bold = !Repo.demo && Store.accountNeedsSignIn, onClick = onTesla) { Value(accountValue) }
            // Charge notifications use Tesla's free cached Fleet reading and track each Fleet car independently.
            if (!Repo.demo && Store.clientId.isNotBlank() && Store.hasFleetCars) {
                SettingRow("Charge notifications", Store.chargeNotices) { on ->
                    Store.saveChargeNotices(on)
                    if (on) {
                        val car = Repo.car
                        if (car != null) ChargeWatch.follow(Store.app, car)
                    } else {
                        ChargeWatch.cancelAll(Store.app)
                    }
                }
            }
            if (!Repo.unset) {
                LineRow("Units", onClick = onUnits) {
                    val (miles, fahrenheit, _) = Repo.car?.let { Triple(it.miles, it.fahrenheit, it.psi) } ?: Repo.units()
                    val battery = if (Store.showRange) "range" else "%"
                    Value("${if (miles) "mi" else "km"} · ${if (fahrenheit) "°F" else "°C"} · $battery")
                }
                SettingRow("Vibrate when car responds", Store.buzz) { Store.saveBuzz(it) }
                if (kalmerInstalled) SettingRow("Show on home screen", Store.shareSummary) { Store.saveShareSummary(it) }
            }
            SettingRow("Status bar", Store.statusBar) { Store.saveStatusBar(it) }
            LineRow("Version") { Value(BuildConfig.VERSION_NAME) }
        }
    }
}

/**
 * Where the Tesla client ID and secret are typed or pasted, for a phone that was not set up from the PC.
 * Saving a different client ID signs out of Fleet while preserving manual/Bluetooth vehicles.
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

/**
 * Adds a vehicle manually by its 17-character VIN (with optional nickname and auto-detected model),
 * for Bluetooth-only setups or adding a non-account Tesla alongside a Fleet API account.
 */
@Composable
fun AddCarScreen(onBack: () -> Unit, onAdded: () -> Unit) {
    var typedVin by remember { mutableStateOf("") }
    var typedName by remember { mutableStateOf("") }
    var modelOverride by remember { mutableStateOf<CarModel?>(null) }
    val vin = tidyVin(typedVin)
    val detected = vin?.let { CarModel.detect(it) }
    val activeModel = modelOverride ?: detected

    Column(Modifier.fillMaxSize()) {
        AppBar("Add car", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(16.dp)) {
                TextMMD("VIN, 17 characters", style = MaterialTheme.typography.bodyLarge)
                TextFieldMMD(
                    value = typedVin,
                    onValueChange = { typedVin = it.uppercase() },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyLarge,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Next,
                    ),
                )
                Spacer(Modifier.height(8.dp))
                TextMMD("On the car's screen: Controls, then Software.", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(20.dp))
                TextMMD("Name (optional)", style = MaterialTheme.typography.bodyLarge)
                TextFieldMMD(
                    value = typedName,
                    onValueChange = { typedName = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyLarge,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                )
            }
            if (activeModel != null) {
                HorizontalDividerMMD(thickness = 1.dp)
                LineRow("Model") {
                    val label = if (modelOverride == null) "Auto (${activeModel.shortLabel})" else activeModel.label
                    SmallButton(label) {
                        val all = listOf(null) + CarModel.entries
                        val nextIdx = (all.indexOf(modelOverride) + 1) % all.size
                        modelOverride = all[nextIdx]
                    }
                }
            }
            Column(Modifier.padding(16.dp)) {
                WideButton("Add car", enabled = vin != null) {
                    if (vin != null) {
                        Store.upsertManualCar(vin, typedName, modelOverride)
                        Store.chooseCar(vin)
                        Repo.init()
                        onAdded()
                    }
                }
            }
        }
    }
}

/** Edits an existing vehicle's nickname and visual model, and lets non-Fleet vehicles be removed. */
@Composable
fun EditCarScreen(
    vin: String,
    onBack: () -> Unit,
    onModel: () -> Unit,
    onRemoved: () -> Unit,
) {
    val context = LocalContext.current
    val saved = Store.savedCar(vin)
    if (saved == null) {
        Column(Modifier.fillMaxSize()) {
            AppBar("Edit car", onBack)
            Note("Car not found")
        }
        return
    }
    var name by remember(vin) { mutableStateOf(saved.customName) }
    var confirmingRemove by remember(vin) { mutableStateOf(false) }
    val detected = remember(vin) {
        val cfg = Store.reading(vin)?.first?.optJSONObject("vehicle_config")
        CarModel.detect(vin, cfg)
    }
    val modelText = saved.modelOverride?.label ?: "Auto (${detected.shortLabel})"

    Column(Modifier.fillMaxSize()) {
        AppBar("Edit car", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            LineRow("VIN") { Value("…${vin.takeLast(6)}") }
            LineRow("Model", onClick = onModel) { Value(modelText) }
            Column(Modifier.padding(16.dp)) {
                TextMMD("Nickname", style = MaterialTheme.typography.bodyLarge)
                TextFieldMMD(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyLarge,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                )
                val fallbackName = saved.fleetName.ifBlank { if (saved.loaner) "Loaner" else "" }
                if (fallbackName.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    TextMMD("Leave empty to use \"$fallbackName\".", style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(20.dp))
                WideButton("Save") {
                    Store.updateCar(vin, name, saved.modelOverride)
                    Repo.refreshDisplay()
                    onBack()
                }
            }
            if (!saved.fromFleet) {
                HorizontalDividerMMD(thickness = 1.dp)
                if (confirmingRemove) {
                    LineRow("Remove this car?", bold = true) {
                        SmallButton("No") { confirmingRemove = false }
                        Spacer(Modifier.width(8.dp))
                        SmallButton("Remove") {
                            ChargeWatch.cancel(Store.app, vin)
                            Bluetooth.drop(vin)
                            Store.removeCar(vin)
                            PhoneKeyService.sync(context, fromForeground = true)
                            Repo.init()
                            onRemoved()
                        }
                    }
                } else {
                    LineRow("Remove car") {
                        SmallButton("Remove") { confirmingRemove = true }
                    }
                }
            }
        }
    }
}

/**
 * Picks the visual Tesla model for [vin] with an instant static E Ink preview at the top.
 * Selecting "Auto" follows Fleet `vehicle_config` / VIN detection.
 */
@Composable
fun CarModelScreen(vin: String, onBack: () -> Unit) {
    val isDemo = Repo.demo
    val saved = if (isDemo) null else Store.savedCar(vin)
    val detected = remember(vin, isDemo) {
        if (isDemo) {
            if (vin == Demo.VIN_Y) CarModel.MODEL_Y else CarModel.MODEL_3
        } else {
            val cfg = Store.reading(vin)?.first?.optJSONObject("vehicle_config")
            CarModel.detect(vin, cfg)
        }
    }
    var demoPicked by remember(vin) { mutableStateOf(Repo.demoModelOverride(vin)) }
    val override: CarModel? = if (isDemo) demoPicked else saved?.modelOverride
    val previewModel = override ?: detected

    fun select(model: CarModel?) {
        if (isDemo) {
            demoPicked = model
            Repo.setDemoModel(vin, model, detected)
        } else if (saved != null) {
            Store.updateCar(vin, saved.customName, model)
            Repo.refreshDisplay()
        }
    }

    @Composable
    fun ModelOptionRow(label: String, chosen: Boolean, onClick: () -> Unit) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(RowHeight)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextMMD(
                label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                fontWeight = if (chosen) FontWeight.Bold else null,
            )
            if (chosen) Icon(Icons.Outlined.Check, "Chosen")
        }
        HorizontalDividerMMD(thickness = 1.dp)
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("Vehicle model", onBack)
        CarVisual(previewModel, CarVisualSpec(locked = true), Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
        HorizontalDividerMMD(thickness = 1.dp)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            ModelOptionRow("Auto (${detected.shortLabel})", override == null) { select(null) }
            CarModel.entries.forEach { m ->
                ModelOptionRow(m.label, override == m) { select(m) }
            }
        }
    }
}
