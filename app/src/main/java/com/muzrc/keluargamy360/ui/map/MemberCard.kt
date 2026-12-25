package com.muzrc.keluargamy360.ui.map

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.muzrc.keluargamy360.data.model.DecryptedMemberLocation
import com.muzrc.keluargamy360.util.RoadDistanceHelper
import com.muzrc.keluargamy360.util.RoadRouteEstimate
import kotlin.math.roundToInt

private const val OFFLINE_THRESHOLD_MS = MapMarkerHelper.OFFLINE_THRESHOLD_MS

private fun isValidCardCoord(lat: Double, lng: Double): Boolean {
    return lat.isFinite() &&
        lng.isFinite() &&
        lat in -90.0..90.0 &&
        lng in -180.0..180.0 &&
        !(lat == 0.0 && lng == 0.0)
}

@Composable
fun MemberCard(
    member: DecryptedMemberLocation,
    isSelected: Boolean,
    myLocation: DecryptedMemberLocation? = null,
    nowMs: Long = System.currentTimeMillis(),
    onClick: () -> Unit,
    onMoreClick: (() -> Unit)? = null
) {
    val isWaiting = member.updatedAt <= 0L
    val isOffline = !isWaiting && (nowMs - member.updatedAt) >= OFFLINE_THRESHOLD_MS
    val isMe = myLocation != null && myLocation.uid == member.uid
    val safeBattery = member.batteryLevel.coerceIn(0, 100)
    val cleanName = member.name.trim().ifBlank { "Ahli Keluarga" }
    val avatarInitial = cleanName.take(1).uppercase().ifBlank { "?" }

    val hasValidCoords = myLocation != null &&
        !isMe &&
        isValidCardCoord(myLocation.latitude, myLocation.longitude) &&
        isValidCardCoord(member.latitude, member.longitude)

    val gridKey = remember(
        myLocation?.latitude,
        myLocation?.longitude,
        member.latitude,
        member.longitude,
        hasValidCoords
    ) {
        if (!hasValidCoords || myLocation == null) {
            null
        } else {
            "${(myLocation.latitude * 1000).roundToInt()},${(myLocation.longitude * 1000).roundToInt()}->${(member.latitude * 1000).roundToInt()},${(member.longitude * 1000).roundToInt()}"
        }
    }

    var routeEstimate by remember(gridKey) {
        mutableStateOf<RoadRouteEstimate?>(
            if (!hasValidCoords || myLocation == null) {
                null
            } else {
                RoadDistanceHelper.computeStraightLine(
                    myLocation.latitude,
                    myLocation.longitude,
                    member.latitude,
                    member.longitude
                )
            }
        )
    }

    LaunchedEffect(gridKey) {
        if (hasValidCoords && myLocation != null && gridKey != null) {
            routeEstimate = RoadDistanceHelper.getRoadEstimate(
                myLat = myLocation.latitude,
                myLng = myLocation.longitude,
                targetLat = member.latitude,
                targetLng = member.longitude
            )
        }
    }

    val distanceLabel = routeEstimate?.formatCompact()

    val cardBorder = when {
        isSelected -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        isOffline -> BorderStroke(1.dp, Color(0xFFFFA726).copy(alpha = 0.6f))
        else -> null
    }

    val statusDotColor = when {
        isWaiting -> Color(0xFF90A4AE)
        isOffline -> Color(0xFFFF9800)
        else -> Color(0xFF4CAF50)
    }

    val avatarRingColor = when {
        isWaiting -> Color(0xFF90A4AE)
        isOffline -> Color(0xFFFFA726)
        else -> MaterialTheme.colorScheme.primary
    }

    val batteryColor = when {
        isOffline || isWaiting -> MaterialTheme.colorScheme.onSurfaceVariant
        member.isCharging -> Color(0xFF4CAF50)
        safeBattery <= 15 -> Color(0xFFEF5350)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        border = cardBorder,
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 11.dp, bottom = 11.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(contentAlignment = Alignment.BottomEnd) {
                // Lapisan huruf awal sentiasa wujud di belakang supaya avatar kekal kemas walaupun gambar gagal dimuat luar talian
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(if (isOffline || isWaiting) Color(0xFF78909C) else MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = avatarInitial,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (member.photoUrl.isNotBlank()) {
                        AsyncImage(
                            model = member.photoUrl,
                            contentDescription = cleanName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .alpha(if (isOffline || isWaiting) 0.65f else 1f)
                                .clip(CircleShape)
                                .border(2.dp, avatarRingColor, CircleShape)
                        )
                    }
                }

                // Titik status atas avatar (Kelabu jika menunggu, Oren jika luar talian > 15 minit, Hijau jika aktif)
                Box(
                    modifier = Modifier
                        .size(13.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(2.dp)
                        .clip(CircleShape)
                        .background(statusDotColor)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                // Baris 1: Nama + Lencana Bergerak / Anda
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = cleanName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isMe) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "(Anda)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (!isOffline && !isWaiting && member.speedKmh >= 5f) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Default.DirectionsCar,
                            contentDescription = "Bergerak",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = " ${member.speedKmh.roundToInt()} km/j",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                // Baris 2: Alamat Semasa
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.LocationOn,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = member.addressText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Baris 3: Jarak & ETA (untuk ahli lain sahaja)
                if (!isMe && distanceLabel != null) {
                    Text(
                        text = distanceLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }

                // Baris 4: Status Masa Kemaskini / Luar Talian / Menunggu
                if (isOffline) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudOff,
                            contentDescription = "Luar talian",
                            tint = Color(0xFFFF9800),
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Luar talian • ${formatOfflineAge(member.updatedAt, nowMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFF9800),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Text(
                        text = formatRelativeTime(member.updatedAt, nowMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            // Status Bateri
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = if (member.isCharging) Icons.Default.BatteryChargingFull else Icons.Default.BatteryStd,
                    contentDescription = "Bateri",
                    tint = batteryColor,
                    modifier = Modifier.size(19.dp)
                )
                Text(
                    text = "$safeBattery%",
                    style = MaterialTheme.typography.labelSmall,
                    color = batteryColor,
                    fontWeight = FontWeight.Bold
                )
            }

            // Butang Menu Tindakan Pantas (Navigasi, Laluan 7 Hari, Deringkan, Gelaran)
            if (onMoreClick != null) {
                IconButton(onClick = onMoreClick) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Tindakan $cleanName",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private fun formatRelativeTime(timestamp: Long, nowMs: Long): String {
    if (timestamp <= 0L) return "Menunggu isyarat GPS..."
    val diffSec = ((nowMs - timestamp) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> "Dikemas kini sebentar tadi"
        diffSec < 3600 -> "Dikemas kini ${diffSec / 60} min lalu"
        diffSec < 86400 -> "Dikemas kini ${diffSec / 3600} jam lalu"
        else -> "Dikemas kini ${diffSec / 86400} hari lalu"
    }
}

private fun formatOfflineAge(timestamp: Long, nowMs: Long): String {
    if (timestamp <= 0L) return "Tiada isyarat"
    val diffMin = ((nowMs - timestamp) / 60_000L).coerceAtLeast(1L)
    return when {
        diffMin < 60 -> "$diffMin min lalu"
        diffMin < 1440 -> "${diffMin / 60} jam lalu"
        else -> "${diffMin / 1440} hari lalu"
    }
}
