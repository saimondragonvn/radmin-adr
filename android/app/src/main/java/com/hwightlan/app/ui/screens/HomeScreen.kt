package com.hwightlan.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hwightlan.app.model.ConnectionState
import com.hwightlan.app.model.VpnUiState
import com.hwightlan.app.network.DiscoveredServer
import com.hwightlan.app.network.ServerAutoDiscovery
import com.hwightlan.app.ui.theme.HwightColors
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    uiState: VpnUiState,
    initialPlayerName: String,
    initialServerUrl: String,
    initialUdpPort: Int,
    isBatteryOptimizedIgnored: Boolean,
    onRequestIgnoreBattery: () -> Unit,
    onDismissError: () -> Unit,
    onAutoServerDiscovered: (serverUrl: String, udpPort: Int) -> Unit,
    onCreateRoom: (serverUrl: String, udpPort: Int, playerName: String, roomName: String, password: String) -> Unit,
    onJoinRoom: (serverUrl: String, udpPort: Int, playerName: String, roomCode: String, password: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) } // 0 = Host, 1 = Join
    var playerName by rememberSaveable { mutableStateOf(initialPlayerName) }
    var roomName by rememberSaveable { mutableStateOf("Survival SMP") }
    var roomCode by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var serverUrl by rememberSaveable { mutableStateOf(initialServerUrl) }
    var udpPortText by rememberSaveable { mutableStateOf(initialUdpPort.toString()) }

    var isScanningServer by remember { mutableStateOf(false) }
    var serverStatusMessage by remember { mutableStateOf("Đang tự động quét Server HwightLAN...") }
    var serverReachable by remember { mutableStateOf(false) }
    var discoveredCandidates by remember { mutableStateOf<List<DiscoveredServer>>(emptyList()) }

    fun triggerAutoScan() {
        if (isScanningServer) return
        scope.launch {
            isScanningServer = true
            serverStatusMessage = "Đang tự quét Server LAN Wi-Fi & kiểm tra kết nối..."
            val port = udpPortText.toIntOrNull() ?: 41820
            val res = ServerAutoDiscovery.resolveBestServer(
                context = context,
                savedWsUrl = serverUrl,
                savedUdpPort = port
            )
            discoveredCandidates = res.candidates
            serverStatusMessage = res.statusMessage
            serverReachable = res.selected != null
            if (res.selected != null) {
                serverUrl = res.selected.wsUrl
                udpPortText = res.selected.udpPort.toString()
                onAutoServerDiscovered(res.selected.wsUrl, res.selected.udpPort)
            }
            isScanningServer = false
        }
    }

    LaunchedEffect(Unit) {
        triggerAutoScan()
    }

    val isBusy = uiState.connectionState == ConnectionState.CONNECTING

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(HwightColors.BgCanvas)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Brand Header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(HwightColors.SurfaceElevated),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Hub,
                    contentDescription = "HwightLAN",
                    tint = HwightColors.AccentEmerald,
                    modifier = Modifier.size(28.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = "HwightLAN",
                    style = MaterialTheme.typography.headlineSmall,
                    color = HwightColors.TextPrimary
                )
                Text(
                    text = "Mạng LAN ảo 10.66.0.x cho Minecraft Java",
                    style = MaterialTheme.typography.bodyMedium,
                    color = HwightColors.TextSecondary
                )
            }
        }

        // Battery Optimization Guard Pill
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (isBatteryOptimizedIgnored) {
                    HwightColors.AccentEmerald.copy(alpha = 0.12f)
                } else {
                    HwightColors.AccentAmber.copy(alpha = 0.14f)
                }
            ),
            border = BorderStroke(
                1.dp,
                if (isBatteryOptimizedIgnored) HwightColors.AccentEmerald.copy(alpha = 0.35f)
                else HwightColors.AccentAmber.copy(alpha = 0.45f)
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !isBatteryOptimizedIgnored) { onRequestIgnoreBattery() }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (isBatteryOptimizedIgnored) Icons.Default.CheckCircle else Icons.Default.BatteryAlert,
                    contentDescription = null,
                    tint = if (isBatteryOptimizedIgnored) HwightColors.AccentEmerald else HwightColors.AccentAmber,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = if (isBatteryOptimizedIgnored) {
                        "Chạy nền bền bỉ: Đã tắt tiết kiệm pin cho HwightLAN"
                    } else {
                        "Chạm để bỏ qua Tiết kiệm Pin (tránh bị ngắt VPN khi mở Minecraft)"
                    },
                    color = HwightColors.TextPrimary,
                    fontSize = 12.sp
                )
            }
        }

        // Error Banner (VPN permission denied / invalid password / room not found)
        if (!uiState.errorMessage.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = HwightColors.AccentRose.copy(alpha = 0.16f)),
                border = BorderStroke(1.dp, HwightColors.AccentRose.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.ErrorOutline,
                        contentDescription = null,
                        tint = HwightColors.AccentRose
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = uiState.errorMessage,
                        color = HwightColors.TextPrimary,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismissError) {
                        Text("Đóng", color = HwightColors.AccentRose)
                    }
                }
            }
        }

        // Player Profile Input
        Card(
            colors = CardDefaults.cardColors(containerColor = HwightColors.SurfaceCard),
            border = BorderStroke(1.dp, HwightColors.BorderSubtle),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Person, contentDescription = null, tint = HwightColors.AccentCyan, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Danh tính người chơi", style = MaterialTheme.typography.titleMedium, color = HwightColors.TextPrimary)
                }
                GamingTextField(
                    value = playerName,
                    onValueChange = { playerName = it.take(24) },
                    label = "Tên hiển thị trong phòng",
                    placeholder = "SteveVN"
                )
            }
        }

        // Host / Join Segmented Card
        Card(
            colors = CardDefaults.cardColors(containerColor = HwightColors.SurfaceCard),
            border = BorderStroke(1.dp, HwightColors.BorderSubtle),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(HwightColors.BgCanvas)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ModeTabButton(
                        title = "Tạo Phòng (Host)",
                        selected = selectedTab == 0,
                        accent = HwightColors.AccentEmerald,
                        modifier = Modifier.weight(1f),
                        onClick = { selectedTab = 0 }
                    )
                    ModeTabButton(
                        title = "Vào Phòng (Join)",
                        selected = selectedTab == 1,
                        accent = HwightColors.AccentCyan,
                        modifier = Modifier.weight(1f),
                        onClick = { selectedTab = 1 }
                    )
                }

                if (selectedTab == 0) {
                    GamingTextField(
                        value = roomName,
                        onValueChange = { roomName = it.take(32) },
                        label = "Tên phòng LAN",
                        placeholder = "Survival Co-op"
                    )
                    GamingTextField(
                        value = password,
                        onValueChange = { password = it.take(32) },
                        label = "Mật khẩu phòng (tùy chọn)",
                        placeholder = "Để trống nếu mở công khai",
                        isPassword = true
                    )
                    Button(
                        onClick = {
                            val udpPort = udpPortText.toIntOrNull() ?: 41820
                            onCreateRoom(
                                serverUrl.trim(),
                                udpPort,
                                playerName.trim().ifBlank { "Host" },
                                roomName.trim().ifBlank { "HwightLAN Room" },
                                password
                            )
                        },
                        enabled = !isBusy && serverUrl.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HwightColors.AccentEmerald,
                            contentColor = Color(0xFF041C14)
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color(0xFF041C14))
                        } else {
                            Icon(Icons.Default.AddCircle, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Tạo Phòng & Bật LAN Ảo", fontWeight = FontWeight.Bold)
                        }
                    }
                } else {
                    GamingTextField(
                        value = roomCode,
                        onValueChange = { roomCode = it.uppercase().filter { ch -> ch.isLetterOrDigit() }.take(6) },
                        label = "Mã phòng 6 ký tự",
                        placeholder = "VD: HW7K2P",
                        capitalize = true
                    )
                    GamingTextField(
                        value = password,
                        onValueChange = { password = it.take(32) },
                        label = "Mật khẩu phòng (nếu có)",
                        placeholder = "Nhập mật khẩu",
                        isPassword = true
                    )
                    Button(
                        onClick = {
                            val udpPort = udpPortText.toIntOrNull() ?: 41820
                            onJoinRoom(
                                serverUrl.trim(),
                                udpPort,
                                playerName.trim().ifBlank { "Player" },
                                roomCode.trim(),
                                password
                            )
                        },
                        enabled = !isBusy && roomCode.length == 6 && serverUrl.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HwightColors.AccentCyan,
                            contentColor = Color(0xFF041724)
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color(0xFF041724))
                        } else {
                            Icon(Icons.AutoMirrored.Filled.Login, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Vào Phòng & Kết Nối", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Coordination & Relay Server Settings + Auto-Discovery Radar
        Card(
            colors = CardDefaults.cardColors(containerColor = HwightColors.SurfaceCard),
            border = BorderStroke(
                1.dp,
                if (serverReachable) HwightColors.AccentEmerald.copy(alpha = 0.4f) else HwightColors.BorderSubtle
            ),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Dns, contentDescription = null, tint = HwightColors.AccentAmber, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Server điều phối & Relay", style = MaterialTheme.typography.titleMedium, color = HwightColors.TextPrimary)
                    }
                    TextButton(
                        onClick = { triggerAutoScan() },
                        enabled = !isScanningServer
                    ) {
                        if (isScanningServer) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = HwightColors.AccentCyan)
                        } else {
                            Icon(Icons.Default.Radar, contentDescription = null, tint = HwightColors.AccentCyan, modifier = Modifier.size(16.dp))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isScanningServer) "Đang quét..." else "Quét tự động",
                            color = HwightColors.AccentCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                // Live Auto-Discovery Status Banner
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (serverReachable) HwightColors.AccentEmerald.copy(alpha = 0.12f)
                            else HwightColors.AccentAmber.copy(alpha = 0.12f)
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (serverReachable) HwightColors.AccentEmerald else HwightColors.AccentAmber
                                )
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = serverStatusMessage,
                            color = HwightColors.TextPrimary,
                            fontSize = 11.sp
                        )
                    }
                }

                // Quick 1-Tap Switch Chips for All Discovered Servers
                if (discoveredCandidates.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        discoveredCandidates.forEach { candidate ->
                            val isSelected = candidate.wsUrl == serverUrl
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (isSelected) HwightColors.AccentEmerald.copy(alpha = 0.18f)
                                        else HwightColors.BgCanvas
                                    )
                                    .clickable {
                                        serverUrl = candidate.wsUrl
                                        udpPortText = candidate.udpPort.toString()
                                        serverReachable = true
                                        serverStatusMessage = "Đã chọn: ${candidate.hostIp}:${candidate.httpPort} (${candidate.sourceLabel} • ${candidate.latencyMs}ms)"
                                        onAutoServerDiscovered(candidate.wsUrl, candidate.udpPort)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${candidate.sourceLabel}: ${candidate.hostIp}:${candidate.httpPort}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isSelected) HwightColors.AccentEmerald else HwightColors.TextPrimary
                                )
                                Text(
                                    text = "${candidate.latencyMs} ms",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = HwightColors.AccentCyan
                                )
                            }
                        }
                    }
                }

                GamingTextField(
                    value = serverUrl,
                    onValueChange = {
                        serverUrl = it
                        serverReachable = false
                    },
                    label = "Địa chỉ WebSocket Server (Tự điền hoặc nhập IP VPS)",
                    placeholder = "ws://your-vps-ip:8080/ws"
                )
                GamingTextField(
                    value = udpPortText,
                    onValueChange = { udpPortText = it.filter(Char::isDigit).take(5) },
                    label = "Cổng UDP Relay / NAT (mặc định 41820)",
                    placeholder = "41820",
                    isNumber = true
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(HwightColors.AccentEmerald)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Split Tunneling: Chỉ định tuyến 10.66.0.0/24 — Web, Discord & đăng nhập Microsoft đi thẳng mạng gốc.",
                        fontSize = 11.sp,
                        color = HwightColors.TextSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeTabButton(
    title: String,
    selected: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) accent.copy(alpha = 0.2f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = title,
            color = if (selected) accent else HwightColors.TextSecondary,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.sp
        )
    }
}

