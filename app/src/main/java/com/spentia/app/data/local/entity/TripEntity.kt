package com.spentia.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "trips")
data class TripEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** 00:00 local del primer día del viaje. */
    val startDate: Long,
    /** 23:59:59.999 local del último día del viaje. */
    val endDate: Long
)
