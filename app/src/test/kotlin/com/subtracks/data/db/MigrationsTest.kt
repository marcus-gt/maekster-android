package com.subtracks.data.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MigrationsTest {
    private val driver = BundledSQLiteDriver()
    private val schemaDirectory =
        listOf(File("schemas"), File("app/schemas"))
            .map { File(it, SCHEMA_PATH) }
            .firstOrNull { it.isDirectory }
            ?: error("Schema directory not found under schemas/ or app/schemas/")

    private val versions =
        schemaDirectory
            .listFiles { file -> file.name.endsWith(".json") }!!
            .map { it.nameWithoutExtension.toInt() }
            .sorted()

    @Test
    fun libraryTagMigrationKeepsExistingMetadataUntagged() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 66)
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://s', 1, 0)")
                connection.execSQL("INSERT INTO albums (sourceId, id, name, created, songCount) VALUES (1, 'a', 'Album', 0, 1)")
                connection.execSQL("INSERT INTO songs (sourceId, id, title, albumId) VALUES (1, 's', 'Song', 'a')")

                MIGRATION_66_67.migrate(connection)

                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM albums WHERE id = 'a' AND libraryId IS NULL"))
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM songs WHERE albumId = 'a' AND libraryId IS NULL"))
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM artist_libraries"))
            }
        }

    @Test
    fun musicFolderMigrationPreservesSourcesAndCascadesPerServer() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 65)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) " +
                        "VALUES (1, 'first', 'http://first', 1, 0), (2, 'second', 'http://second', 0, 0)",
                )
                MIGRATION_65_66.migrate(connection)
                assertEquals(2L, long(connection, "SELECT COUNT(*) FROM sources"))
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM music_folders"))
                connection.execSQL(
                    "INSERT INTO music_folders (sourceId, id, name, position) " +
                        "VALUES (1, '0', 'Main', 0), (2, '0', 'Other', 0)",
                )
                assertEquals(2L, long(connection, "SELECT COUNT(*) FROM music_folders WHERE enabled = 1"))
                connection.execSQL("DELETE FROM sources WHERE id = 1")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM music_folders WHERE sourceId = 1"))
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM music_folders WHERE sourceId = 2"))
            }
        }

    @Test
    fun sourceLabelMigrationKeepsTheExistingPlaybackCursor() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 44)
                connection.execSQL(
                    "INSERT INTO playback_cursor (id, queuePosition, positionMs, shuffleEnabled, repeatMode, " +
                        "shuffleSeed, shuffleSize, upNextAnchor) VALUES (1, 12, 3456, 1, 2, 42, 100, 7)",
                )
                MIGRATION_44_45.migrate(connection)
                connection
                    .prepare(
                        "SELECT queuePosition, positionMs, shuffleEnabled, repeatMode, shuffleSeed, shuffleSize, " +
                            "upNextAnchor, sourceLabel FROM playback_cursor WHERE id = 1",
                    ).use { row ->
                        assertTrue(row.step())
                        assertEquals(listOf(12L, 3456L, 1L, 2L, 42L, 100L, 7L), (0..6).map { row.getLong(it) })
                        assertTrue(row.isNull(7))
                    }
            }
        }

    @Test
    fun shuffleRemovalMigrationPreservesTheCursor() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 45)
                connection.execSQL(
                    "INSERT INTO playback_cursor (id, queuePosition, positionMs, shuffleEnabled, repeatMode, " +
                        "shuffleSeed, shuffleSize, upNextAnchor, sourceLabel) VALUES (1, 12, 3456, 1, 2, 42, 100, 7, 'Album')",
                )
                MIGRATION_45_46.migrate(connection)
                connection
                    .prepare(
                        "SELECT queuePosition, positionMs, shuffleSeed, sourceLabel, shuffleRemoved FROM playback_cursor",
                    ).use { row ->
                        assertTrue(row.step())
                        assertEquals(12L, row.getLong(0))
                        assertEquals(3456L, row.getLong(1))
                        assertEquals(42L, row.getLong(2))
                        assertEquals("Album", row.getText(3))
                        assertTrue(row.isNull(4))
                    }
            }
        }

    @Test
    fun thePositionSongMigrationKeepsTheCursorAndLeavesTheSongUnknown() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 53)
                connection.execSQL(
                    "INSERT INTO playback_cursor (id, queuePosition, positionMs, shuffleEnabled, repeatMode, " +
                        "shuffleSeed, shuffleSize, upNextAnchor, sourceLabel) VALUES (1, 12, 3456, 0, 0, 0, 0, 0, 'Album')",
                )
                MIGRATION_53_54.migrate(connection)
                connection.prepare("SELECT queuePosition, positionMs, positionSongId FROM playback_cursor").use { row ->
                    assertTrue(row.step())
                    assertEquals(12L, row.getLong(0))
                    assertEquals(3456L, row.getLong(1))
                    assertTrue(row.isNull(2))
                }
            }
        }

    @Test
    fun audioMuseScoreMigrationPreservesConfigurationAndCascadesOnDisconnect() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 61)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)")
                connection.execSQL("INSERT INTO audiomuse_config VALUES (1, 'https://muse', 'sealed')")
                MIGRATION_61_62.migrate(connection)
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM audiomuse_config"))
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM audiomuse_mood_scores"))
                connection.execSQL("INSERT INTO audiomuse_mood_scores VALUES (1, 'song', 'key', '{}')")
                connection.execSQL("DELETE FROM audiomuse_config WHERE sourceId = 1")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM audiomuse_mood_scores"))
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM sources"))
            }
        }

    @Test
    fun audioMuseConfigurationMigrationStartsDisconnectedAndCascadesOnSourceDeletion() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 60)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)")
                MIGRATION_60_61.migrate(connection)
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM audiomuse_config"))
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM sources"))
                connection.execSQL("INSERT INTO audiomuse_config VALUES (1, 'https://muse', 'sealed')")
                connection.execSQL("DELETE FROM sources WHERE id = 1")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM audiomuse_config"))
            }
        }

    @Test
    fun theSimilarArtistsCacheMigrationCascadesOnServerDeletion() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 59)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)")
                MIGRATION_59_60.migrate(connection)
                connection.execSQL("INSERT INTO similar_artists_cache VALUES (1, 'artist', '{}', 100)")
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM similar_artists_cache"))
                connection.execSQL("DELETE FROM sources WHERE id = 1")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM similar_artists_cache"))
            }
        }

    @Test
    fun theFreshReleasesMigrationAddsCascadingPerServerTables() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 58)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)")
                MIGRATION_58_59.migrate(connection)
                connection.execSQL(
                    "INSERT INTO fresh_releases (sourceId, id, position, title, artistName, firstReleaseDate, typeLabel) " +
                        "VALUES (1, 'g', 0, 'T', 'A', NULL, 'Album')",
                )
                connection.execSQL("INSERT INTO fresh_release_state (sourceId, refreshedAt, attemptedAt) VALUES (1, NULL, 5)")
                connection.execSQL("INSERT INTO musicbrainz_names (sourceId, name, musicBrainzId, triedAt) VALUES (1, 'a', NULL, 5)")
                connection.execSQL("DELETE FROM sources WHERE id = 1")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM fresh_releases"))
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM fresh_release_state"))
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM musicbrainz_names"))
            }
        }

    @Test
    fun thePlayEventsMigrationAddsAnEmptyCascadingTable() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 54)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)")
                MIGRATION_54_55.migrate(connection)
                connection.execSQL(
                    "INSERT INTO play_events (sourceId, songId, playedAt, title) VALUES (1, 'a', 10, 'A')",
                )
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM play_events"))
                connection.execSQL("DELETE FROM sources WHERE id = 1")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM play_events"))
            }
        }

    @Test
    fun thePendingListensMigrationAddsAnEmptyQueue() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 55)
                MIGRATION_55_56.migrate(connection)
                connection.execSQL(
                    "INSERT INTO pending_listens (listenedAt, trackName, artistName) VALUES (10, 'Song', 'Artist')",
                )
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM pending_listens WHERE releaseName IS NULL"))
            }
        }

    @Test
    fun theSimilarSongsMigrationAddsAnEmptyCascadingCache() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 56)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)")
                MIGRATION_56_57.migrate(connection)
                connection.execSQL(
                    "INSERT INTO similar_songs (sourceId, seedKind, seedId, position, songId, fetchedAt) " +
                        "VALUES (1, 'song', 'a', 0, 'b', 5)",
                )
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM similar_songs"))
                connection.execSQL("DELETE FROM sources WHERE id = 1")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM similar_songs"))
            }
        }

    @Test
    fun extensionBoundaryMigrationPreservesPlaybackAndStartsWithoutATail() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 57)
                connection.execSQL(
                    "INSERT INTO playback_cursor (id, queuePosition, positionMs, positionSongId, sourceLabel) " +
                        "VALUES (1, 12, 3456, 'song', 'Album')",
                )
                MIGRATION_57_58.migrate(connection)
                connection
                    .prepare(
                        "SELECT queuePosition, positionMs, positionSongId, sourceLabel, extensionStart FROM playback_cursor",
                    ).use { row ->
                        assertTrue(row.step())
                        assertEquals(12L, row.getLong(0))
                        assertEquals(3456L, row.getLong(1))
                        assertEquals("song", row.getText(2))
                        assertEquals("Album", row.getText(3))
                        assertTrue(row.isNull(4))
                    }
                connection.execSQL("UPDATE playback_cursor SET extensionStart = 50")
                assertEquals(50L, long(connection, "SELECT extensionStart FROM playback_cursor"))
            }
        }

    @Test
    fun everyExportedVersionIsCoveredByAContiguousMigrationChain() {
        val chain = MIGRATIONS.sortedBy { it.startVersion }
        assertEquals(versions.dropLast(1), chain.map { it.startVersion })
        assertEquals(versions.drop(1), chain.map { it.endVersion })
    }

    @Test
    fun theMigrationChainProducesTheCurrentSchema() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, versions.first())
                MIGRATIONS.sortedBy { it.startVersion }.forEach { it.migrate(migrated) }

                driver.open(":memory:").use { expected ->
                    applySchema(expected, versions.last())
                    assertEquals(schemaShape(expected), schemaShape(migrated))
                }
            }
        }

    @Test
    fun theMigrationChainCreatesViewsRoomAcceptsVerbatim() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, versions.first())
                MIGRATIONS.sortedBy { it.startVersion }.forEach { it.migrate(migrated) }

                val views = readSchema(versions.last()).getJSONObject("database").optJSONArray("views")
                val expected =
                    (0 until (views?.length() ?: 0)).associate { i ->
                        val view = checkNotNull(views).getJSONObject(i)
                        val name = view.getString("viewName")
                        name to view.getString("createSql").replace("\${VIEW_NAME}", name)
                    }
                val actual = mutableMapOf<String, String>()
                migrated.prepare("SELECT name, sql FROM sqlite_master WHERE type = 'view'").use { statement ->
                    while (statement.step()) actual[statement.getText(0)] = statement.getText(1)
                }
                assertTrue(expected.isNotEmpty())
                assertEquals(expected, actual)
            }
        }

    @Test
    fun theLibrarySortIndicesInheritCaseInsensitiveCollationAndDirection() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, versions.first())
                MIGRATIONS.sortedBy { it.startVersion }.forEach { it.migrate(migrated) }

                assertEquals("NOCASE", indexColumn(migrated, "index_albums_name", "sortName").collation)
                assertEquals("NOCASE", indexColumn(migrated, "index_albums_artist", "albumArtistSort").collation)
                assertEquals("NOCASE", indexColumn(migrated, "index_albums_artist", "sortName").collation)
                assertEquals(1, indexColumn(migrated, "index_albums_year", "year").descending)
                assertEquals("NOCASE", indexColumn(migrated, "index_albums_year", "sortName").collation)
                assertEquals(0, indexColumn(migrated, "index_albums_year", "sortName").descending)
                assertEquals(1, indexColumn(migrated, "index_albums_added", "created").descending)
                assertEquals(1, indexColumn(migrated, "index_albums_starred", "starred").descending)
                assertEquals(1, indexColumn(migrated, "index_albums_frequent", "playCount").descending)
                assertEquals(1, indexColumn(migrated, "index_albums_recent", "played").descending)
                assertEquals("NOCASE", indexColumn(migrated, "index_songs_starred", "sortName").collation)
                assertEquals(1, indexColumn(migrated, "index_songs_starred", "starred").descending)
                assertEquals("NOCASE", indexColumn(migrated, "index_songs_sortName", "sortName").collation)
                assertEquals("NOCASE", indexColumn(migrated, "index_songs_artistSort", "artistSort").collation)
                assertEquals("NOCASE", indexColumn(migrated, "index_artists_name", "sortName").collation)
                assertEquals(1, indexColumn(migrated, "index_artists_albumCount", "albumCount").descending)
                assertEquals(1, indexColumn(migrated, "index_artists_starred", "starred").descending)
                assertEquals(1, indexColumn(migrated, "index_artists_frequent", "playCount").descending)
                assertEquals(1, indexColumn(migrated, "index_artists_recent", "played").descending)
                assertEquals("NOCASE", indexColumn(migrated, "index_playlists_name", "name").collation)
                assertEquals(1, indexColumn(migrated, "index_playlists_added", "created").descending)
                assertEquals(1, indexColumn(migrated, "index_playlists_updated", "changed").descending)
            }
        }

    @Test
    fun thePlaylistChangedAndDurationColumnsSurviveTheRebuild() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, versions.first())
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) " +
                        "VALUES (1, 'server', 'http://localhost', 1, 100)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount, starred) " +
                        "VALUES (1, 'ar1', 'The Artist', 1, NULL)",
                )
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, coverArt, genre, year, " +
                        "starred, songCount, frequentRank, recentRank) " +
                        "VALUES (1, 'al1', 'ar1', 'The Album', 'The Artist', 101, NULL, NULL, 1999, 555, 1, NULL, NULL)",
                )
                migrated.execSQL(
                    "INSERT INTO playlists (sourceId, id, name, comment, coverArt, songCount, created) " +
                        "VALUES (1, 'pl1', 'The Playlist', NULL, NULL, 3, 102)",
                )

                MIGRATIONS.sortedBy { it.startVersion }.forEach { migration ->
                    migration.migrate(migrated)
                    when (migration.endVersion) {
                        5 -> {
                            migrated.execSQL("UPDATE playlists SET duration = 987654 WHERE id = 'pl1'")
                        }

                        8 -> {
                            migrated.execSQL("UPDATE playlists SET changed = 123456 WHERE id = 'pl1'")
                        }

                        11 -> {
                            migrated.execSQL("INSERT INTO discs (sourceId, albumId, disc, title) VALUES (1, 'al1', 2, 'The Disc')")
                        }

                        18 -> {
                            migrated.execSQL(
                                "INSERT INTO song_downloads (sourceId, songId, status, bytes, total) " +
                                    "VALUES (1, 's1', 'Completed', 10, 20)",
                            )
                        }
                    }
                }

                assertEquals("The Playlist", text(migrated, "SELECT name FROM playlists WHERE id = 'pl1'"))
                assertEquals(123456L, long(migrated, "SELECT changed FROM playlists WHERE id = 'pl1'"))
                assertEquals(987654L, long(migrated, "SELECT duration FROM playlists WHERE id = 'pl1'"))
                assertEquals("The Album", text(migrated, "SELECT name FROM albums WHERE id = 'al1'"))
                assertEquals(555L, long(migrated, "SELECT starred FROM albums WHERE id = 'al1'"))
                assertEquals("The Artist", text(migrated, "SELECT name FROM artists WHERE id = 'ar1'"))
                assertEquals("The Disc", text(migrated, "SELECT title FROM discs WHERE albumId = 'al1' AND disc = 2"))
                assertEquals("Completed", text(migrated, "SELECT status FROM song_downloads WHERE songId = 's1'"))
                assertEquals(10L, long(migrated, "SELECT bytes FROM song_downloads WHERE songId = 's1'"))
            }
        }

    @Test
    fun theCiphertextColumnArrivesEmptyAndThePlaintextSurvivesUntilItIsSealed() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 38)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO subsonic_sources (sourceId, username, password, useTokenAuth) VALUES (1, 'u', 'p', 1)",
                )

                MIGRATION_38_39.migrate(migrated)

                assertEquals("p", text(migrated, "SELECT password FROM subsonic_sources WHERE sourceId = 1"))
                assertEquals(
                    1L,
                    long(migrated, "SELECT COUNT(*) FROM subsonic_sources WHERE sourceId = 1 AND passwordCiphertext IS NULL"),
                )
            }
        }

    @Test
    fun theArtistBioTableStoresTheLatestBiography() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 34)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )

                MIGRATION_34_35.migrate(migrated)
                migrated.execSQL("INSERT INTO artist_bios (sourceId, artistId, biography) VALUES (1, 'ar1', 'Old')")
                migrated.execSQL("UPDATE artist_bios SET biography = 'New' WHERE sourceId = 1 AND artistId = 'ar1'")

                assertEquals("New", text(migrated, "SELECT biography FROM artist_bios WHERE artistId = 'ar1'"))
            }
        }

    @Test
    fun theArtistArtColumnsDefaultToEmptyAndAcceptValues() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 35)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount, starred) " +
                        "VALUES (1, 'ar1', 'Artist', 0, NULL)",
                )

                MIGRATION_35_36.migrate(migrated)

                assertEquals(1L, long(migrated, "SELECT artistImageUrl IS NULL FROM artists WHERE id = 'ar1'"))
                assertEquals("", text(migrated, "SELECT coverArts FROM artists WHERE id = 'ar1'"))
                assertEquals("", text(migrated, "SELECT downloadedCoverArts FROM artists WHERE id = 'ar1'"))
                migrated.execSQL(
                    "UPDATE artists SET artistImageUrl = 'http://img', coverArts = 'a\u001fb', " +
                        "downloadedCoverArts = 'c' WHERE id = 'ar1'",
                )
                assertEquals("http://img", text(migrated, "SELECT artistImageUrl FROM artists WHERE id = 'ar1'"))
                assertEquals("a\u001fb", text(migrated, "SELECT coverArts FROM artists WHERE id = 'ar1'"))
                assertEquals("c", text(migrated, "SELECT downloadedCoverArts FROM artists WHERE id = 'ar1'"))
            }
        }

    @Test
    fun theDownloadCollectionMigrationRecordsOnlyFullyDownloadedLists() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 52)
                migrated.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)")
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, coverArt, genre, " +
                        "year, starred, songCount) VALUES " +
                        "(1, 'full', NULL, 'Full', NULL, 0, NULL, NULL, NULL, NULL, 2), " +
                        "(1, 'partial', NULL, 'Partial', NULL, 0, NULL, NULL, NULL, NULL, 2)",
                )
                migrated.execSQL(
                    "INSERT INTO songs (sourceId, id, albumId, artistId, title) VALUES " +
                        "(1, 'f1', 'full', NULL, 'F1'), (1, 'f2', 'full', NULL, 'F2'), " +
                        "(1, 'p1', 'partial', NULL, 'P1'), (1, 'p2', 'partial', NULL, 'P2')",
                )
                migrated.execSQL(
                    "INSERT INTO playlists (sourceId, id, name, comment, coverArt, songCount, created) VALUES " +
                        "(1, 'pl-full', 'Full', NULL, NULL, 2, 0), (1, 'pl-partial', 'Partial', NULL, NULL, 2, 0), " +
                        "(1, 'pl-empty', 'Empty', NULL, NULL, 0, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO playlist_songs (sourceId, playlistId, songId, position) VALUES " +
                        "(1, 'pl-full', 'f1', 0), (1, 'pl-full', 'p1', 1), (1, 'pl-partial', 'p1', 0), (1, 'pl-partial', 'p2', 1)",
                )
                migrated.execSQL(
                    "INSERT INTO song_downloads (sourceId, songId, status, bytes, total) VALUES " +
                        "(1, 'f1', 'Completed', 1, 1), (1, 'f2', 'Running', 0, 1), (1, 'p1', 'Completed', 1, 1)",
                )

                MIGRATION_52_53.migrate(migrated)

                val recorded = mutableListOf<String>()
                migrated.prepare("SELECT kind || ':' || refId FROM download_collections ORDER BY kind, refId").use { row ->
                    while (row.step()) recorded += row.getText(0)
                }
                assertEquals(listOf("Album:full", "Playlist:pl-full"), recorded)
            }
        }

    @Test
    fun theArtistArtMigrationBackfillsExistingLibraries() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 35)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount, starred) " +
                        "VALUES (1, 'ar1', 'Artist', 3, NULL)",
                )
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, coverArt, genre, " +
                        "year, starred, songCount) VALUES " +
                        "(1, 'al1', 'ar1', 'Shared', 'Artist', 0, 'shared', NULL, 2020, NULL, 1), " +
                        "(1, 'al2', 'ar1', 'Shared Newer', 'Artist', 0, 'shared', NULL, 2021, NULL, 1), " +
                        "(1, 'al3', 'ar1', 'Other', 'Artist', 0, 'other', NULL, 2019, NULL, 1)",
                )
                migrated.execSQL(
                    "INSERT INTO songs (sourceId, id, albumId, artistId, title) VALUES " +
                        "(1, 's1', 'al1', 'ar1', 'One'), (1, 's2', 'al2', 'ar1', 'Two'), " +
                        "(1, 's3', 'al3', 'ar1', 'Three')",
                )
                migrated.execSQL(
                    "INSERT INTO song_downloads (sourceId, songId, status, bytes, total) VALUES " +
                        "(1, 's1', 'Completed', 1, 1), (1, 's2', 'Completed', 1, 1)",
                )

                MIGRATION_35_36.migrate(migrated)

                assertEquals("shared\u001fother", text(migrated, "SELECT coverArts FROM artists WHERE id = 'ar1'"))
                assertEquals("shared", text(migrated, "SELECT downloadedCoverArts FROM artists WHERE id = 'ar1'"))
            }
        }

    @Test
    fun theArtistSearchTriggersIgnoreArtOnlyUpdates() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 35)
                MIGRATION_35_36.migrate(migrated)

                assertTrue(artistSearchTriggersOptimized(migrated))
                assertTrue(
                    triggerSql(migrated, "room_fts_content_sync_artist_search_BEFORE_UPDATE")
                        .contains("UPDATE OF `name`, `sortName`"),
                )
                assertTrue(
                    triggerSql(migrated, "room_fts_content_sync_artist_search_AFTER_UPDATE")
                        .contains("UPDATE OF `name`, `sortName`"),
                )
            }
        }

    @Test
    fun theFreshDatabaseCallbackOptimizesTheArtistSearchTriggers() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, versions.last())
                connection.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                connection.execSQL(
                    "INSERT INTO library_artists (sourceId, id, name, albumCount, starred) " +
                        "VALUES (1, 'ar1', 'Artist', 0, NULL)",
                )

                ArtistSearchTriggerOptimization.onOpen(connection)
                assertTrue(artistSearchTriggersOptimized(connection))
                val before = long(connection, "SELECT total_changes()")
                connection.execSQL("UPDATE library_artists SET coverArts = 'a' WHERE id = 'ar1'")

                assertEquals(before + 1, long(connection, "SELECT total_changes()"))
            }
        }

    @Test
    fun theGenreBackfillTrimsAndSkipsBlankSingularGenres() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, versions.first())
                MIGRATIONS.filter { it.endVersion <= 23 }.sortedBy { it.startVersion }.forEach { it.migrate(migrated) }
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL("INSERT INTO songs (sourceId, id, title, genre) VALUES (1, 's1', 'Song', '  Rock ')")
                migrated.execSQL("INSERT INTO songs (sourceId, id, title, genre) VALUES (1, 's2', 'Blank', '   ')")

                MIGRATIONS.first { it.endVersion == 24 }.migrate(migrated)

                assertEquals("Rock", text(migrated, "SELECT genre FROM song_genres WHERE songId = 's1'"))
                assertEquals(0L, long(migrated, "SELECT COUNT(*) FROM song_genres WHERE songId = 's2'"))
            }
        }

    @Test
    fun theArtistSongCountBackfillCountsLegacyCredits() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 29)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL("INSERT INTO artists (sourceId, id, name, albumCount) VALUES (1, 'ar1', 'Album Artist', 1)")
                migrated.execSQL("INSERT INTO artists (sourceId, id, name, albumCount) VALUES (1, 'ar2', 'Guest', 0)")
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, songCount) " +
                        "VALUES (1, 'al1', 'ar1', 'Album', 'Album Artist', 0, 1)",
                )
                migrated.execSQL("INSERT INTO songs (sourceId, id, albumId, artistId, title) VALUES (1, 's1', 'al1', 'ar1', 'One')")
                migrated.execSQL("INSERT INTO songs (sourceId, id, albumId, artistId, title) VALUES (1, 's2', NULL, 'ar2', 'Two')")

                MIGRATION_29_30.migrate(migrated)

                assertEquals(1L, long(migrated, "SELECT songCount FROM artists WHERE id = 'ar1'"))
                assertEquals(1L, long(migrated, "SELECT songCount FROM artists WHERE id = 'ar2'"))
            }
        }

    @Test
    fun theSortNameBackfillUsesDisplayNamesAndArtistSortNames() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 30)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount) " +
                        "VALUES (1, 'ar1', 'Utada Hikaru', 1)",
                )
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, songCount) " +
                        "VALUES (1, 'al1', 'ar1', 'First Love', 'Utada Hikaru', 0, 1)",
                )
                migrated.execSQL(
                    "INSERT INTO songs (sourceId, id, albumId, artistId, title) " +
                        "VALUES (1, 's1', 'al1', 'ar1', 'Automatic')",
                )

                MIGRATION_30_31.migrate(migrated)

                assertEquals("Utada Hikaru", text(migrated, "SELECT sortName FROM artists WHERE id = 'ar1'"))
                assertEquals("First Love", text(migrated, "SELECT sortName FROM albums WHERE id = 'al1'"))
                assertEquals("Utada Hikaru", text(migrated, "SELECT albumArtistSort FROM albums WHERE id = 'al1'"))
                assertEquals("Automatic", text(migrated, "SELECT sortName FROM songs WHERE id = 's1'"))
                assertEquals("Utada Hikaru", text(migrated, "SELECT artistSort FROM songs WHERE id = 's1'"))
                assertEquals(1L, long(migrated, "SELECT COUNT(*) FROM artist_search WHERE artist_search MATCH 'utada'"))
                assertEquals(1L, long(migrated, "SELECT COUNT(*) FROM album_search WHERE album_search MATCH 'first'"))
                assertEquals(1L, long(migrated, "SELECT COUNT(*) FROM song_search WHERE song_search MATCH 'utada'"))
            }
        }

    @Test
    fun theArtistCreditedFlagsHideRowsWithoutCredits() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 31)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL("INSERT INTO artists (sourceId, id, name, albumCount) VALUES (1, 'a1', 'Alpha', 1)")
                migrated.execSQL("INSERT INTO artists (sourceId, id, name, albumCount) VALUES (1, 'combo', 'Alpha & Beta', 1)")
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, songCount) " +
                        "VALUES (1, 'al1', 'a1', 'Album', 'Alpha', 0, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO album_artists (sourceId, albumId, position, artistId, name) " +
                        "VALUES (1, 'al1', 0, 'a1', 'Alpha')",
                )
                migrated.execSQL(
                    "INSERT INTO songs (sourceId, id, albumId, artistId, title) VALUES (1, 's1', 'al1', 'a1', 'Song')",
                )
                migrated.execSQL(
                    "INSERT INTO song_artists (sourceId, songId, position, artistId, name) " +
                        "VALUES (1, 's1', 0, 'a1', 'Alpha')",
                )

                MIGRATION_31_32.migrate(migrated)

                assertEquals(1L, long(migrated, "SELECT credited FROM artists WHERE id = 'a1'"))
                assertEquals(0L, long(migrated, "SELECT credited FROM artists WHERE id = 'combo'"))
            }
        }

    @Test
    fun theCreditedBackfillKeepsArtistsVisibleWhileRelationsAreIncomplete() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 31)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL("INSERT INTO artists (sourceId, id, name, albumCount) VALUES (1, 'a1', 'Alpha', 1)")
                migrated.execSQL("INSERT INTO artists (sourceId, id, name, albumCount) VALUES (1, 'combo', 'Alpha & Beta', 1)")
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, songCount) " +
                        "VALUES (1, 'al1', 'a1', 'Album', 'Alpha', 0, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO album_artists (sourceId, albumId, position, artistId, name) " +
                        "VALUES (1, 'al1', 0, 'a1', 'Alpha')",
                )

                MIGRATION_31_32.migrate(migrated)

                assertEquals(1L, long(migrated, "SELECT credited FROM artists WHERE id = 'a1'"))
                assertEquals(1L, long(migrated, "SELECT credited FROM artists WHERE id = 'combo'"))
            }
        }

    @Test
    fun theCreditTotalsBackfillUsesEveryCreditedSong() =
        runTest {
            driver.open(":memory:").use { migrated ->
                applySchema(migrated, 33)
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://x', 1, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (2, 't', 'http://y', 1, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (3, 'u', 'http://z', 1, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount, songCount, playCount, played) " +
                        "VALUES (1, 'a1', 'Album Artist', 1, 0, 0, NULL)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount, songCount, playCount, played) " +
                        "VALUES (1, 'a2', 'Guest', 0, 0, 0, NULL)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount, songCount, playCount, played) " +
                        "VALUES (2, 'b1', 'Unsynced', 7, 6, 5, 100)",
                )
                migrated.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount, songCount, playCount, played) " +
                        "VALUES (3, 'c1', 'Track Only', 7, 6, 5, 100)",
                )
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, songCount) " +
                        "VALUES (1, 'al1', 'a1', 'Album', 'Album Artist', 0, 1)",
                )
                migrated.execSQL(
                    "INSERT INTO albums (sourceId, id, artistId, name, albumArtist, created, songCount) " +
                        "VALUES (1, 'al2', 'a2', 'Empty Album', 'Guest', 0, 0)",
                )
                migrated.execSQL(
                    "INSERT INTO album_artists (sourceId, albumId, position, artistId, name) " +
                        "VALUES (1, 'al1', 0, 'a1', 'Album Artist')",
                )
                migrated.execSQL(
                    "INSERT INTO songs (sourceId, id, albumId, artistId, title, playCount, played) " +
                        "VALUES (1, 's1', 'al1', 'a1', 'One', 4, 200)",
                )
                migrated.execSQL(
                    "INSERT INTO song_artists (sourceId, songId, position, artistId, name) " +
                        "VALUES (1, 's1', 0, 'a1', 'Album Artist')",
                )
                migrated.execSQL(
                    "INSERT INTO song_artists (sourceId, songId, position, artistId, name) " +
                        "VALUES (1, 's1', 1, 'a2', 'Guest')",
                )
                migrated.execSQL(
                    "INSERT INTO songs (sourceId, id, albumId, artistId, title, playCount, played) " +
                        "VALUES (3, 's3', NULL, 'c1', 'Three', 2, 50)",
                )
                migrated.execSQL(
                    "INSERT INTO song_artists (sourceId, songId, position, artistId, name) " +
                        "VALUES (3, 's3', 0, 'c1', 'Track Only')",
                )
                migrated.execSQL(
                    "INSERT INTO songs (sourceId, id, albumId, artistId, title, playCount, played) " +
                        "VALUES (3, 's4', 'missing', 'c1', 'Four', 3, 60)",
                )

                MIGRATION_33_34.migrate(migrated)

                assertEquals(1L, long(migrated, "SELECT songCount FROM artists WHERE id = 'a1'"))
                assertEquals(1L, long(migrated, "SELECT albumCount FROM artists WHERE id = 'a1'"))
                assertEquals(4L, long(migrated, "SELECT playCount FROM artists WHERE id = 'a1'"))
                assertEquals(200L, long(migrated, "SELECT played FROM artists WHERE id = 'a1'"))
                assertEquals(1L, long(migrated, "SELECT songCount FROM artists WHERE id = 'a2'"))
                assertEquals(2L, long(migrated, "SELECT albumCount FROM artists WHERE id = 'a2'"))
                assertEquals(4L, long(migrated, "SELECT playCount FROM artists WHERE id = 'a2'"))
                assertEquals(200L, long(migrated, "SELECT played FROM artists WHERE id = 'a2'"))
                assertEquals(6L, long(migrated, "SELECT songCount FROM artists WHERE id = 'b1'"))
                assertEquals(7L, long(migrated, "SELECT albumCount FROM artists WHERE id = 'b1'"))
                assertEquals(5L, long(migrated, "SELECT playCount FROM artists WHERE id = 'b1'"))
                assertEquals(100L, long(migrated, "SELECT played FROM artists WHERE id = 'b1'"))
                assertEquals(2L, long(migrated, "SELECT songCount FROM artists WHERE id = 'c1'"))
                assertEquals(0L, long(migrated, "SELECT albumCount FROM artists WHERE id = 'c1'"))
                assertEquals(5L, long(migrated, "SELECT playCount FROM artists WHERE id = 'c1'"))
                assertEquals(60L, long(migrated, "SELECT played FROM artists WHERE id = 'c1'"))
            }
        }

    private fun text(
        connection: SQLiteConnection,
        sql: String,
    ): String =
        connection.prepare(sql).use { statement ->
            check(statement.step()) { "No row for $sql" }
            statement.getText(0)
        }

    private fun long(
        connection: SQLiteConnection,
        sql: String,
    ): Long =
        connection.prepare(sql).use { statement ->
            check(statement.step()) { "No row for $sql" }
            statement.getLong(0)
        }

    private fun triggerSql(
        connection: SQLiteConnection,
        trigger: String,
    ): String =
        connection.prepare("SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = ?").use { statement ->
            statement.bindText(1, trigger)
            check(statement.step()) { "No trigger $trigger" }
            statement.getText(0)
        }

    private fun indexColumn(
        connection: SQLiteConnection,
        index: String,
        column: String,
    ): IndexColumn {
        connection.prepare("PRAGMA index_xinfo(`$index`)").use { statement ->
            while (statement.step()) {
                if (!statement.isNull(2) && statement.getText(2) == column) {
                    return IndexColumn(collation = statement.getText(4), descending = statement.getInt(3))
                }
            }
        }
        error("Column $column not found in index $index")
    }

    private data class IndexColumn(
        val collation: String,
        val descending: Int,
    )

    private fun applySchema(
        connection: SQLiteConnection,
        version: Int,
    ) {
        val entities = readSchema(version).getJSONObject("database").getJSONArray("entities")
        for (index in 0 until entities.length()) {
            val entity = entities.getJSONObject(index)
            val name = entity.getString("tableName")
            connection.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", name))
            val indices = entity.optJSONArray("indices")
            for (i in 0 until (indices?.length() ?: 0)) {
                connection.execSQL(checkNotNull(indices).getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", name))
            }
            val triggers = entity.optJSONArray("contentSyncTriggers") ?: continue
            for (i in 0 until triggers.length()) {
                connection.execSQL(triggers.getString(i))
            }
        }
    }

    @Test
    fun visibilityMigrationKeepsDownloadsAndRebuildsSearch() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 67)
                connection.execSQL("PRAGMA foreign_keys = ON")
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://s', 1, 0)")
                connection.execSQL("INSERT INTO music_folders VALUES (1, 'b', 'B', 0, 0)")
                connection.execSQL(
                    "INSERT INTO albums (sourceId, id, name, created, songCount, libraryId) VALUES (1, 'a', 'Album', 0, 1, 'b')",
                )
                connection.execSQL("INSERT INTO songs (sourceId, id, title, albumId, libraryId) VALUES (1, 's', 'Track', 'a', 'b')")
                connection.execSQL("INSERT INTO song_downloads (sourceId, songId, status) VALUES (1, 's', 'Completed')")
                val rowId = long(connection, "SELECT rowid FROM songs")

                MIGRATION_67_68.migrate(connection)

                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM songs"))
                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM song_downloads"))
                connection.execSQL("UPDATE music_folders SET enabled = 1")
                assertEquals(rowId, long(connection, "SELECT rowid FROM songs"))
                assertEquals(rowId, long(connection, "SELECT rowid FROM song_search WHERE song_search MATCH 'Track'"))
                connection.execSQL("UPDATE library_songs SET title = 'Updated'")
                assertEquals(rowId, long(connection, "SELECT rowid FROM song_search WHERE song_search MATCH 'Updated'"))
                connection.execSQL("DELETE FROM library_songs")
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM song_search WHERE song_search MATCH 'Updated'"))
                assertEquals(0L, long(connection, "SELECT COUNT(*) FROM song_downloads"))
            }
        }

    @Test
    fun artistVisibilityMigrationRebuildsSearchAndRefreshesDisabledSourceAggregates() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 67)
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://s', 1, 0)")
                connection.execSQL("INSERT INTO music_folders VALUES (1, 'a', 'A', 0, 1), (1, 'b', 'B', 1, 0)")
                connection.execSQL(
                    "INSERT INTO artists (sourceId, id, name, albumCount) VALUES (1, 'shared', 'Shared', 2), (1, 'hidden', 'Hidden', 1)",
                )
                connection.execSQL(
                    "INSERT INTO albums (sourceId, id, name, artistId, created, songCount, libraryId) " +
                        "VALUES (1, 'a', 'A', 'shared', 0, 1, 'a'), (1, 'b', 'B', 'shared', 0, 1, 'b')",
                )
                connection.execSQL("INSERT INTO song_artists VALUES (1, 's', 0, 'hidden', 'Hidden')")
                connection.execSQL("INSERT INTO songs (sourceId, id, title, albumId, libraryId) VALUES (1, 's', 'Track', 'b', 'b')")
                val rowId = long(connection, "SELECT rowid FROM artists WHERE id = 'shared'")

                MIGRATION_67_68.migrate(connection)
                MIGRATION_68_69.migrate(connection)

                assertEquals(1L, long(connection, "SELECT COUNT(*) FROM artists"))
                assertEquals(1L, long(connection, "SELECT albumCount FROM artists WHERE id = 'shared'"))
                assertEquals(rowId, long(connection, "SELECT rowid FROM artist_search WHERE artist_search MATCH 'Shared'"))
                connection.execSQL("UPDATE library_artists SET name = 'Updated' WHERE id = 'shared'")
                assertEquals(rowId, long(connection, "SELECT rowid FROM artist_search WHERE artist_search MATCH 'Updated'"))
                connection.execSQL("UPDATE music_folders SET enabled = 1 WHERE id = 'b'")
                assertEquals(2L, long(connection, "SELECT COUNT(*) FROM artists"))
            }
        }

    @Test
    fun measuredHistoryMigrationPreservesLegacyPlaySnapshots() =
        runTest {
            driver.open(":memory:").use { connection ->
                applySchema(connection, 70)
                connection.execSQL("INSERT INTO sources (id, name, address, isActive, createdAt) VALUES (1, 's', 'http://s', 1, 0)")
                connection.execSQL(
                    "INSERT INTO play_events (id, sourceId, songId, playedAt, title, durationMs) " +
                        "VALUES (42, 1, 'track', 10, 'Track', 180000)",
                )

                MIGRATION_70_71.migrate(connection)

                connection
                    .prepare("SELECT id, playedAt, durationMs, listenedMs, libraryId, artistId, albumId, genre FROM play_events")
                    .use { row ->
                        assertTrue(row.step())
                        assertEquals(listOf(42L, 10L, 180_000L), (0..2).map { row.getLong(it) })
                        assertTrue((3..7).all { row.isNull(it) })
                    }
            }
        }

    private fun readSchema(version: Int): JSONObject = JSONObject(File(schemaDirectory, "$version.json").readText())

    private fun schemaShape(connection: SQLiteConnection): Map<String, TableShape> {
        val tableNames = mutableListOf<String>()
        connection.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { statement ->
            while (statement.step()) tableNames += statement.getText(0)
        }
        return tableNames
            .filterNot { it.startsWith("sqlite_") }
            .associateWith { table -> tableShape(connection, table) }
    }

    private fun tableShape(
        connection: SQLiteConnection,
        table: String,
    ): TableShape {
        val columns = linkedMapOf<String, String>()
        connection.prepare("PRAGMA table_info(`$table`)").use { statement ->
            while (statement.step()) {
                val default = if (statement.isNull(4)) "" else statement.getText(4)
                columns[statement.getText(1)] =
                    "${statement.getText(2)}/${statement.getInt(3)}/${statement.getInt(5)}/$default"
            }
        }
        val foreignKeys = linkedMapOf<String, String>()
        connection.prepare("PRAGMA foreign_key_list(`$table`)").use { statement ->
            while (statement.step()) {
                foreignKeys[statement.getText(3)] =
                    "${statement.getText(2)}.${statement.getText(4)}/${statement.getText(5)}/${statement.getText(6)}"
            }
        }
        val indices = linkedMapOf<String, String>()
        connection.prepare("PRAGMA index_list(`$table`)").use { statement ->
            while (statement.step()) {
                val name = statement.getText(1)
                val columns = mutableListOf<String>()
                connection.prepare("PRAGMA index_info(`$name`)").use { info ->
                    while (info.step()) columns += info.getText(2)
                }
                indices[name] = "${statement.getInt(2)}:${columns.joinToString(",")}"
            }
        }
        return TableShape(columns, foreignKeys, indices)
    }

    private data class TableShape(
        val columns: Map<String, String>,
        val foreignKeys: Map<String, String>,
        val indices: Map<String, String>,
    )

    private companion object {
        const val SCHEMA_PATH = "com.subtracks.data.db.SubtracksDatabase"
    }
}
