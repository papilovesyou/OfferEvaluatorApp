package com.offerevaluator.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.offerevaluator.app.evaluator.EvaluationStatus
import com.offerevaluator.app.evaluator.OfferEvaluator
import com.offerevaluator.app.evaluator.OfferResult
import com.offerevaluator.app.evaluator.OfferThresholds
import com.offerevaluator.app.evaluator.RideshareApp
import com.offerevaluator.app.evaluator.ThresholdStore
import com.offerevaluator.app.overlay.OfferOverlayService
import com.offerevaluator.app.overlay.PinAutoTapAccessibilityService
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

private enum class AppScreen {
    HOME,
    DOORDASH_SETTINGS
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                OfferEvaluatorMainScreen()
            }
        }
    }
}

@Composable
private fun OfferEvaluatorMainScreen() {
    val context = LocalContext.current
    val evaluator = remember { OfferEvaluator() }

    var currentScreen by remember { mutableStateOf(AppScreen.HOME) }
    var savedThresholds by remember { mutableStateOf(ThresholdStore.load(context)) }

    Scaffold { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "DoorDash, Uber & Lyft Offer Evaluator",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (currentScreen == AppScreen.HOME) {
                    Button(
                        onClick = { currentScreen = AppScreen.HOME },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Home")
                    }
                    OutlinedButton(
                        onClick = { currentScreen = AppScreen.DOORDASH_SETTINGS },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("DoorDash Settings")
                    }
                } else {
                    OutlinedButton(
                        onClick = { currentScreen = AppScreen.HOME },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Home")
                    }
                    Button(
                        onClick = { currentScreen = AppScreen.DOORDASH_SETTINGS },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("DoorDash Settings")
                    }
                }
            }

            if (currentScreen == AppScreen.DOORDASH_SETTINGS) {
                DoorDashSettingsScreen(
                    context = context,
                    savedThresholds = savedThresholds,
                    onThresholdsUpdated = { savedThresholds = it },
                    onBackHome = { currentScreen = AppScreen.HOME }
                )
            } else {
                HomeDashboardScreen(
                    context = context,
                    evaluator = evaluator,
                    savedThresholds = savedThresholds,
                    onThresholdsUpdated = { savedThresholds = it },
                    onOpenDoorDashSettings = { currentScreen = AppScreen.DOORDASH_SETTINGS }
                )
            }
        }
    }
}

