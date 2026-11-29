package com.visteon.lunet.bridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

object CarKeyBleConstants {
    // Advertised Device Names for generic iTAG / iSearching fobs
    val TARGET_NAMES = listOf("itag", "isearching", "smart tag", "c-tag")

    // GATT Services & Characteristics
    val SERVICE_VENDOR: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    val CHAR_BUTTON_NOTIFY: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
    val CHAR_COMMAND_WRITE: UUID = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")

    val SERVICE_IMMEDIATE_ALERT: UUID = UUID.fromString("00001802-0000-1000-8000-00805f9b34fb")
    val CHAR_ALERT_LEVEL: UUID = UUID.fromString("00002a06-0000-1000-8000-00805f9b34fb")

    val SERVICE_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val CHAR_BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Button Timing Logic Thresholds (per specification)
    const val BOUNCE_FILTER_MS = 100L
    const val SINGLE_CLICK_WINDOW_MS = 400L
    const val DOUBLE_CLICK_WINDOW_MS = 500L
}

enum class CarKeyConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED
}

enum class CarKeyEvent {
    SINGLE_CLICK,
    DOUBLE_CLICK
}

/**
 * Dedicated Bluetooth Low Energy Manager for the generic iTAG / iSearching key fob tracker.
 *
 * Functions as an automotive 'Car Key':
 * - Connects alongside the Visteon cluster over BLE.
 * - Subscribes to 0xFFE1 button notifications.
 * - Hardware debounce (< 100ms) + Single Click confirmation (400ms) -> Locks/Unlocks car.
 * - Double Click window (100ms - 500ms) -> Triggers buzzer alarm (hardware Immediate Alert + phone sound/vibration simulation).
 * - Reads CR2032 battery level via Battery Service 0x180F.
 */
