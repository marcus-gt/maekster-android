package com.subtracks.playback

import android.net.Uri
import com.subtracks.data.audiomuse.QueueBuilderMood
import com.subtracks.widget.DecadeGroup

/**
 * The car's Queue Builder picks, the widget's chips: main genres, decade groups and moods. They travel in the page id
 * (`qb/<src>/<genres>/<decades>/<moods>`, each a comma-separated list), so browsing never writes anything: the car
 * preloads pages, and Back undoes the last pick. Play remembers them as the last build, as the widget does.
 */
internal data class AutoPicks(
    val genres: Set<String> = emptySet(),
    val decades: Set<DecadeGroup> = emptySet(),
    val moods: Set<QueueBuilderMood> = emptySet(),
) {
    fun toggleGenre(main: String) = copy(genres = if (main in genres) genres - main else genres + main)

    fun toggleDecade(group: DecadeGroup) = copy(decades = if (group in decades) decades - group else decades + group)

    fun toggleMood(mood: QueueBuilderMood) = copy(moods = if (mood in moods) moods - mood else moods + mood)

    /** `<src>/<genres>/<decades>/<moods>` in a fixed order, so the same picks always give the same id. */
    fun path(sourceId: Long): String =
        listOf(
            sourceId.toString(),
            genres.sorted().joinToString(",") { Uri.encode(it) },
            DecadeGroup.entries.filter { it in decades }.joinToString(",") { it.name },
            QueueBuilderMood.entries.filter { it in moods }.joinToString(",") { it.wireName },
        ).joinToString("/")

    companion object {
        /** The source id and picks of a [path], or null when it is malformed. */
        fun parse(path: String): Pair<Long, AutoPicks>? {
            val segments = path.split('/')
            if (segments.size != 4) return null
            val sourceId = segments[0].toLongOrNull() ?: return null

            fun list(segment: String) = if (segment.isEmpty()) emptyList() else segment.split(',').map(Uri::decode)
            val genres = list(segments[1])
            if (genres.any { it.isEmpty() }) return null
            val decades = list(segments[2]).map { name -> DecadeGroup.entries.firstOrNull { it.name == name } ?: return null }
            val moods = list(segments[3]).map { wire -> QueueBuilderMood.entries.firstOrNull { it.wireName == wire } ?: return null }
            return sourceId to AutoPicks(genres.toSet(), decades.toSet(), moods.toSet())
        }
    }
}
