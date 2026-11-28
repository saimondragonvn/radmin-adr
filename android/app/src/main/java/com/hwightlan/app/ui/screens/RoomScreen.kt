package com.hwightlan.app.ui.screens

import android.widget.Toast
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hwightlan.app.model.ConnectionState
import com.hwightlan.app.model.LogLevel
import com.hwightlan.app.model.PeerInfo
import com.hwightlan.app.model.TransportMode
import com.hwightlan.app.model.VpnUiState
import com.hwightlan.app.ui.theme.HwightColors

@Composable
fun RoomScreen(
    uiState: VpnUiState,
    onDisconnect: () -> Unit,
    onBroadcastLanPort: (port: Int) -> Unit,
    onToggleGamingTurbo: (enabled: Boolean) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var lanPortInput by rememberSaveable { mutableStateOf(uiState.manualLanPort) }

    LaunchedEffect(uiState.manualLanPort) {
        if (uiState.manualLanPort.isNotBlank() && lanPortInput != uiState.manualLanPort) {
            lanPortInput = uiState.manualLanPort
        }
    }

    fun copyWithToast(label: String, text: String) {
        clipboard.setText(AnnotatedString(text))
        Toast.makeText(context, "Đã sao chép $label: $text", Toast.LENGTH_SHORT).show()
    }

    val statusColor = when (uiState.connectionState) {
        ConnectionState.CONNECTED -> HwightColors.AccentEmerald
        ConnectionState.RECONNECTING, ConnectionState.CONNECTING -> HwightColors.AccentAmber
        else -> HwightColors.AccentRose
    }
    val statusText = when (uiState.connectionState) {
        ConnectionState.CONNECTED -> "VPN LAN ẢO ĐANG BẬT"
        ConnectionState.RECONNECTING -> "ĐANG TỰ KẾT NỐI LẠI..."
        ConnectionState.CONNECTING -> "ĐANG THIẾT LẬP TUNNEL..."
        else -> "ĐÃ NGẮT KẾT NỐI"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(HwightColors.BgCanvas)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. VPN Power & Identity Header Card
        Card(
            colors = CardDefaults.cardColors(containerColor = HwightColors.SurfaceCard),
            border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(statusColor)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = statusText,
                                color = statusColor,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = uiState.roomName.ifBlank { "Phòng LAN Ảo" },
                            style = MaterialTheme.typography.headlineSmall,
                            color = HwightColors.TextPrimary
                        )
                    }
                    Switch(
                        checked = uiState.connectionState != ConnectionState.DISCONNECTED,
                        onCheckedChange = { checked -> if (!checked) onDisconnect() },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF041C14),
                            checkedTrackColor = HwightColors.AccentEmerald
                        )
                    )
                }

                // Room Code & Virtual IP Copy Chips
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MetricCopyChip(
                        label = "MÃ PHÒNG",
                        value = uiState.roomCode.ifBlank { "------" },
                        accent = HwightColors.AccentCyan,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (uiState.roomCode.isNotBlank()) copyWithToast("Mã phòng", uiState.roomCode)
                        }
                    )
                    MetricCopyChip(
                        label = "IP ẢO CỦA BẠN",
                        value = uiState.myVirtualIp.ifBlank { "10.66.0.?" },
                        accent = HwightColors.AccentEmerald,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (uiState.myVirtualIp.isNotBlank()) copyWithToast("IP ảo", uiState.myVirtualIp)
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "TX: ${uiState.txPackets} gói  •  RX: ${uiState.rxPackets} gói",
                        style = MaterialTheme.typography.labelSmall,
                        color = HwightColors.TextSecondary
                    )
                    if (uiState.myPublicEndpoint.isNotBlank()) {
                        Text(
                            text = "NAT: ${uiState.myPublicEndpoint}",
                            style = MaterialTheme.typography.labelSmall,
                            color = HwightColors.TextSecondary
                        )
                    }
                }

                // Gaming Turbo Anti-Lag Control Row (Anti-Sleep 150ms + Anti-Bufferbloat 64KB)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(HwightColors.BgCanvas)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = Icons.Default.Speed,
                            contentDescription = null,
                            tint = if (uiState.gamingTurboEnabled) HwightColors.AccentEmerald else HwightColors.TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Chế độ Gaming Giảm Ping",
                                color = HwightColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Chống ngủ Wi-Fi 150ms • Anti-Bufferbloat 64KB • Zero-Alloc",
                                color = HwightColors.TextSecondary,
                                fontSize = 10.sp
                            )
                        }
                    }
                    Switch(
                        checked = uiState.gamingTurboEnabled,
                        onCheckedChange = onToggleGamingTurbo,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF041C14),
                            checkedTrackColor = HwightColors.AccentEmerald
                        )
                    )
                }
            }
        }

        // 2. Minecraft Java Open-to-LAN & 1-Tap Direct Connection Card
        Card(
            colors = CardDefaults.cardColors(containerColor = HwightColors.SurfaceCard),
            border = BorderStroke(1.dp, HwightColors.BorderSubtle),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.SportsEsports, contentDescription = null, tint = HwightColors.AccentEmerald, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Minecraft Java • Open to LAN", style = MaterialTheme.typography.titleMedium, color = HwightColors.TextPrimary)
                }

                val lan = uiState.lanWorld
                if (lan != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(HwightColors.AccentEmerald.copy(alpha = 0.12f))
                            .padding(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = lan.motd,
                                    color = HwightColors.TextPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = lan.directAddress,
                                    color = HwightColors.AccentEmerald,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 18.sp
                                )
                                Text(
                                    text = "Tự hiện trong Multiplayer hoặc dán vào Direct Connection",
                                    color = HwightColors.TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            IconButton(
                                onClick = { copyWithToast("Direct Connect", lan.directAddress) }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = "Sao chép IP:Port",
                                    tint = HwightColors.AccentEmerald
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = if (uiState.isHost) {
                            "Mở thế giới trong Minecraft -> bấm 'Open to LAN'. App sẽ tự động quét cổng hoặc nhập tay bên dưới để bạn bè Copy 1 chạm:"
                        } else {
                            "Đang chờ Host bấm 'Open to LAN' trong Minecraft Java (224.0.2.60:4445)..."
                        },
                        color = HwightColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }

                if (uiState.isHost) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        GamingTextField(
                            value = lanPortInput,
                            onValueChange = { lanPortInput = it.filter(Char::isDigit).take(5) },
                            label = "Cổng LAN Minecraft",
                            placeholder = "VD: 54321",
                            isNumber = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                val p = lanPortInput.toIntOrNull()
                                if (p != null && p in 1..65535) {
                                    onBroadcastLanPort(p)
                                } else {
                                    Toast.makeText(context, "Cổng hợp lệ từ 1 đến 65535", Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = HwightColors.AccentCyan,
                                contentColor = Color(0xFF041724)
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.height(54.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Phát", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // 3. Peer Member List + Real-time Ping + P2P/Relay Badge
        Card(
            colors = CardDefaults.cardColors(containerColor = HwightColors.SurfaceCard),
            border = BorderStroke(1.dp, HwightColors.BorderSubtle),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Groups, contentDescription = null, tint = HwightColors.AccentCyan, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Thành viên trong phòng (${uiState.peers.size})", style = MaterialTheme.typography.titleMedium, color = HwightColors.TextPrimary)
                    }
                    Text("10.66.0.0/24", style = MaterialTheme.typography.labelSmall, color = HwightColors.TextSecondary)
                }

                uiState.peers.forEachIndexed { idx, peer ->
                    if (idx > 0) HorizontalDivider(color = HwightColors.BorderSubtle.copy(alpha = 0.6f))
                    PeerRowItem(peer = peer, onCopyIp = { copyWithToast(peer.playerName, peer.virtualIp) })
                }
            }
        }

        // 4. Compact Connection Log Console
        Card(
            colors = CardDefaults.cardColors(containerColor = HwightColors.SurfaceCard),
            border = BorderStroke(1.dp, HwightColors.BorderSubtle),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Terminal, contentDescription = null, tint = HwightColors.TextSecondary, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Nhật ký kết nối", style = MaterialTheme.typography.titleMedium, color = HwightColors.TextPrimary)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(HwightColors.BgCanvas)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val recentLogs = uiState.logs.takeLast(14)
                    if (recentLogs.isEmpty()) {
                        Text("Chưa có sự kiện...", style = MaterialTheme.typography.labelSmall, color = HwightColors.TextSecondary)
                    } else {
                        recentLogs.forEach { log ->
                            val tint = when (log.level) {
                                LogLevel.P2P -> HwightColors.AccentEmerald
                                LogLevel.WARN -> HwightColors.AccentAmber
                                LogLevel.ERROR -> HwightColors.AccentRose
                                LogLevel.INFO -> HwightColors.TextSecondary
                            }
                            Text(
                                text = "[${log.timestamp}] ${log.message}",
                                style = MaterialTheme.typography.labelSmall,
                                color = tint
                            )
                        }
                    }
                }
            }
        }

        // 5. Quick Disconnect Action
        Button(
            onClick = onDisconnect,
            colors = ButtonDefaults.buttonColors(
                containerColor = HwightColors.AccentRose.copy(alpha = 0.2f),
                contentColor = HwightColors.AccentRose
            ),
            border = BorderStroke(1.dp, HwightColors.AccentRose.copy(alpha = 0.5f)),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Icon(Icons.Default.PowerSettingsNew, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Rời Phòng & Tắt VPN", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun MetricCopyChip(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(HwightColors.BgCanvas)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(label, fontSize = 10.sp, color = HwightColors.TextSecondary, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = value,
                color = accent,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = "Copy",
                tint = HwightColors.TextSecondary,
                modifier = Modifier.size(15.dp)
            )
        }
    }
}

