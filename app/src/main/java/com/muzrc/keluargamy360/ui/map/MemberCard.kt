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

private const val OFFLINE_THRESHOLD_MS = 15L * 60L * 1000L // 15 minit

@Composable
fun MemberCard(
    member: DecryptedMemberLocation,
    isSelected: Boolean,
    myLocation: DecryptedMemberLocation? = null,
    onClick: () -> Unit,
    onMoreClick: (() -> Unit)? = null
) {
    val now = System.currentTimeMillis()
    val isOffline = member.updatedAt > 0L && (now - member.updatedAt) >= OFFLINE_THRESHOLD_MS
    val isMe = myLocation != null && myLocation.uid == member.uid

    val gridKey = remember(
        myLocation?.latitude,
        myLocation?.longitude,
        member.latitude,
        member.longitude,
        isMe
    ) {
        if (myLocation == null || isMe) {
            null
        } else {
            "${(myLocation.latitude * 1000).roundToInt()},${(myLocation.longitude * 1000).roundToInt()}->${(member.latitude * 1000).roundToInt()},${(member.longitude * 1000).roundToInt()}"
        }
    }

    var routeEstimate by remember(gridKey) {
        mutableStateOf<RoadRouteEstimate?>(
            if (myLocation == null || isMe) {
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
        if (myLocation != null && !isMe && gridKey != null) {
            routeEstimate = RoadDistanceHelper.getRoadEstimate(
                myLat = myLocation.latitude,
                myLng = myLocation.longitude,
                targetLat = member.latitude,
                targetLng = member.longitude
            )
        }
    }

    val distanceLabel = routeEstimate?.formatCompact()

    val borderColor = when {
        isSelected -> MaterialTheme.colorScheme.primary
        isOffline -> Color(0xFFFFA726).copy(alpha = 0.6f)
        else -> Color.Transparent
    }

    val batteryColor = when {
        isOffline -> MaterialTheme.colorScheme.onSurfaceVariant
        member.isCharging -> Color(0xFF4CAF50)
        member.batteryLevel <= 15 -> Color(0xFFEF5350)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(if (isSelected) 2.dp else if (isOffline) 1.dp else 0.dp, borderColor),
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
                if (member.photoUrl.isNotBlank()) {
                    AsyncImage(
                        model = member.photoUrl,
                        contentDescription = member.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(46.dp)
                            .alpha(if (isOffline) 0.65f else 1f)
                            .clip(CircleShape)
                            .border(
                                2.dp,
                                if (isOffline) Color(0xFFFFA726) else MaterialTheme.colorScheme.primary,
                                CircleShape
                            )
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(if (isOffline) Color(0xFF78909C) else MaterialTheme.colorScheme.primary),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = member.name.take(1).uppercase(),
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Titik status atas avatar (Oren jika luar talian > 15 minit, Hijau jika aktif)
                Box(
                    modifier = Modifier
                        .size(13.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(2.dp)
                        .clip(CircleShape)
                        .background(if (isOffline) Color(0xFFFF9800) else Color(0xFF4CAF50))
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                // Baris 1: Nama + Lencana Bergerak / Anda
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = member.name,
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
                    if (!isOffline && member.speedKmh >= 5f) {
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

                // Baris 3: Jarak & ETA (untuk ahli lain sahaja, tidak bercampur dengan masa)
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

                // Baris 4: Status Masa Kemaskini / Luar Talian (diasingkan supaya tidak terpotong)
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
                            text = "Luar talian • ${formatOfflineAge(member.updatedAt)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFF9800),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Text(
                        text = formatRelativeTime(member.updatedAt),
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
                    text = "${member.batteryLevel}%",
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
                        contentDescription = "Tindakan ${member.name}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private fun formatRelativeTime(timestamp: Long): String {
    val diffSec = ((System.currentTimeMillis() - timestamp) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> "Dikemas kini sebentar tadi"
        diffSec < 3600 -> "Dikemas kini ${diffSec / 60} min lalu"
        diffSec < 86400 -> "Dikemas kini ${diffSec / 3600} jam lalu"
        else -> "Dikemas kini ${diffSec / 86400} hari lalu"
    }
}

private fun formatOfflineAge(timestamp: Long): String {
    val diffMin = ((System.currentTimeMillis() - timestamp) / 60_000L).coerceAtLeast(1L)
    return when {
        diffMin < 60 -> "$diffMin min lalu"
        diffMin < 1440 -> "${diffMin / 60} jam lalu"
        else -> "${diffMin / 1440} hari lalu"
    }
}
