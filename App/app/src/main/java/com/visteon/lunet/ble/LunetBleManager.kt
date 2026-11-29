package com.visteon.lunet.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Rock-solid Native Android BluetoothGatt manager for Visteon Lunet OS 3.0.
 * Features:
 * - Serialized Coroutine Channel write queue awaiting onCharacteristicWrite
 * - Clamping to 150 bytes & UTF-8 sanitization
 * - MTU 247 negotiation
 * - Automatic descriptor CCCD enable
 * - Continuous live RSSI polling
 */
class LunetBleManager(private val context: Context) {

    private val tag = "LunetBleManager"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeChannel = Channel<String>(Channel.UNLIMITED)
    private var writeJob: Job? = null
    private var rssiJob: Job? = null
    private var pendingWriteAck: CompletableDeferred<Boolean>? = null

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private var activeGatt: BluetoothGatt? = null
    private var lunetCharacteristic: BluetoothGattCharacteristic? = null
    private var lastKnownMacAddress: String? = null
    private val _lastKnownMac = MutableStateFlow<String?>(null)
    val lastKnownMac: StateFlow<String?> = _lastKnownMac.asStateFlow()

    // StateFlows for UI
    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _rssi = MutableStateFlow(-60)
    val rssi: StateFlow<Int> = _rssi.asStateFlow()

    private val _negotiatedMtu = MutableStateFlow(23)
    val negotiatedMtu: StateFlow<Int> = _negotiatedMtu.asStateFlow()

    private val _incomingPackets = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val incomingPackets: SharedFlow<String> = _incomingPackets.asSharedFlow()

    private val _packetLogs = MutableStateFlow<List<BleLogEntry>>(emptyList())
    val packetLogs: StateFlow<List<BleLogEntry>> = _packetLogs.asStateFlow()

    private var isScanning = false

    init {
        lastKnownMacAddress = context.getSharedPreferences("lunet_ble", Context.MODE_PRIVATE)
            .getString("last_mac", null)
        _lastKnownMac.value = lastKnownMacAddress
        startWriteWorker()
    }

    private fun logPacket(direction: PacketDirection, payload: String) {
        val entry = BleLogEntry(direction = direction, payload = payload)
        val current = _packetLogs.value.toMutableList()
        current.add(0, entry)
        if (current.size > 200) current.removeAt(current.lastIndex)
        _packetLogs.value = current
    }

    fun clearLogs() {
        _packetLogs.value = emptyList()
    }

    private fun startWriteWorker() {
        writeJob?.cancel()
        writeJob = scope.launch {
            for (message in writeChannel) {
                sendSerializedPacket(message)
            }
        }
    }

    companion object {
        fun sanitizeField(value: String): String {
            return value.replace("|", "/").replace("\n", " ").replace("\r", " ").trim()
        }
    }

    fun enqueuePacket(rawPayload: String) {
        if (rawPayload.isBlank()) return
        writeChannel.trySend(rawPayload)
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendSerializedPacket(rawPayload: String) {
        val gatt = activeGatt
        val char = lunetCharacteristic
        if (gatt == null || char == null || _connectionState.value != BleConnectionState.CONNECTED) {
            Log.w(tag, "Cannot send packet '$rawPayload': Not connected to Visteon cluster")
            return
        }

        // Clamp to 150 bytes and sanitize UTF-8
        val sanitized = rawPayload.take(BleConstants.MAX_PACKET_LENGTH).trim()
        val bytes = sanitized.toByteArray(Charsets.UTF_8)

        logPacket(PacketDirection.TX, sanitized)

        val ack = CompletableDeferred<Boolean>()
        pendingWriteAck = ack

        try {
            val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    char,
                    bytes,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = bytes
                @Suppress("DEPRECATION")
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }

            if (!initiated) {
                Log.e(tag, "Failed to initiate write for: $sanitized")
                return
            }

            // Await callback with 500ms safety timeout
            withTimeoutOrNull(500) {
                ack.await()
            }
            // Small inter-packet cooldown to prevent ESP32 BLE buffer congestion
            delay(20)
        } catch (e: Exception) {
            Log.e(tag, "Exception during write: ${e.message}")
        } finally {
            pendingWriteAck = null
        }
    }

