package com.hwightlan.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.hwightlan.app.model.ConnectionState
import com.hwightlan.app.model.LogLevel
import com.hwightlan.app.model.VpnSessionRepository
import com.hwightlan.app.service.HwightVpnService
import com.hwightlan.app.ui.screens.HomeScreen
import com.hwightlan.app.ui.screens.RoomScreen
import com.hwightlan.app.ui.theme.HwightLanTheme

class MainActivity : ComponentActivity() {

    private var pendingVpnStartIntent: Intent? = null
    private val batteryExemptState = mutableStateOf(false)

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            pendingVpnStartIntent?.let { startVpnServiceSafely(it) }
        } else {
            val msg = "Bạn đã từ chối cấp quyền VPN — HwightLAN cần quyền VPN (không cần Root) để tạo mạng LAN ảo 10.66.0.x."
            VpnSessionRepository.appendLog(LogLevel.ERROR, msg)
            VpnSessionRepository.update {
                it.copy(connectionState = ConnectionState.ERROR, errorMessage = msg)
            }
        }
        pendingVpnStartIntent = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notification visibility handled gracefully even if declined */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermissionIfNeeded()
        refreshBatteryOptimizationState()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPlayer = prefs.getString(KEY_PLAYER, "SteveVN") ?: "SteveVN"
        val rawSavedServer = prefs.getString(KEY_SERVER, com.hwightlan.app.network.ServerAutoDiscovery.DEFAULT_PUBLIC_WS_URL)
            ?: com.hwightlan.app.network.ServerAutoDiscovery.DEFAULT_PUBLIC_WS_URL
        val savedServer = if (
            rawSavedServer.contains("trycloudflare.com", ignoreCase = true) ||
            rawSavedServer.contains("192.168.1.100") ||
            rawSavedServer.isBlank()
        ) {
            val upgraded = com.hwightlan.app.network.ServerAutoDiscovery.DEFAULT_PUBLIC_WS_URL
            prefs.edit().putString(KEY_SERVER, upgraded).apply()
            upgraded
        } else {
            rawSavedServer
        }
        val savedUdpPort = prefs.getInt(KEY_UDP_PORT, 41820)

        setContent {
            HwightLanTheme {
                val uiState by VpnSessionRepository.state.collectAsState()
                val inRoom = uiState.connectionState == ConnectionState.CONNECTED ||
                    uiState.connectionState == ConnectionState.RECONNECTING ||
                    (uiState.connectionState == ConnectionState.CONNECTING && uiState.roomCode.isNotBlank())

                if (inRoom) {
                    RoomScreen(
                        uiState = uiState,
                        onDisconnect = { sendDisconnectCommand() },
                        onBroadcastLanPort = { port -> sendAnnounceLanPort(port) },
                        onToggleGamingTurbo = { enabled -> sendToggleTurbo(enabled) }
                    )
                } else {
                    HomeScreen(
                        uiState = uiState,
                        initialPlayerName = savedPlayer,
                        initialServerUrl = savedServer,
                        initialUdpPort = savedUdpPort,
                        isBatteryOptimizedIgnored = batteryExemptState.value,
                        onRequestIgnoreBattery = { requestIgnoreBatteryOptimizations() },
                        onDismissError = { VpnSessionRepository.clearError() },
                        onAutoServerDiscovered = { discoveredUrl, discoveredUdpPort ->
                            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putString(KEY_SERVER, discoveredUrl)
                                .putInt(KEY_UDP_PORT, discoveredUdpPort)
                                .apply()
                        },
                        onCreateRoom = { serverUrl, udpPort, playerName, roomName, password ->
                            savePreferences(playerName, serverUrl, udpPort)
                            val intent = Intent(this, HwightVpnService::class.java).apply {
                                action = HwightVpnService.ACTION_CONNECT
                                putExtra(HwightVpnService.EXTRA_IS_HOST, true)
                                putExtra(HwightVpnService.EXTRA_SERVER_URL, serverUrl)
                                putExtra(HwightVpnService.EXTRA_UDP_PORT, udpPort)
                                putExtra(HwightVpnService.EXTRA_PLAYER_NAME, playerName)
                                putExtra(HwightVpnService.EXTRA_ROOM_NAME, roomName)
                                putExtra(HwightVpnService.EXTRA_PASSWORD, password)
                            }
                            prepareAndLaunchVpn(intent)
                        },
                        onJoinRoom = { serverUrl, udpPort, playerName, roomCode, password ->
                            savePreferences(playerName, serverUrl, udpPort)
                            val intent = Intent(this, HwightVpnService::class.java).apply {
                                action = HwightVpnService.ACTION_CONNECT
                                putExtra(HwightVpnService.EXTRA_IS_HOST, false)
                                putExtra(HwightVpnService.EXTRA_SERVER_URL, serverUrl)
                                putExtra(HwightVpnService.EXTRA_UDP_PORT, udpPort)
                                putExtra(HwightVpnService.EXTRA_PLAYER_NAME, playerName)
                                putExtra(HwightVpnService.EXTRA_ROOM_CODE, roomCode)
                                putExtra(HwightVpnService.EXTRA_PASSWORD, password)
                            }
                            prepareAndLaunchVpn(intent)
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryOptimizationState()
    }

    private fun prepareAndLaunchVpn(serviceIntent: Intent) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingVpnStartIntent = serviceIntent
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startVpnServiceSafely(serviceIntent)
        }
    }

    private fun startVpnServiceSafely(intent: Intent) {
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            val msg = "Không thể khởi động VPN Service: ${e.message}"
            VpnSessionRepository.appendLog(LogLevel.ERROR, msg)
            VpnSessionRepository.update {
                it.copy(connectionState = ConnectionState.ERROR, errorMessage = msg)
            }
        }
    }

    private fun sendDisconnectCommand() {
        val intent = Intent(this, HwightVpnService::class.java).apply {
            action = HwightVpnService.ACTION_DISCONNECT
        }
        startService(intent)
    }

    private fun sendAnnounceLanPort(port: Int) {
        val intent = Intent(this, HwightVpnService::class.java).apply {
            action = HwightVpnService.ACTION_ANNOUNCE_LAN
            putExtra(HwightVpnService.EXTRA_LAN_PORT, port)
        }
        startService(intent)
    }

    private fun sendToggleTurbo(enabled: Boolean) {
        val intent = Intent(this, HwightVpnService::class.java).apply {
            action = HwightVpnService.ACTION_TOGGLE_TURBO
            putExtra(HwightVpnService.EXTRA_TURBO_ENABLED, enabled)
        }
        startService(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun refreshBatteryOptimizationState() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        batteryExemptState.value = pm?.isIgnoringBatteryOptimizations(packageName) == true
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun savePreferences(player: String, server: String, udpPort: Int) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PLAYER, player)
            .putString(KEY_SERVER, server)
            .putInt(KEY_UDP_PORT, udpPort)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "hwightlan_prefs"
        private const val KEY_PLAYER = "player_name"
        private const val KEY_SERVER = "server_url"
        private const val KEY_UDP_PORT = "udp_port"
    }
}