@Composable
private fun DoorDashSettingsScreen(
    context: Context,
    savedThresholds: OfferThresholds,
    onThresholdsUpdated: (OfferThresholds) -> Unit,
    onBackHome: () -> Unit
) {
    var minPayoutText by remember(savedThresholds) {
        mutableStateOf(formatDecimal(savedThresholds.doorDashMinOfferPayout))
    }
    var ddMileText by remember(savedThresholds) {
        mutableStateOf(formatDecimal(savedThresholds.doorDashMinPerMile))
    }
    var ddHourText by remember(savedThresholds) {
        mutableStateOf(formatDecimal(savedThresholds.doorDashMinPerHour))
    }
    var geminiKeyText by remember(savedThresholds) {
        mutableStateOf(savedThresholds.geminiApiKey)
    }
    var autoTapEnabled by remember(savedThresholds) {
        mutableStateOf(savedThresholds.autoTapPinEnabled)
    }
    val isAccessibilityOn = PinAutoTapAccessibilityService.isEnabled(context)
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val previewPayout = parseCurrencyInput(minPayoutText) ?: savedThresholds.doorDashMinOfferPayout

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "DoorDash Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = "Minimum Offer Payout (per order)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            OutlinedTextField(
                value = minPayoutText,
                onValueChange = { minPayoutText = it },
                label = { Text("DoorDash Minimum Offer Payout ($)") },
                placeholder = { Text("8.00") },
                supportingText = {
                    Text("Default: $8.00 • Supports cents (e.g. 8.50)")
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Stacked / Multiple Order Minimums:",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text("• 1 order: ≥ $${formatDecimal(previewPayout)}")
                    Text("• 2 orders combined: ≥ $${formatDecimal(previewPayout * 2)}")
                    Text("• 3 orders combined: ≥ $${formatDecimal(previewPayout * 3)}")
                    Text(
                        text = "Any offer below its combined minimum will display NOT WORTH IT.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            Text(
                text = "DoorDash Rate Thresholds",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = ddMileText,
                    onValueChange = { ddMileText = it },
                    label = { Text("Min $/Mile") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = ddHourText,
                    onValueChange = { ddHourText = it },
                    label = { Text("Min $/Hour") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            Text(
                text = "Destination AI (Google AI Studio + Aerial Photo)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            OutlinedTextField(
                value = geminiKeyText,
                onValueChange = { geminiKeyText = it },
                label = { Text("Google AI Studio (Gemini) API Key") },
                placeholder = { Text("Paste key from aistudio.google.com") },
                supportingText = {
                    Text("Saved privately on your phone only. Enables AI Google Search + Satellite rooftop check.")
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-Tap Delivery Pin",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (isAccessibilityOn) {
                            "Accessibility Service: Active ✓"
                        } else {
                            "Requires Accessibility permission"
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(
                    checked = autoTapEnabled,
                    onCheckedChange = { checked ->
                        autoTapEnabled = checked
                        val updated = savedThresholds.copy(autoTapPinEnabled = checked)
                        ThresholdStore.save(context, updated)
                        onThresholdsUpdated(updated)
                    }
                )
            }

            if (!isAccessibilityOn) {
                OutlinedButton(
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Enable Accessibility for Auto-Tap")
                }
                Text(
                    text = "Samsung One UI tip: If Offer Evaluator is grayed out in Accessibility, open Settings → Apps → Offer Evaluator → ⋮ (top right) → Allow restricted settings.",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val minPay = parseCurrencyInput(minPayoutText)
                        val ddMi = parseCurrencyInput(ddMileText)
                        val ddHr = parseCurrencyInput(ddHourText)
                        if (minPay != null && ddMi != null && ddHr != null &&
                            minPay >= 0.0 && ddMi > 0.0 && ddHr > 0.0
                        ) {
                            val updated = savedThresholds.copy(
                                doorDashMinOfferPayout = minPay,
                                doorDashMinPerMile = ddMi,
                                doorDashMinPerHour = ddHr,
                                geminiApiKey = geminiKeyText.trim(),
                                autoTapPinEnabled = autoTapEnabled
                            )
                            ThresholdStore.save(context, updated)
                            onThresholdsUpdated(updated)
                            minPayoutText = formatDecimal(minPay)
                            ddMileText = formatDecimal(ddMi)
                            ddHourText = formatDecimal(ddHr)
                            geminiKeyText = updated.geminiApiKey
                            statusMessage = "DoorDash settings saved ✓ (active immediately)"
                        } else {
                            statusMessage = "Please enter valid dollar-and-cent values."
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save DoorDash Settings")
                }

                OutlinedButton(
                    onClick = {
                        val updated = savedThresholds.copy(
                            doorDashMinOfferPayout = OfferEvaluator.DOORDASH_MIN_OFFER_PAYOUT,
                            doorDashMinPerMile = OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_MILE,
                            doorDashMinPerHour = OfferEvaluator.DOORDASH_MIN_DOLLARS_PER_HOUR
                        )
                        ThresholdStore.save(context, updated)
                        onThresholdsUpdated(updated)
                        minPayoutText = formatDecimal(updated.doorDashMinOfferPayout)
                        ddMileText = formatDecimal(updated.doorDashMinPerMile)
                        ddHourText = formatDecimal(updated.doorDashMinPerHour)
                        statusMessage = "DoorDash reset to defaults ($8.00 / $1.50 / $22.00) ✓"
                    }
                ) {
                    Text("Reset")
                }
            }

            statusMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            OutlinedButton(
                onClick = onBackHome,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Back to Home")
            }
        }
    }
}

@Composable
private fun HomeDashboardScreen(
    context: Context,
    evaluator: OfferEvaluator,
    savedThresholds: OfferThresholds,
    onThresholdsUpdated: (OfferThresholds) -> Unit,
    onOpenDoorDashSettings: () -> Unit
) {
    var uberMileText by remember(savedThresholds) {
        mutableStateOf(formatDecimal(savedThresholds.uberMinPerMile))
    }
    var uberHourText by remember(savedThresholds) {
        mutableStateOf(formatDecimal(savedThresholds.uberMinPerHour))
    }
    var lyftMileText by remember(savedThresholds) {
        mutableStateOf(formatDecimal(savedThresholds.lyftMinPerMile))
    }
    var lyftHourText by remember(savedThresholds) {
        mutableStateOf(formatDecimal(savedThresholds.lyftMinPerHour))
    }
    var rideshareStatusMsg by remember { mutableStateOf<String?>(null) }

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var sampleResult by remember { mutableStateOf<OfferResult?>(null) }

    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        hasOverlayPermission = Settings.canDrawOverlays(context)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { activityResult ->
        val data = activityResult.data
        if (activityResult.resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(context, OfferOverlayService::class.java).apply {
                action = OfferOverlayService.ACTION_START
                putExtra(OfferOverlayService.EXTRA_RESULT_CODE, activityResult.resultCode)
                putExtra(OfferOverlayService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }

    val aiStatus = if (savedThresholds.geminiApiKey.isNotBlank()) "Enabled ✓" else "Not set (tap DoorDash Settings)"
    Text(
        text = "Active Rules:\n" +
            "• DoorDash: ≥ $${formatDecimal(savedThresholds.doorDashMinOfferPayout)}/order (2× = $${formatDecimal(savedThresholds.doorDashMinOfferPayout * 2)}) • ≥ $${formatDecimal(savedThresholds.doorDashMinPerMile)}/mi • ≥ $${formatDecimal(savedThresholds.doorDashMinPerHour)}/hr\n" +
            "• Uber Black: ≥ $${formatDecimal(savedThresholds.uberMinPerMile)}/mi • ≥ $${formatDecimal(savedThresholds.uberMinPerHour)}/hr\n" +
            "• Lyft SUV: ≥ $${formatDecimal(savedThresholds.lyftMinPerMile)}/mi • ≥ $${formatDecimal(savedThresholds.lyftMinPerHour)}/hr\n" +
            "• Destination AI: $aiStatus",
        style = MaterialTheme.typography.bodyMedium
    )

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("1. Permissions & Overlay", fontWeight = FontWeight.Bold)

            Button(
                onClick = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                    overlayPermissionLauncher.launch(intent)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (hasOverlayPermission) {
                        "Overlay Permission Granted ✓"
                    } else {
                        "Grant Floating Overlay Permission"
                    }
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                Button(
                    onClick = {
                        notificationPermissionLauncher.launch(
                            Manifest.permission.POST_NOTIFICATIONS
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Grant Notification Permission")
                }
            }

            Button(
                onClick = {
                    val projectionManager =
                        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
                },
                enabled = hasOverlayPermission && hasNotificationPermission,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Start Floating Overlay & Auto-Scan")
            }

            OutlinedButton(
                onClick = {
                    context.stopService(Intent(context, OfferOverlayService::class.java))
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Stop Overlay Service")
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("2. DoorDash & Uber Black", fontWeight = FontWeight.Bold)

            OutlinedButton(
                onClick = onOpenDoorDashSettings,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Configure DoorDash Settings & Gemini AI →")
            }

            Text("Uber Black Minimums", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = uberMileText,
                    onValueChange = { uberMileText = it },
                    label = { Text("Min $/Mile") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = uberHourText,
                    onValueChange = { uberHourText = it },
                    label = { Text("Min $/Hour") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            Button(
                onClick = {
                    val ubMi = parseCurrencyInput(uberMileText)
                    val ubHr = parseCurrencyInput(uberHourText)
                    if (ubMi != null && ubHr != null && ubMi > 0.0 && ubHr > 0.0) {
                        val updated = savedThresholds.copy(
                            uberMinPerMile = ubMi,
                            uberMinPerHour = ubHr
                        )
                        ThresholdStore.save(context, updated)
                        onThresholdsUpdated(updated)
                        uberMileText = formatDecimal(ubMi)
                        uberHourText = formatDecimal(ubHr)
                        rideshareStatusMsg = "Uber Black thresholds saved ✓"
                    } else {
                        rideshareStatusMsg = "Please enter valid Uber numbers greater than 0."
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Save Uber Black")
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("3. Lyft SUV Settings", fontWeight = FontWeight.Bold)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = lyftMileText,
                    onValueChange = { lyftMileText = it },
                    label = { Text("Min $/Mile") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = lyftHourText,
                    onValueChange = { lyftHourText = it },
                    label = { Text("Min $/Hour") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val lyMi = parseCurrencyInput(lyftMileText)
                        val lyHr = parseCurrencyInput(lyftHourText)
                        if (lyMi != null && lyHr != null && lyMi > 0.0 && lyHr > 0.0) {
                            val updated = savedThresholds.copy(
                                lyftMinPerMile = lyMi,
                                lyftMinPerHour = lyHr
                            )
                            ThresholdStore.save(context, updated)
                            onThresholdsUpdated(updated)
                            lyftMileText = formatDecimal(lyMi)
                            lyftHourText = formatDecimal(lyHr)
                            rideshareStatusMsg = "Lyft SUV thresholds saved ✓"
                        } else {
                            rideshareStatusMsg = "Please enter valid Lyft SUV numbers greater than 0."
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save Lyft SUV")
                }
                OutlinedButton(
                    onClick = {
                        val defaults = ThresholdStore.reset(context)
                        onThresholdsUpdated(defaults)
                        uberMileText = formatDecimal(defaults.uberMinPerMile)
                        uberHourText = formatDecimal(defaults.uberMinPerHour)
                        lyftMileText = formatDecimal(defaults.lyftMinPerMile)
                        lyftHourText = formatDecimal(defaults.lyftMinPerHour)
                        rideshareStatusMsg = "All thresholds reset to defaults ✓"
                    }
                ) {
                    Text("Reset All")
                }
            }

            rideshareStatusMsg?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("4. Local OCR Evaluator Self-Test", fontWeight = FontWeight.Bold)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        sampleResult = evaluator.evaluate(
                            """
                            DoorDash
                            $7.50 incl. tips
                            2 stops (3.5 mi) • 15 min
                            Customer dropoff
                            Accept
                            """.trimIndent(),
                            savedThresholds
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("1 Order ($7.50)")
                }

                OutlinedButton(
                    onClick = {
                        sampleResult = evaluator.evaluate(
                            """
                            DoorDash
                            $14.50 incl. tips
                            4 stops (6.0 mi) • 25 min
                            Multiple dropoffs (2 stops)
                            Accept
                            """.trimIndent(),
                            savedThresholds
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("2 Orders ($14.50)")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        sampleResult = evaluator.evaluate(
                            """
                            Uber Black
                            $42.00
                            Pickup: 6 min (2.1 mi)
                            Trip: 28 min (12.4 mi)
                            Dropoff: Downtown Airport
                            """.trimIndent(),
                            savedThresholds
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Uber ($42.00)")
                }

                OutlinedButton(
                    onClick = {
                        sampleResult = evaluator.evaluate(
                            """
                            $44.03 Incl. $7.34 bonus
                            $82.55/hr est. rate for this ride
                            7 min • 2.7 mi
                            S 14th St & S Greenbrier, Alexandria
                            25 min • 8.3 mi
                            9th St NW & I, DC
                            Maurice
                            Verified ★ 4.9 Black SUV
                            Accept
                            """.trimIndent(),
                            savedThresholds
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Lyft ($44.03)")
                }
            }

            sampleResult?.let { res ->
                Spacer(modifier = Modifier.height(4.dp))
                val bg = when (res.status) {
                    EvaluationStatus.WORTH_IT -> Color(0xFF1B5E20)
                    EvaluationStatus.NOT_WORTH_IT -> Color(0xFFB71C1C)
                    EvaluationStatus.UNABLE_TO_EVALUATE -> Color(0xFF424242)
                }
                val titleSuffix = if (res.app == RideshareApp.DOORDASH && res.orderCount > 1) {
                    " (${res.orderCount} orders)"
                } else ""
                Card(
                    colors = CardDefaults.cardColors(containerColor = bg),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "${res.status} (${res.app.displayName}$titleSuffix)",
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${res.formattedPayout()} • ${res.formattedMiles()} • ${res.formattedMinutes()}",
                            color = Color.White
                        )
                        Text(
                            text = "${res.formattedDollarsPerMile()} | ${res.formattedDollarsPerHour()}",
                            color = Color.White
                        )
                        res.failedThresholds.forEach {
                            Text("• $it", color = Color(0xFFFFCDD2))
                        }
                        res.errorMessage?.let {
                            Text(it, color = Color(0xFFE0E0E0))
                        }
                    }
                }
            }
        }
    }
}

private fun parseCurrencyInput(raw: String): Double? {
    val cleaned = raw.replace("$", "").replace(",", "").trim()
    val parsed = cleaned.toDoubleOrNull() ?: return null
    return BigDecimal.valueOf(parsed).setScale(2, RoundingMode.HALF_UP).toDouble()
}

private fun formatDecimal(value: Double): String = String.format(Locale.US, "%.2f", value)
