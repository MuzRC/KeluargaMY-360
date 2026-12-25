package com.muzrc.keluargamy360.data.model

import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.PropertyName

@IgnoreExtraProperties
data class User(
    val uid: String = "",
    val name: String = "",
    val email: String = "",
    val photoUrl: String = "",
    val familyId: String = "",
    val fcmToken: String = "",
    val batteryLevel: Int = 100,
    @get:PropertyName("isCharging")
    @set:PropertyName("isCharging")
    var isCharging: Boolean = false,
    val lastSeen: Long = 0L
)
