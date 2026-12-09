package com.example.sunflower

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

@SuppressLint("MissingPermission")
class BleManager(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit,
    private val onPositionsReceived: (Int, Int) -> Unit,
    private val onSolarReceived: (FloatArray?) -> Unit,
    private val onPhotodiodesReceived: (FloatArray?) -> Unit,
    private val onBatteryReceived: (Float?) -> Unit,
    private val onServoWriteResult: (Int, Int, Boolean) -> Unit,
    private val onModeWriteResult: (Boolean, Boolean) -> Unit   // (manual, success)
) {
    companion object {
        // Hold-to-move: while an arrow is held, the target angle steps by
        // JOG_STEP_DEG every JOG_INTERVAL_MS. Release simply stops stepping;
        // the firmware ramps to the last target, so no STOP command is needed.
        private const val JOG_INTERVAL_MS = 100L
        private const val JOG_STEP_DEG = 3
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter
    private val handler = Handler(Looper.getMainLooper())

    private var bluetoothGatt: BluetoothGatt? = null
    private var scanning = false
    private var positionsSynced = false
    private var syncedPan = 0                   // Servo A angle, held while Servo B is being read
    private val angles = intArrayOf(90, 90)     // last known target angle per servo (0 = pan, 1 = tilt)

    // Sunflower Control service: must match Firmware/firmware/config/btconf/gatt_configuration.btconf
    private val serviceUuid = UUID.fromString("3cdac709-8c5f-4076-b4a3-1ab13fa4a390")
    private val servoAUuid = UUID.fromString("bb72f181-1f2d-4205-8edf-776ffd522cf4")      // pan,  u8 deg 0-180, R/W
    private val servoBUuid = UUID.fromString("0c8fd32b-3e6f-49e1-b855-405d6a1c376e")      // tilt, u8 deg 0-180, R/W
    private val modeUuid = UUID.fromString("e8420e6b-46e9-46ce-9bdd-bf2979cd871f")        // u8 0 = auto, 1 = manual, R/W
    private val solarUuid = UUID.fromString("5c6dbda8-3fa5-437c-9f24-132d3069e5d9")       // 3 x f32: mV, mA, mW, R
    private val photodiodesUuid = UUID.fromString("dde2068c-516c-4580-8ec3-2fb67929e372") // 4 x f32: mV, R
    private val batteryUuid = UUID.fromString("205f066d-5d7d-4d8a-9929-e7eef2a62cf5")     // 1 x f32: mV, R

    private data class ServoCommand(val id: Int, val angle: Int)   // id 0 = Servo A (pan), 1 = Servo B (tilt)
    private data class Jog(val id: Int, val positive: Boolean)

    // All GATT scheduling and UI callbacks run on the main thread.
    // Only one operation may be outstanding until its callback arrives.
    private var activeRead: UUID? = null
    private var activeWrite: ServoCommand? = null
    private var pendingWrite: ServoCommand? = null
    private var pendingMode: Boolean? = null       // manual switch value waiting to be written
    private var activeModeWrite: Boolean? = null   // Mode write in flight
    private var nextTelemetryRead: UUID? = null
    private var heldJog: Jog? = null               // arrow currently held, null when released

    // Telemetry cycle (1 s): Servo A -> Servo B -> solar -> photodiodes -> battery.
    // Re-reading the servo angles keeps the display live while the tracker steers.
    private val telemetryTask = Runnable {
        if (positionsSynced && bluetoothGatt != null) {
            nextTelemetryRead = servoAUuid
            processNextOperation()
        }
    }

    // While an arrow is held: step the target and queue a write. At most one
    // unsent write is kept, so the queue never builds a backlog.
    private val jogTask = object : Runnable {
        override fun run() {
            val jog = heldJog ?: return
            if (!positionsSynced || bluetoothGatt == null) return
            if (pendingWrite == null && activeWrite == null) {
                val step = if (jog.positive) JOG_STEP_DEG else -JOG_STEP_DEG
                val target = (angles[jog.id] + step).coerceIn(0, 180)
                if (target != angles[jog.id]) {
                    angles[jog.id] = target
                    pendingWrite = ServoCommand(jog.id, target)
                    processNextOperation()
                }
            }
            handler.postDelayed(this, JOG_INTERVAL_MS)
        }
    }

    // A missing GATT callback must not leave the queue permanently blocked.
    private val operationTimeout = Runnable {
        if (bluetoothGatt != null) {
            Log.e("SunflowerBLE", "GATT operation timed out")
            releaseConnection("GATT operation failed: timeout")
        }
    }

    private fun updateStatus(status: String) = onStatusChanged(status)

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val deviceName = result.scanRecord?.deviceName ?: result.device.name
            handler.post {
                if (scanning && deviceName == "Sunflower") {
                    stopScan()
                    connect(result.device)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                if (!scanning) return@post
                scanning = false
                updateStatus("Scan failed: $errorCode")
            }
        }
    }

    fun startScan() {
        if (scanning || bluetoothGatt != null) return
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            updateStatus("Bluetooth unavailable")
            return
        }
        positionsSynced = false
        scanning = true
        updateStatus("Searching for Sunflower...")
        scanner.startScan(scanCallback)
    }

    fun stopScan() {
        if (scanning) {
            scanning = false
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        }
    }

    private fun connect(device: BluetoothDevice) {
        positionsSynced = false
        updateStatus("Connecting to Sunflower...")
        bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        if (bluetoothGatt == null) updateStatus("Connection failed")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (gatt !== bluetoothGatt) return@post
                Log.d("SunflowerBLE", "Connection status: $status, state: $newState")
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    updateStatus("Connected - Discovering services")
                    if (!gatt.discoverServices()) releaseConnection("Service discovery failed")
                    else startTimeout()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    releaseConnection("Disconnected")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                if (gatt !== bluetoothGatt) return@post
                handler.removeCallbacks(operationTimeout)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    releaseConnection("Service discovery failed")
                    return@post
                }
                for (service in gatt.services) {
                    Log.d("SunflowerBLE", "Service: ${service.uuid}")
                    for (characteristic in service.characteristics) {
                        Log.d("SunflowerBLE", "Characteristic: ${characteristic.uuid}")
                    }
                }
                updateStatus("Connected - Synchronizing positions")
                if (!startRead(gatt, servoAUuid)) releaseConnection("Position sync failed")
            }
        }

        // Android 13 and newer
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                          value: ByteArray, status: Int) {
            handleRead(gatt, characteristic.uuid, value.copyOf(), status)
        }

        // Older Android versions
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                          status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            handleRead(gatt, characteristic.uuid, characteristic.value?.copyOf() ?: byteArrayOf(), status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                           status: Int) {
            handler.post {
                if (gatt !== bluetoothGatt) return@post
                Log.d("SunflowerBLE", "Write ${characteristic.uuid} status: $status")
                when (characteristic.uuid) {
                    servoAUuid, servoBUuid -> {
                        val command = activeWrite ?: return@post
                        handler.removeCallbacks(operationTimeout)
                        activeWrite = null
                        onServoWriteResult(command.id, command.angle,
                            status == BluetoothGatt.GATT_SUCCESS)
                    }
                    modeUuid -> {
                        val manual = activeModeWrite ?: return@post
                        handler.removeCallbacks(operationTimeout)
                        activeModeWrite = null
                        onModeWriteResult(manual, status == BluetoothGatt.GATT_SUCCESS)
                    }
                    else -> return@post
                }
                processNextOperation()
            }
        }
    }

    private fun startTimeout() {
        handler.removeCallbacks(operationTimeout)
        handler.postDelayed(operationTimeout, 10000L)
    }

    private fun startRead(gatt: BluetoothGatt, uuid: UUID): Boolean {
        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e("SunflowerBLE", "Service not found: $serviceUuid")
            return false
        }
        val characteristic = service.getCharacteristic(uuid)
        if (characteristic == null) {
            Log.e("SunflowerBLE", "Characteristic not found: $uuid")
            return false
        }
        activeRead = uuid
        if (!gatt.readCharacteristic(characteristic)) {
            activeRead = null
            Log.e("SunflowerBLE", "Read request failed: $uuid")
            return false
        }
        startTimeout()
        return true
    }

    private fun handleRead(gatt: BluetoothGatt, uuid: UUID, value: ByteArray, status: Int) {
        handler.post {
            if (gatt !== bluetoothGatt || activeRead != uuid) return@post
            handler.removeCallbacks(operationTimeout)
            activeRead = null

            when (uuid) {
                servoAUuid -> {
                    // Pan angle (1 byte, 0-180). First sync reads Servo B directly;
                    // after that the telemetry chain continues to Servo B.
                    val ok = status == BluetoothGatt.GATT_SUCCESS && value.size == 1
                    if (ok) syncedPan = value[0].toInt() and 0xFF
                    if (!positionsSynced) {
                        if (!ok || !startRead(gatt, servoBUuid)) releaseConnection("Position sync failed")
                        return@post
                    }
                    if (!ok) Log.w("SunflowerBLE", "Pan refresh failed")
                }
                servoBUuid -> {
                    val ok = status == BluetoothGatt.GATT_SUCCESS && value.size == 1
                    if (!ok) {
                        if (!positionsSynced) {
                            releaseConnection("Position sync failed")
                            return@post
                        }
                        Log.w("SunflowerBLE", "Tilt refresh failed")
                    } else {
                        val tilt = value[0].toInt() and 0xFF
                        val firstSync = !positionsSynced
                        positionsSynced = true
                        // Don't overwrite the jog target while an arrow is held.
                        if (heldJog == null && pendingWrite == null && activeWrite == null) {
                            angles[0] = syncedPan
                            angles[1] = tilt
                            onPositionsReceived(syncedPan, tilt)
                        }
                        if (firstSync) {
                            Log.d("SunflowerBLE", "Received angles: pan=$syncedPan, tilt=$tilt")
                            updateStatus("Connected - Services discovered")
                            // Start telemetry immediately after position synchronization.
                            nextTelemetryRead = solarUuid
                        }
                    }
                }
                solarUuid -> onSolarReceived(decodeFloats(value, status, 3))
                photodiodesUuid -> onPhotodiodesReceived(decodeFloats(value, status, 4))
                batteryUuid -> {
                    onBatteryReceived(decodeFloats(value, status, 1)?.getOrNull(0))
                    scheduleTelemetry()
                }
            }
            processNextOperation()
        }
    }

    private fun decodeFloats(value: ByteArray, status: Int, count: Int): FloatArray? {
        if (status != BluetoothGatt.GATT_SUCCESS || value.size != count * 4) return null
        val buffer = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN)
        val result = FloatArray(count) { buffer.float }
        return if (result.all { it.isFinite() }) result else null
    }

    private fun scheduleTelemetry() {
        handler.removeCallbacks(telemetryTask)
        handler.postDelayed(telemetryTask, 1000L)
    }

    // Mode and servo writes take priority over telemetry; reads pause while an arrow is held.
    private fun processNextOperation() {
        val gatt = bluetoothGatt ?: return
        if (!positionsSynced || activeRead != null || activeWrite != null || activeModeWrite != null) return

        // Mode change goes out before any servo move.
        val manual = pendingMode
        if (manual != null) {
            pendingMode = null
            activeModeWrite = manual
            if (writeBytes(gatt, modeUuid, byteArrayOf(if (manual) 1 else 0))) {
                startTimeout()
                return
            }
            activeModeWrite = null
            onModeWriteResult(manual, false)
        }

        val command = pendingWrite
        if (command != null) {
            pendingWrite = null
            activeWrite = command
            val servoUuid = if (command.id == 0) servoAUuid else servoBUuid
            if (writeBytes(gatt, servoUuid, byteArrayOf(command.angle.toByte()))) {
                startTimeout()
                return
            }
            activeWrite = null
            onServoWriteResult(command.id, command.angle, false)
        }
        if (heldJog != null) return

        // Continue the chain even if one read fails to start.
        while (nextTelemetryRead != null) {
            val uuid = nextTelemetryRead ?: break
            nextTelemetryRead = when (uuid) {
                servoAUuid -> servoBUuid
                servoBUuid -> solarUuid
                solarUuid -> photodiodesUuid
                photodiodesUuid -> batteryUuid
                else -> null
            }
            if (startRead(gatt, uuid)) return
            when (uuid) {
                solarUuid -> onSolarReceived(null)
                photodiodesUuid -> onPhotodiodesReceived(null)
                batteryUuid -> {
                    onBatteryReceived(null)
                    scheduleTelemetry()
                }
            }
        }
    }

    // Manual control: target angle 0-180 deg for Servo A (id 0, pan) or Servo B (id 1, tilt).
    fun sendServoCommand(servoId: Int, angle: Int): Boolean {
        if (!positionsSynced || bluetoothGatt == null || heldJog != null ||
            pendingWrite != null || activeWrite != null) return false
        if (servoId !in 0..1 || angle !in 0..180) return false
        angles[servoId] = angle
        pendingWrite = ServoCommand(servoId, angle)
        // Defer processing so the UI can mark its command as pending first.
        handler.post { processNextOperation() }
        return true
    }

    // Press: start stepping servoId up (positive) or down. Fires one step immediately.
    fun startJog(servoId: Int, positive: Boolean): Boolean {
        if (!positionsSynced || bluetoothGatt == null || servoId !in 0..1 || heldJog != null) return false
        heldJog = Jog(servoId, positive)
        handler.removeCallbacks(jogTask)
        handler.post(jogTask)
        return true
    }

    // Release: stop stepping. Any in-flight write finishes; telemetry resumes.
    fun stopJog(servoId: Int) {
        if (heldJog?.id != servoId) return
        heldJog = null
        handler.removeCallbacks(jogTask)
        handler.post { processNextOperation() }
    }

    // Manual switch: true = manual (app steers), false = auto (firmware tracker steers).
    fun setMode(manual: Boolean): Boolean {
        if (!positionsSynced || bluetoothGatt == null) return false
        pendingMode = manual
        handler.post { processNextOperation() }
        return true
    }

    // Write raw bytes to one characteristic of the Sunflower service.
    @Suppress("DEPRECATION")
    private fun writeBytes(gatt: BluetoothGatt, uuid: UUID, data: ByteArray): Boolean {
        val characteristic = gatt.getService(serviceUuid)?.getCharacteristic(uuid) ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(characteristic, data,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.value = data
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun releaseConnection(status: String) {
        handler.removeCallbacks(jogTask)
        handler.removeCallbacks(telemetryTask)
        handler.removeCallbacks(operationTimeout)
        heldJog = null
        positionsSynced = false
        activeRead = null
        activeWrite = null
        pendingWrite = null
        pendingMode = null
        activeModeWrite = null
        nextTelemetryRead = null
        val gatt = bluetoothGatt
        bluetoothGatt = null
        gatt?.disconnect()
        gatt?.close()
        onSolarReceived(null)
        onPhotodiodesReceived(null)
        onBatteryReceived(null)
        updateStatus(status)
    }

    fun disconnect() {
        stopScan()
        releaseConnection("Disconnected")
    }

    fun close() {
        disconnect()
        handler.removeCallbacksAndMessages(null)
    }
}