class CarKeyManager(
    private val context: Context,
    private val onKeyEvent: (event: CarKeyEvent, isLocked: Boolean) -> Unit
) {
    private val tag = "CarKeyManager"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private var activeGatt: BluetoothGatt? = null
    private var alertLevelChar: BluetoothGattCharacteristic? = null
    private var cmdWriteChar: BluetoothGattCharacteristic? = null
    private var isScanning = false

    private val prefs = context.getSharedPreferences("carkey_ble_prefs", Context.MODE_PRIVATE)

    // StateFlows for UI
    private val _connectionState = MutableStateFlow(CarKeyConnectionState.DISCONNECTED)
    val connectionState: StateFlow<CarKeyConnectionState> = _connectionState.asStateFlow()

    private val _isCarLocked = MutableStateFlow(true)
    val isCarLocked: StateFlow<Boolean> = _isCarLocked.asStateFlow()

    private val _batteryLevel = MutableStateFlow<Int?>(null)
    val batteryLevel: StateFlow<Int?> = _batteryLevel.asStateFlow()

    private val _isBuzzerActive = MutableStateFlow(false)
    val isBuzzerActive: StateFlow<Boolean> = _isBuzzerActive.asStateFlow()

    private val _lastActionText = MutableStateFlow("Car Key Standby")
    val lastActionText: StateFlow<String> = _lastActionText.asStateFlow()

    private val _deviceName = MutableStateFlow("Car Key")
    val deviceName: StateFlow<String> = _deviceName.asStateFlow()

    // Button Timing State
    private var lastRawPressTime = 0L
    private var firstPressTime = 0L
    private var pendingSingleClickJob: Job? = null
    private var buzzerJob: Job? = null

    // Phone haptics (brief tap for touch feedback only)
    private val vibrator: Vibrator? get() {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (e: Exception) {
            null
        }
    }

    fun hasBleScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasBleConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun autoConnectIfSaved() {
        if (!hasBleScanPermission() || !hasBleConnectPermission()) {
            Log.w(tag, "Car Key auto-connect deferred: BLE permissions not yet granted")
            return
        }
        val lastMac = prefs.getString("last_carkey_mac", null)
        val adapter = bluetoothAdapter
        if (!lastMac.isNullOrBlank() && adapter != null && adapter.isEnabled) {
            try {
                val device = adapter.getRemoteDevice(lastMac)
                if (device != null) {
                    Log.i(tag, "Attempting direct connect to saved Car Key ($lastMac)")
                    connectToDevice(device)
                    return
                }
            } catch (e: Exception) {
                Log.w(tag, "Could not direct-connect to saved MAC: ${e.message}")
            }
        }
        // Fallback: start scan
        startScan()
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasBleScanPermission()) {
            Log.w(tag, "Car Key startScan skipped: Missing BLUETOOTH_SCAN permission")
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(tag, "Car Key startScan skipped: Bluetooth adapter is off or unavailable")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null || isScanning || _connectionState.value == CarKeyConnectionState.CONNECTED) return

        _connectionState.value = CarKeyConnectionState.SCANNING
        isScanning = true

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)
            .build()

        try {
            scanner.startScan(null, settings, scanCallback)
            Log.i(tag, "Car Key BLE scan initiated")

            // Auto stop scan after 20 seconds
            scope.launch {
                delay(20000)
                if (isScanning && _connectionState.value == CarKeyConnectionState.SCANNING) {
                    stopScan()
                    _connectionState.value = CarKeyConnectionState.DISCONNECTED
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Car Key startScan failed: ${e.message}")
            _connectionState.value = CarKeyConnectionState.DISCONNECTED
            isScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!isScanning) return
        try {
            if (hasBleScanPermission() && bluetoothAdapter?.isEnabled == true) {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            }
        } catch (e: Exception) {
            Log.w(tag, "Error stopping Car Key scan: ${e.message}")
        } finally {
            isScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        stopScan()
        _connectionState.value = CarKeyConnectionState.CONNECTING

        val safeName = try {
            if (hasBleConnectPermission()) device.name else null
        } catch (e: Exception) {
            null
        } ?: "Car Key"

        Log.i(tag, "Connecting to Car Key: $safeName (${device.address})...")
        _deviceName.value = safeName

        // Save last known MAC
        try {
            prefs.edit().putString("last_carkey_mac", device.address).apply()
        } catch (e: Exception) {
            Log.w(tag, "Failed to persist last_carkey_mac: ${e.message}")
        }

        // Clean up prior GATT
        activeGatt?.let { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (e: Exception) {
                Log.w(tag, "Error closing prior Car Key GATT: ${e.message}")
            }
        }
        activeGatt = null

        scope.launch(Dispatchers.Main) {
            delay(150) // Socket stabilization delay
            try {
                activeGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                } else {
                    device.connectGatt(context, false, gattCallback)
                }
            } catch (e: Exception) {
                Log.e(tag, "connectGatt failed for Car Key: ${e.message}")
                _connectionState.value = CarKeyConnectionState.DISCONNECTED
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopScan()
        activeGatt?.let { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (e: Exception) {
                Log.w(tag, "Error closing Car Key gatt: ${e.message}")
            }
        }
        activeGatt = null
        alertLevelChar = null
        cmdWriteChar = null
        _connectionState.value = CarKeyConnectionState.DISCONNECTED
        _batteryLevel.value = null
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            try {
                val device = result?.device ?: return
                val safeDevName = try {
                    if (hasBleConnectPermission()) device.name else null
                } catch (e: Exception) {
                    null
                }
                val name = (result.scanRecord?.deviceName ?: safeDevName ?: "").lowercase()

                val hasVendorService = result.scanRecord?.serviceUuids?.any {
                    it.uuid == CarKeyBleConstants.SERVICE_VENDOR || it.uuid == CarKeyBleConstants.SERVICE_IMMEDIATE_ALERT
                } == true

                val savedMac = prefs.getString("last_carkey_mac", null)
                val matchesMac = savedMac != null && device.address.equals(savedMac, ignoreCase = true)
                val matchesName = CarKeyBleConstants.TARGET_NAMES.any { name.contains(it) }

                if (matchesName || hasVendorService || matchesMac) {
                    Log.i(tag, "Discovered target Car Key: '$name' (${device.address})")
                    connectToDevice(device)
                }
            } catch (e: Exception) {
                Log.w(tag, "Error in Car Key onScanResult: ${e.message}")
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(tag, "Car Key scan failed: $errorCode")
            isScanning = false
            _connectionState.value = CarKeyConnectionState.DISCONNECTED
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.d(tag, "CarKey onConnectionStateChange: status=$status, newState=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                Log.w(tag, "CarKey GATT error $status, closing handle")
                try {
                    gatt.close()
                } catch (e: Exception) {
                    // ignore
                }
                if (activeGatt == gatt) activeGatt = null
                _connectionState.value = CarKeyConnectionState.DISCONNECTED
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _connectionState.value = CarKeyConnectionState.CONNECTED
                _lastActionText.value = "Car Key Connected"
                Log.i(tag, "Connected to Car Key fob. Waiting 400ms stabilization delay before discoverServices...")
                scope.launch {
                    delay(400) // 300ms - 500ms stabilization delay per spec
                    gatt.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(tag, "Car Key disconnected")
                try {
                    gatt.close()
                } catch (e: Exception) {
                    Log.w(tag, "Error closing gatt: ${e.message}")
                }
                if (activeGatt == gatt) activeGatt = null
                alertLevelChar = null
                cmdWriteChar = null
                _connectionState.value = CarKeyConnectionState.DISCONNECTED
                _lastActionText.value = "Car Key Disconnected"
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(tag, "CarKey service discovery failed: $status")
                return
            }

            Log.i(tag, "Car Key services discovered successfully (${gatt.services.size} services)")

            // 1. Direct standard service & characteristic lookup (Immediate Alert 0x1802 -> 0x2A06)
            val alertService = gatt.getService(CarKeyBleConstants.SERVICE_IMMEDIATE_ALERT)
                ?: gatt.services.find { it.uuid.toString().contains("1802", ignoreCase = true) }
            alertLevelChar = alertService?.getCharacteristic(CarKeyBleConstants.CHAR_ALERT_LEVEL)
                ?: alertService?.characteristics?.find { it.uuid.toString().contains("2a06", ignoreCase = true) }

            Log.i(tag, "Immediate Alert Service 0x1802: ${alertService?.uuid}, Alert Level Char 0x2A06: ${alertLevelChar?.uuid}")

            val vendorService = gatt.getService(CarKeyBleConstants.SERVICE_VENDOR)
                ?: gatt.services.find { it.uuid.toString().contains("ffe0", ignoreCase = true) }
            cmdWriteChar = vendorService?.getCharacteristic(CarKeyBleConstants.CHAR_COMMAND_WRITE)
                ?: vendorService?.characteristics?.find { it.uuid.toString().contains("ffe2", ignoreCase = true) }

            var buttonChar = vendorService?.getCharacteristic(CarKeyBleConstants.CHAR_BUTTON_NOTIFY)
                ?: vendorService?.characteristics?.find { it.uuid.toString().contains("ffe1", ignoreCase = true) }

            val battService = gatt.getService(CarKeyBleConstants.SERVICE_BATTERY)
                ?: gatt.services.find { it.uuid.toString().contains("180f", ignoreCase = true) }
            var batteryChar = battService?.getCharacteristic(CarKeyBleConstants.CHAR_BATTERY_LEVEL)
                ?: battService?.characteristics?.find { it.uuid.toString().contains("2a19", ignoreCase = true) }

            // Secondary search if direct UUID lookups did not match
            if (alertLevelChar == null || buttonChar == null) {
                for (service in gatt.services) {
                    val sUuid = service.uuid.toString().lowercase()
                    for (char in service.characteristics) {
                        val cUuid = char.uuid.toString().lowercase()
                        if (alertLevelChar == null && cUuid.contains("2a06")) {
                            alertLevelChar = char
                            Log.i(tag, "Discovered Alert Level Char: ${char.uuid}")
                        }
                        if (cmdWriteChar == null && cUuid.contains("ffe2")) {
                            cmdWriteChar = char
                            Log.i(tag, "Discovered Vendor Command Char: ${char.uuid}")
                        }
                        if (buttonChar == null && cUuid.contains("ffe1")) {
                            buttonChar = char
                            Log.i(tag, "Discovered Button Notify Char: ${char.uuid}")
                        }
                        if (batteryChar == null && cUuid.contains("2a19")) {
                            batteryChar = char
                            Log.i(tag, "Discovered Battery Level Char: ${char.uuid}")
                        }
                    }
                }
            }

            // 1. Enable CCCD notifications on 0xFFE1 Button Notify
            buttonChar?.let { bChar ->
                gatt.setCharacteristicNotification(bChar, true)
                val descriptor = bChar.getDescriptor(CarKeyBleConstants.CCCD_UUID)
                if (descriptor != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(descriptor)
                    }
                    Log.i(tag, "Enabled CCCD notifications on Car Key button 0xFFE1")
                }
            }

            // 2. Read initial Battery Level
            batteryChar?.let { bChar ->
                scope.launch {
                    delay(300)
                    gatt.readCharacteristic(bChar)
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            Log.i(tag, "onCharacteristicWrite [${characteristic.uuid}]: status=$status (SUCCESS=${status == BluetoothGatt.GATT_SUCCESS})")
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == CarKeyBleConstants.CHAR_BUTTON_NOTIFY) {
                @Suppress("DEPRECATION")
                val value = characteristic.value
                handleButtonNotification(value)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == CarKeyBleConstants.CHAR_BUTTON_NOTIFY) {
                handleButtonNotification(value)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == CarKeyBleConstants.CHAR_BATTERY_LEVEL) {
                @Suppress("DEPRECATION")
                val data = characteristic.value
                if (data != null && data.isNotEmpty()) {
                    val pct = data[0].toInt() and 0xFF
                    _batteryLevel.value = pct.coerceIn(0, 100)
                    Log.i(tag, "Car Key Battery Level: $pct%")
                }
            }
        }
    }

    /**
     * Physical Button Event Handler
     *
     * Flow per specification:
     * 1. Check contact bounce: drop packet if < 100 ms from last packet.
     * 2. If a pending click timer is active within [100ms..500ms]:
     *    -> Cancel single click timer, dispatch DOUBLE CLICK (Buzzer simulation).
     * 3. Else start a 400ms timer:
     *    -> If no 2nd press occurs, dispatch SINGLE CLICK (Car Lock/Unlock toggle).
     */
    private fun handleButtonNotification(payload: ByteArray?) {
        val now = System.currentTimeMillis()

        // 1. Contact Bounce Filter (< 100 ms)
        if (now - lastRawPressTime < CarKeyBleConstants.BOUNCE_FILTER_MS) {
            Log.d(tag, "Contact bounce filter dropped packet (${now - lastRawPressTime} ms)")
            return
        }
        lastRawPressTime = now

        val activeJob = pendingSingleClickJob
        if (activeJob != null && activeJob.isActive) {
            val interval = now - firstPressTime
            if (interval <= CarKeyBleConstants.DOUBLE_CLICK_WINDOW_MS) {
                // Double Click Detected!
                activeJob.cancel()
                pendingSingleClickJob = null
                Log.i(tag, "Car Key DOUBLE CLICK detected (interval: $interval ms)")
                scope.launch(Dispatchers.Main) {
                    // Double click on key fob sounds the CAR alarm, NOT the key
                    onKeyEvent(CarKeyEvent.DOUBLE_CLICK, _isCarLocked.value)
                    // Silence any autonomous beeping on the key fob hardware repeatedly
                    silenceFobRepeatedly()
                }
                return
            }
        }

        // First click: start single-click confirmation timer (400 ms)
        firstPressTime = now
        pendingSingleClickJob?.cancel()
        pendingSingleClickJob = scope.launch(Dispatchers.Main) {
            delay(CarKeyBleConstants.SINGLE_CLICK_WINDOW_MS)
            Log.i(tag, "Car Key SINGLE CLICK confirmed (no 2nd press in 400 ms)")
            toggleCarLock()
            pendingSingleClickJob = null
        }
    }

    /**
     * Toggles car lock state.
     * Single click: lock car, or if already locked, unlock it.
     */
    fun toggleCarLock(): Boolean {
        val next = !_isCarLocked.value
        _isCarLocked.value = next
        _lastActionText.value = if (next) "Car Locked" else "Car Unlocked"
        Log.i(tag, "Car Lock toggled: isLocked = $next")

        // Phone haptic confirmation
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(70)
            }
        } catch (e: Exception) {
            Log.w(tag, "Vibration failed: ${e.message}")
        }

        onKeyEvent(CarKeyEvent.SINGLE_CLICK, next)
        return next
    }

    fun setCarLockedFromCluster(locked: Boolean) {
        _isCarLocked.value = locked
        _lastActionText.value = if (locked) "Car Locked" else "Car Unlocked"
    }

    /**
     * Key Tracker Buzzer Control:
     * - Trigger Buzzer: writes byte 0x02 (High Alert) to Immediate Alert 0x2A06 (Service 0x1802).
     * - Silence Buzzer: writes byte 0x00 to 0x2A06 (0x1802) and 0x00 to 0xFFE2 (0xFFE0).
     */
    val isKeyBuzzerActive: StateFlow<Boolean> get() = _isBuzzerActive

    fun toggleKeyBuzzer() = toggleBuzzer()
    fun startKeyBuzzer() = triggerBuzzer()
    fun stopKeyBuzzer() = stopBuzzer()

    fun toggleBuzzer() {
        if (_isBuzzerActive.value) {
            stopBuzzer()
        } else {
            triggerBuzzer()
        }
    }

    fun triggerBuzzer() {
        if (_isBuzzerActive.value) {
            stopBuzzer()
            return
        }

        Log.i(tag, "Triggering Car Key Tracker Buzzer (Ring Key fob, phone silent)")
        _isBuzzerActive.value = true
        _lastActionText.value = "Ringing Key..."

        // 1. Exact GATT write per iTAG profile: write 0x01 (Mild Alert) to 0x2A06 with WRITE_TYPE_DEFAULT
        writeBuzzerPayload(0x01.toByte())

        // 2. Touch feedback only (short 50ms tap, phone itself stays silent)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(50)
            }
        } catch (_: Exception) {}

        // 3. Auto-stop buzzer after 6 seconds if not manually silenced
        buzzerJob?.cancel()
        buzzerJob = scope.launch(Dispatchers.Main) {
            delay(6000)
            stopBuzzer()
        }
    }

    fun stopBuzzer() {
        if (!_isBuzzerActive.value) return
        Log.i(tag, "Silencing Car Key Tracker Buzzer")
        _isBuzzerActive.value = false
        _lastActionText.value = "Key Silenced"

        buzzerJob?.cancel()
        buzzerJob = null

        // Stop hardware buzzer: write 0x00 to 0x2A06 and 0x00 to 0xFFE2
        writeBuzzerPayload(0x00.toByte())
    }

    private fun silenceFobRepeatedly() {
        scope.launch {
            for (i in 0 until 4) {
                writeBuzzerPayload(0x00.toByte())
                delay(150)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeBuzzerPayload(level: Byte) {
        val gatt = activeGatt ?: run {
            Log.w(tag, "writeBuzzerPayload: activeGatt is null")
            return
        }

        scope.launch {
            val payload = byteArrayOf(level)

            // Step 2: Service Lookup (Immediate Alert 0x1802)
            val alertService = gatt.getService(CarKeyBleConstants.SERVICE_IMMEDIATE_ALERT)
                ?: gatt.services.find { it.uuid.toString().contains("1802", ignoreCase = true) }

            // Step 3: Characteristic Lookup (Alert Level 0x2A06)
            val alertChar = alertService?.getCharacteristic(CarKeyBleConstants.CHAR_ALERT_LEVEL)
                ?: alertService?.characteristics?.find { it.uuid.toString().contains("2a06", ignoreCase = true) }
                ?: alertLevelChar

            // Step 4: Write Payload with WRITE_TYPE_DEFAULT
            if (alertChar != null) {
                Log.i(tag, "Step 4: Writing payload 0x${Integer.toHexString(level.toInt())} to 0x2A06 using WRITE_TYPE_DEFAULT")
                writeGattChar(gatt, alertChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                Log.w(tag, "Immediate Alert Characteristic 0x2A06 not found on key fob!")
            }

            // Step 5: Fallback write to Vendor Characteristic 0xFFE2 (under 0xFFE0)
            delay(60)
            val vendorService = gatt.getService(CarKeyBleConstants.SERVICE_VENDOR)
                ?: gatt.services.find { it.uuid.toString().contains("ffe0", ignoreCase = true) }

            val vendorChar = vendorService?.getCharacteristic(CarKeyBleConstants.CHAR_COMMAND_WRITE)
                ?: vendorService?.characteristics?.find { it.uuid.toString().contains("ffe2", ignoreCase = true) }
                ?: cmdWriteChar

            if (vendorChar != null) {
                Log.i(tag, "Writing fallback payload 0x${Integer.toHexString(level.toInt())} to Vendor Cmd 0xFFE2 using WRITE_TYPE_DEFAULT")
                writeGattChar(gatt, vendorChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeGattChar(
        gatt: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        data: ByteArray,
        writeType: Int = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    ): Boolean {
        return try {
            char.writeType = writeType
            @Suppress("DEPRECATION")
            char.value = data

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val res = gatt.writeCharacteristic(char, data, writeType)
                Log.i(tag, "writeGattChar ${char.uuid} val=0x${Integer.toHexString(data[0].toInt())}: code=$res")
                res == 0
            } else {
                @Suppress("DEPRECATION")
                val res = gatt.writeCharacteristic(char)
                Log.i(tag, "writeGattChar ${char.uuid} val=0x${Integer.toHexString(data[0].toInt())}: res=$res")
                res
            }
        } catch (e: Exception) {
            Log.e(tag, "writeGattChar failed on ${char.uuid}: ${e.message}", e)
            false
        }
    }
}