    private fun hasBleScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasBleConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun connectDirectOrScan(targetMac: String? = null) {
        if (!hasBleConnectPermission() && !hasBleScanPermission()) {
            Log.w(tag, "connectDirectOrScan skipped: Missing BLE permissions")
            return
        }

        val mac = targetMac?.trim()?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) } ?: lastKnownMacAddress
        val adapter = bluetoothAdapter

        if (!mac.isNullOrBlank() && adapter != null && adapter.isEnabled && hasBleConnectPermission()) {
            try {
                val device = adapter.getRemoteDevice(mac)
                if (device != null) {
                    Log.i(tag, "Attempting instant direct GATT connection to cluster ($mac)...")
                    connectToDevice(device)
                    // Start concurrent low-latency scan as fallback
                    startScan()
                    return
                }
            } catch (e: Exception) {
                Log.w(tag, "Direct connect to $mac failed, falling back to scan: ${e.message}")
            }
        }
        startScan()
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasBleScanPermission()) {
            Log.w(tag, "BLE startScan skipped: BLUETOOTH_SCAN permission not yet granted")
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(tag, "BLE startScan skipped: Bluetooth adapter is off or unavailable")
            _connectionState.value = BleConnectionState.DISCONNECTED
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null || isScanning) return

        _connectionState.value = BleConnectionState.SCANNING
        isScanning = true

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)
            .build()

        try {
            // Null filter list delivers all packets to onScanResult where software matching
            // handles device name, 128-bit service UUID, and cached MAC without OS hardware filter drops.
            scanner.startScan(null, settings, scanCallback)
            Log.i(tag, "BLE Scan initiated (unfiltered matching in onScanResult)")

            // Auto stop scan after 18 seconds if not found
            scope.launch {
                delay(18000)
                if (isScanning && _connectionState.value == BleConnectionState.SCANNING) {
                    stopScan()
                    _connectionState.value = BleConnectionState.DISCONNECTED
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "BLE Scan initiation error: ${e.message}")
            _connectionState.value = BleConnectionState.DISCONNECTED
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
            Log.w(tag, "Error stopping scan: ${e.message}")
        } finally {
            isScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        stopScan()
        _connectionState.value = BleConnectionState.CONNECTING

        val safeName = try {
            if (hasBleConnectPermission()) device.name else null
        } catch (e: Exception) {
            null
        } ?: device.address

        Log.i(tag, "Connecting to $safeName (${device.address})...")

        lastKnownMacAddress = device.address
        _lastKnownMac.value = device.address
        context.getSharedPreferences("lunet_ble", Context.MODE_PRIVATE)
            .edit()
            .putString("last_mac", device.address)
            .apply()

        // Cleanly disconnect and close any previous active GATT
        activeGatt?.let { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (e: Exception) {
                Log.w(tag, "Error closing prior GATT: ${e.message}")
            }
        }
        activeGatt = null

        scope.launch(Dispatchers.Main) {
            delay(100) // Brief socket stabilization
            try {
                activeGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                } else {
                    device.connectGatt(context, false, gattCallback)
                }
            } catch (e: Exception) {
                Log.e(tag, "connectGatt failed: ${e.message}")
                _connectionState.value = BleConnectionState.DISCONNECTED
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopRssiPolling()
        activeGatt?.let { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (e: Exception) {
                Log.w(tag, "Error closing gatt: ${e.message}")
            }
        }
        activeGatt = null
        lunetCharacteristic = null
        _connectionState.value = BleConnectionState.DISCONNECTED
        _negotiatedMtu.value = 23
    }

    fun forceResetAndScan() {
        Log.i(tag, "Performing full BLE stack reset & force re-scan...")
        scope.launch {
            try {
                enqueuePacket("CMD:BLE:RESET")
                delay(80)
            } catch (e: Exception) {
                // ignore
            }
            disconnect()
            stopScan()
            delay(300)
            startScan()
        }
    }

    private fun refreshGattCache(gatt: BluetoothGatt): Boolean {
        return try {
            val refreshMethod = gatt.javaClass.getMethod("refresh")
            (refreshMethod.invoke(gatt) as? Boolean) ?: false
        } catch (e: Exception) {
            false
        }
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
                val name = result.scanRecord?.deviceName ?: safeDevName
                val hasService = result.scanRecord?.serviceUuids?.any { it.uuid == BleConstants.SERVICE_UUID } == true
                val matchesMac = lastKnownMacAddress != null && device.address.equals(lastKnownMacAddress, ignoreCase = true)

                if (name == BleConstants.DEVICE_NAME || hasService || matchesMac) {
                    Log.i(tag, "Discovered target cluster: '$name' (${device.address})")
                    connectToDevice(device)
                }
            } catch (e: Exception) {
                Log.w(tag, "Error handling BLE scan result: ${e.message}")
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(tag, "BLE Scan failed with error code $errorCode")
            isScanning = false
            _connectionState.value = BleConnectionState.DISCONNECTED
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.d(tag, "onConnectionStateChange: status=$status, newState=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                Log.w(tag, "GATT connection failure with status $status, cleaning up handle")
                try {
                    gatt.close()
                } catch (e: Exception) {
                    // ignore
                }
                if (activeGatt == gatt) {
                    activeGatt = null
                    lunetCharacteristic = null
                }
                stopRssiPolling()
                _connectionState.value = BleConnectionState.DISCONNECTED
                _negotiatedMtu.value = 23
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(tag, "Connected to GATT server. Refreshing cache & requesting MTU ${BleConstants.TARGET_MTU}...")
                refreshGattCache(gatt)
                gatt.requestMtu(BleConstants.TARGET_MTU)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(tag, "Disconnected from cluster GATT server.")
                stopRssiPolling()
                try {
                    gatt.close()
                } catch (e: Exception) {
                    Log.w(tag, "Error closing gatt on disconnect: ${e.message}")
                }
                if (activeGatt == gatt) {
                    activeGatt = null
                    lunetCharacteristic = null
                }
                _connectionState.value = BleConnectionState.DISCONNECTED
                _negotiatedMtu.value = 23
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(tag, "MTU changed to $mtu (status=$status)")
            _negotiatedMtu.value = mtu
            // Discover services now that MTU is confirmed
            gatt.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(tag, "Service discovery failed with status $status")
                return
            }

            val service = gatt.getService(BleConstants.SERVICE_UUID)
            if (service == null) {
                Log.e(tag, "Service ${BleConstants.SERVICE_UUID} not found on cluster!")
                return
            }

            val characteristic = service.getCharacteristic(BleConstants.CHAR_UUID)
            if (characteristic == null) {
                Log.e(tag, "Characteristic ${BleConstants.CHAR_UUID} not found!")
                return
            }

            lunetCharacteristic = characteristic
            _connectionState.value = BleConnectionState.CONNECTED
            Log.i(tag, "Visteon Lunet Service & Characteristic identified. Subscribing to notifications...")

            // Enable local notifications
            gatt.setCharacteristicNotification(characteristic, true)

            // Write CCCD descriptor (0x2902) to notify ESP32
            val descriptor = characteristic.getDescriptor(BleConstants.CCCD_UUID)
            if (descriptor != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
            }

            startRssiPolling()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            pendingWriteAck?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            handleIncomingBytes(data)
        }

        // Android 13+ overload
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncomingBytes(value)
        }

        @SuppressLint("MissingPermission")
        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                _rssi.value = rssi
            } else {
                Log.w(tag, "RSSI read failed with status $status; disconnecting stale link")
                disconnect()
            }
        }
    }

    private fun handleIncomingBytes(bytes: ByteArray) {
        val text = String(bytes, Charsets.UTF_8).trim()
        if (text.isNotBlank()) {
            logPacket(PacketDirection.RX, text)
            _incomingPackets.tryEmit(text)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRssiPolling() {
        stopRssiPolling()
        rssiJob = scope.launch {
            while (isActive && _connectionState.value == BleConnectionState.CONNECTED) {
                delay(3000)
                try {
                    activeGatt?.readRemoteRssi()
                } catch (e: Exception) {
                    Log.w(tag, "Error reading RSSI: ${e.message}")
                }
            }
        }
    }

    private fun stopRssiPolling() {
        rssiJob?.cancel()
        rssiJob = null
    }
}