@Composable
private fun PeerRowItem(peer: PeerInfo, onCopyIp: () -> Unit) {
    val badgeColor = when (peer.transportMode) {
        TransportMode.DIRECT, TransportMode.DIRECT_V6, TransportMode.DIRECT_V4 -> HwightColors.AccentEmerald
        TransportMode.RELAY -> HwightColors.AccentAmber
        TransportMode.RELAY_WSS -> HwightColors.AccentCyan
        TransportMode.CONNECTING -> HwightColors.TextSecondary
    }
    val pingColor = when (val ms = peer.pingMs) {
        null -> HwightColors.TextSecondary
        in 0..60 -> HwightColors.AccentEmerald
        in 61..140 -> HwightColors.AccentAmber
        else -> HwightColors.AccentRose
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCopyIp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = peer.playerName,
                    color = HwightColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
                if (peer.isHost) {
                    SmallTag("HOST", HwightColors.AccentAmber)
                }
                if (peer.isSelf) {
                    SmallTag("BẠN", HwightColors.AccentCyan)
                }
            }
            Text(
                text = peer.virtualIp,
                fontFamily = FontFamily.Monospace,
                color = HwightColors.AccentCyan,
                fontSize = 12.sp
            )
        }

        Column(horizontalAlignment = Alignment.End) {
            if (!peer.isSelf) {
                val pingLabel = peer.pingMs?.let { ms ->
                    val jit = peer.jitterMs
                    if (jit != null) "${ms} ms (±${jit})" else "${ms} ms"
                } ?: "-- ms"
                Text(
                    text = pingLabel,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = pingColor,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                SmallTag(peer.transportMode.label, badgeColor)
            } else {
                SmallTag("Thiết bị này", HwightColors.AccentEmerald)
            }
        }
    }
}

@Composable
private fun SmallTag(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
