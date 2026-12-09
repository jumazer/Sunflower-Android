package com.example.sunflower

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var bleManager: BleManager

    private data class Jog(val servoId: Int, val positive: Boolean)

    private var status by mutableStateOf("Disconnected")
    private var positionsSynced by mutableStateOf(false)
    private var manualMode by mutableStateOf(false)   // firmware Mode: false = auto tracker, true = app steers
    private var activeJog by mutableStateOf<Jog?>(null)

    // Servo angles in degrees (firmware Servo A = pan/H1, Servo B = tilt/H2).
    private var h1Position by mutableStateOf(0)
    private var h2Position by mutableStateOf(0)

    // Null means no valid measurement is currently available.
    // Firmware units: mV, mA, mW; photodiodes and battery are in mV.
    private var solarMeasurements by mutableStateOf<FloatArray?>(null)
    private var photodiodeMeasurements by mutableStateOf<FloatArray?>(null)
    private var batteryVoltage by mutableStateOf<Float?>(null)

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (permissions.all { results[it] == true }) bleManager.startScan()
        else status = "Bluetooth permissions denied"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bleManager = BleManager(
            context = this,
            onStatusChanged = { newStatus ->
                status = newStatus
                if (newStatus != "Connected - Services discovered") {
                    positionsSynced = false
                    activeJog = null
                    manualMode = false   // firmware returns to auto on disconnect
                    solarMeasurements = null
                    photodiodeMeasurements = null
                    batteryVoltage = null
                }
            },
            onPositionsReceived = { h1, h2 ->
                h1Position = h1
                h2Position = h2
                positionsSynced = true
            },
            onSolarReceived = { values -> solarMeasurements = values },
            onPhotodiodesReceived = { values -> photodiodeMeasurements = values },
            onBatteryReceived = { mv -> batteryVoltage = mv },
            onServoWriteResult = { servoId, angle, success ->
                if (success) {
                    when (servoId) {
                        0 -> h1Position = angle
                        1 -> h2Position = angle
                    }
                } else {
                    Toast.makeText(this, "Command submission failed", Toast.LENGTH_SHORT).show()
                }
            },
            onModeWriteResult = { manual, success ->
                if (success) {
                    manualMode = manual
                } else {
                    Toast.makeText(this, "Mode change failed", Toast.LENGTH_SHORT).show()
                }
            }
        )

        setContent {
            val connected = status == "Connected - Services discovered" && positionsSynced
            val controlsEnabled = connected && manualMode

            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize()
                            .verticalScroll(rememberScrollState()).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("Sunflower", style = MaterialTheme.typography.headlineLarge)
                        Spacer(Modifier.height(16.dp))
                        Text(status)
                        Spacer(Modifier.height(16.dp))

                        Button(
                            onClick = { findSunflower() },
                            enabled = status == "Disconnected" || status.contains("failed") ||
                                    status.contains("denied") || status == "Bluetooth unavailable"
                        ) { Text("Find Sunflower") }

                        Button(
                            onClick = {
                                endJog()
                                positionsSynced = false
                                bleManager.disconnect()
                            },
                            enabled = status != "Disconnected"
                        ) { Text("Disconnect") }

                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(16.dp))

                        Text("Manual Control", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (manualMode) "Manual" else "Auto (tracking light)")
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = manualMode,
                                onCheckedChange = { on ->
                                    if (!bleManager.setMode(on)) {
                                        Toast.makeText(this@MainActivity, "Mode change failed",
                                            Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = connected && activeJog == null
                            )
                        }
                        Text("Press and hold an arrow to move; release to stop.",
                            style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(12.dp))

                        // Direction mapping matches the mechanism: up/right = angle up.
                        JogButton("↑", "Tilt up", Jog(1, true), controlsEnabled)
                        Spacer(Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            JogButton("←", "Pan left", Jog(0, false), controlsEnabled)
                            Spacer(Modifier.width(48.dp))
                            JogButton("→", "Pan right", Jog(0, true), controlsEnabled)
                        }
                        Spacer(Modifier.height(8.dp))
                        JogButton("↓", "Tilt down", Jog(1, false), controlsEnabled)

                        Spacer(Modifier.height(12.dp))
                        if (positionsSynced) {
                            Text("Pan (H1): $h1Position°")
                            Text("Tilt (H2): $h2Position°")
                        } else {
                            Text("Pan (H1): Unknown")
                            Text("Tilt (H2): Unknown")
                        }
                        if (activeJog != null) Text("Moving...")

                        Spacer(Modifier.height(20.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(16.dp))

                        Text("Battery", style = MaterialTheme.typography.titleLarge)
                        MeasurementRow("Battery voltage", formatValue(batteryVoltage, "mV"))
                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(16.dp))

                        Text("Solar Measurements", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        MeasurementRow("Voltage", formatValue(solarMeasurements?.getOrNull(0), "mV"))
                        MeasurementRow("Current", formatValue(solarMeasurements?.getOrNull(1), "mA"))
                        MeasurementRow("Power", formatValue(solarMeasurements?.getOrNull(2), "mW"))
                        // One-hour projection at the latest measured power, not integrated energy.
                        MeasurementRow("Estimated energy in 1 hour",
                            formatValue(solarMeasurements?.getOrNull(2), "mWh"))

                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(16.dp))
                        Text("Photodiode Measurements", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        for (i in 0 until 4) {
                            MeasurementRow("Photodiode ${i + 1}",
                                formatValue(photodiodeMeasurements?.getOrNull(i), "mV"))
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }

    @Composable
    private fun JogButton(label: String, description: String, jog: Jog, controlsEnabled: Boolean) {
        val pressed = activeJog == jog
        // The currently held button stays enabled through recomposition so its
        // pointer handler is not cancelled simply because movement started.
        val enabled = controlsEnabled && (activeJog == null || pressed)
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.size(80.dp, 60.dp)
                .semantics {
                    role = Role.Button
                    contentDescription = description
                }
                .pointerInput(jog, enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures(onPress = {
                        if (beginJog(jog)) {
                            try {
                                tryAwaitRelease()
                            } finally {
                                // Release, cancelled gesture, or removed composable.
                                endJog(jog)
                            }
                        }
                    })
                },
            shape = MaterialTheme.shapes.large,
            color = when {
                pressed -> colors.primaryContainer
                enabled -> colors.primary
                else -> colors.surfaceVariant
            },
            contentColor = when {
                pressed -> colors.onPrimaryContainer
                enabled -> colors.onPrimary
                else -> colors.onSurfaceVariant
            }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(label, style = MaterialTheme.typography.headlineSmall)
            }
        }
    }

    private fun beginJog(jog: Jog): Boolean {
        if (activeJog != null || !positionsSynced || !manualMode ||
            status != "Connected - Services discovered") return false
        if (!bleManager.startJog(jog.servoId, jog.positive)) return false
        activeJog = jog
        return true
    }

    private fun endJog(expected: Jog? = null) {
        val jog = activeJog ?: return
        if (expected != null && expected != jog) return
        activeJog = null
        bleManager.stopJog(jog.servoId)
    }

    @Composable
    private fun MeasurementRow(label: String, value: String) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label)
            Text(value)
        }
    }

    private fun formatValue(value: Float?, unit: String): String {
        if (value == null || !value.isFinite()) return "-- $unit"
        return String.format(Locale.US, "%.2f %s", value, unit)
    }

    private fun findSunflower() {
        positionsSynced = false
        val permissionsGranted = permissions.all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
        if (permissionsGranted) bleManager.startScan()
        else permissionLauncher.launch(permissions)
    }

    override fun onPause() {
        if (::bleManager.isInitialized) endJog()
        super.onPause()
    }

    override fun onDestroy() {
        if (::bleManager.isInitialized) bleManager.close()
        super.onDestroy()
    }
}
