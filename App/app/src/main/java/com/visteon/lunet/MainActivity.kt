package com.visteon.lunet

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.visteon.lunet.ble.BleConnectionState
import com.visteon.lunet.ui.LunetMainScreen
import com.visteon.lunet.ui.theme.LunetAppTheme
import com.visteon.lunet.viewmodel.LunetViewModel

class MainActivity : ComponentActivity() {

    private val tag = "MainActivity"
    private val viewModel: LunetViewModel by viewModels()

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val app = application as? LunetApp
        app?.telephonyBridge?.registerCallListener()

        val bleScanGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions[Manifest.permission.BLUETOOTH_SCAN] == true
        } else true

        val bleConnectGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else true

        if (bleScanGranted && bleConnectGranted) {
            viewModel.connect()
            app?.carKeyManager?.autoConnectIfSaved()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        handleNfcOrLaunchIntent(intent)
        requestRequiredPermissions()

        setContent {
            val isDark by viewModel.isDarkMode.collectAsState()
            LunetAppTheme(isDark = isDark) {
                LunetMainScreen(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNfcOrLaunchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val app = application as? LunetApp
        app?.telephonyBridge?.registerCallListener()

        // Auto-connect on open / tap if permissions already granted and currently disconnected
        if (hasBluetoothPermissions()) {
            if (viewModel.connectionState.value == BleConnectionState.DISCONNECTED) {
                viewModel.connect()
            }
            app?.carKeyManager?.autoConnectIfSaved()
        }
    }

    private fun handleNfcOrLaunchIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        val isNfc = action == NfcAdapter.ACTION_NDEF_DISCOVERED ||
                    action == NfcAdapter.ACTION_TECH_DISCOVERED ||
                    action == NfcAdapter.ACTION_TAG_DISCOVERED ||
                    action == Intent.ACTION_VIEW

        if (!isNfc && intent.data == null) return

        Log.i(tag, "NFC/Launch Intent received: action=$action, data=${intent.data}")

        var macParam: String? = null

        // 1. Deep link query param: lunet://connect?mac=XX:XX:XX:XX:XX:XX
        intent.data?.let { uri ->
            if (uri.scheme.equals("lunet", ignoreCase = true)) {
                macParam = uri.getQueryParameter("mac")
            }
        }

        // 2. Scan NDEF raw records for a Bluetooth MAC address pattern
        if (macParam == null) {
            val rawMessages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
            }
            rawMessages?.forEach { msg ->
                if (msg is NdefMessage) {
                    for (record in msg.records) {
                        try {
                            val payload = String(record.payload, Charsets.UTF_8)
                            val macRegex = Regex("([0-9A-Fa-f]{2}[:-]){5}([0-9A-Fa-f]{2})")
                            val match = macRegex.find(payload)
                            if (match != null) {
                                macParam = match.value
                                break
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        if (macParam != null) {
            Log.i(tag, "Extracted Cluster MAC from NFC: $macParam")
        }

        if (hasBluetoothPermissions()) {
            viewModel.connect(macParam)
            (application as? LunetApp)?.carKeyManager?.autoConnectIfSaved()
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestRequiredPermissions() {
        val permissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Phone call handling permissions
        permissions.add(Manifest.permission.READ_PHONE_STATE)
        permissions.add(Manifest.permission.READ_CALL_LOG)
        permissions.add(Manifest.permission.READ_CONTACTS)
        permissions.add(Manifest.permission.ANSWER_PHONE_CALLS)

        // Weather sync location permissions (ACCESS_COARSE_LOCATION & ACCESS_FINE_LOCATION)
        permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)

        requestPermissionsLauncher.launch(permissions.toTypedArray())
    }
}
