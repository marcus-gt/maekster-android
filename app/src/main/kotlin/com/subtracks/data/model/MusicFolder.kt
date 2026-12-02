package com.subtracks.data.model

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey

@Entity(
    tableName = "music_folders",
    primaryKeys = ["sourceId", "id"],
    foreignKeys = [
        ForeignKey(
            entity = Source::class,
            parentColumns = ["id"],
            childColumns = ["sourceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class MusicFolder(
    val sourceId: Long,
    val id: String,
    val name: String,
    val position: Int,
    @ColumnInfo(defaultValue = "1") val enabled: Boolean = true,
)