@Composable
fun GamingTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    isPassword: Boolean = false,
    isNumber: Boolean = false,
    capitalize: Boolean = false,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = { Text(placeholder, color = HwightColors.TextSecondary.copy(alpha = 0.6f), fontSize = 13.sp) },
        singleLine = true,
        visualTransformation = if (isPassword) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = when {
                isNumber -> KeyboardType.Number
                isPassword -> KeyboardType.Password
                else -> KeyboardType.Text
            },
            capitalization = if (capitalize) KeyboardCapitalization.Characters else KeyboardCapitalization.None
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = HwightColors.AccentEmerald,
            unfocusedBorderColor = HwightColors.BorderSubtle,
            focusedLabelColor = HwightColors.AccentEmerald,
            unfocusedLabelColor = HwightColors.TextSecondary,
            cursorColor = HwightColors.AccentEmerald,
            focusedContainerColor = HwightColors.BgCanvas,
            unfocusedContainerColor = HwightColors.BgCanvas,
            focusedTextColor = HwightColors.TextPrimary,
            unfocusedTextColor = HwightColors.TextPrimary
        ),
        shape = RoundedCornerShape(12.dp),
        textStyle = if (capitalize) {
            MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        } else {
            MaterialTheme.typography.bodyMedium
        },
        modifier = modifier.fillMaxWidth()
    )
}
