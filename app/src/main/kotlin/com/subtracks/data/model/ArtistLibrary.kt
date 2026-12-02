package com.subtracks.data.model

import androidx.room3.Entity
import androidx.room3.ForeignKey

@Entity(
    tableName = "artist_libraries",
    primaryKeys = ["sourceId", "artistId", "libraryId"],
    foreignKeys = [
        ForeignKey(
            entity = Source::class,
            parentColumns = ["id"],
            childColumns = ["sourceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ArtistLibrary(
    val sourceId: Long,
    val artistId: String,
    val libraryId: String,
)
