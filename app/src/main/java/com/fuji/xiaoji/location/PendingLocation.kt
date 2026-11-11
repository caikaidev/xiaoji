package com.fuji.xiaoji.location

data class PendingLocation(
    val id: Long,
    val capturedAtMillis: Long,
    val latitude: Double,
    val longitude: Double,
    val speedMps: Float?,
)
