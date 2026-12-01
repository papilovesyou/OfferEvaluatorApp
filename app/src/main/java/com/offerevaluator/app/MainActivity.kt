package com.offerevaluator.app

import android.app.Activity
import android.Manifest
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.offerevaluator.app.evaluator.EvaluationStatus
import com.offerevaluator.app.evaluator.OfferEvaluator
import com.offerevaluator.app.evaluator.OfferResult
import com.offerevaluator.app.overlay.OfferOverlayService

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
                text = "DoorDash & Uber Black Offer Evaluator",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = "Thresholds:\n" +
                    "• DoorDash: ≥ $1.50/mi AND ≥ $22.00/hr\n" +
                    "• Uber Black: ≥ $2.50/mi AND ≥ $45.00/hr",
                style = MaterialTheme.typography.bodyMedium
            )

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("1. Permissions", fontWeight = FontWeight.Bold)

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
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("2. Local OCR Evaluator Self-Test", fontWeight = FontWeight.Bold)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                sampleResult = evaluator.evaluate(
                                    """
                                    DoorDash
                                    $14.50
                                    Delivery • 2 items
                                    6.2 mi
                                    24 min
                                    Accept
                                    """.trimIndent()
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test DoorDash")
                        }

                        OutlinedButton(
                            onClick = {
                                sampleResult = evaluator.evaluate(
                                    """
                                    Uber Black
                                    $42.00
                                    Pickup: 6 min (2.1 mi)
                                    Trip: 28 min (12.4 mi)
                                    Dropoff: Downtown Airport
                                    """.trimIndent()
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test Uber Black")
                        }
                    }

                    sampleResult?.let { res ->
                        Spacer(modifier = Modifier.height(4.dp))
                        val bg = when (res.status) {
                            EvaluationStatus.WORTH_IT -> Color(0xFF1B5E20)
                            EvaluationStatus.NOT_WORTH_IT -> Color(0xFFB71C1C)
                            EvaluationStatus.UNABLE_TO_EVALUATE -> Color(0xFF424242)
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = bg),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = "${res.status} (${res.app.displayName})",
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
    }
}
