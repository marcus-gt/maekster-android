package com.subtracks.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import com.subtracks.TEST_TIMEOUT_MS
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.model.Artist
import com.subtracks.data.model.Source
import com.subtracks.data.model.SubsonicSource
import com.subtracks.data.model.coverArtKey
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.FakeCredentialStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AutoArtworkTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = fakeUserPreferences()
    private val requested = CopyOnWriteArrayList<String>()
    private val served = mutableMapOf<String, Int>()
    private lateinit var db: SubtracksDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var sources: SourceRepository
    private lateinit var dir: File
    private lateinit var loader: ImageLoader
    private lateinit var artwork: AutoArtwork

    @Before
    fun setUp() {
        dir = File(context.cacheDir, "auto-art-${System.nanoTime()}")
        db = createTestDatabase()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        sources = SourceRepository(db, OkHttpClient(), prefs, ArtworkStore(dir.resolve("downloads")), FakeCredentialStore(), scope = scope)
        // Stands in for the network: records each request and serves a solid colour for known cover ids.
        val network =
            Interceptor { chain ->
                val data = chain.request.data.toString()
                requested += data
                val id = Uri.parse(data).getQueryParameter("id")
                val color = served[id]
                if (color == null) {
                    ErrorResult(null, chain.request, IllegalStateException("not found"))
                } else {
                    SuccessResult(solid(color).asImage(), chain.request, DataSource.NETWORK)
                }
            }
        loader =
            ImageLoader
                .Builder(context)
                .diskCache { DiskCache.Builder().directory(dir.resolve("coil").toOkioPath()).build() }
                .components { add(network) }
                .build()
        artwork = AutoArtwork(context, sources, db, { loader }, dir = dir.resolve("out"))
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "home", "http://127.0.0.1:9/", isActive = true, createdAt = 0))
            db.sourcesDao().upsertSubsonicSource(SubsonicSource(1, "driver", "s3cret-pass", useTokenAuth = false))
            withTimeout(TEST_TIMEOUT_MS) { sources.activeSource.first { it == 1L } }
        }
    }

    @After
    fun tearDown() {
        cancelAndJoinBlocking(scope)
        db.close()
        dir.deleteRecursively()
    }

    @Test
    fun artworkUrisCarryOnlyIdentityNeverTheServerOrItsCredentials() {
        val cover = AutoArtUris.cover(context, 1, "al-1/front")
        val artist = AutoArtUris.artist(context, 1, "ar 1")
        // The server URL the phone loads does carry them, so the car must never see it.
        val serverUrl = requireNotNull(sources.coverArtForSource(1, "al-1/front", thumbnail = true)).url
        assertTrue(serverUrl.contains("driver"))
        for (uri in listOf(cover, artist)) {
            assertEquals("content", uri.scheme)
            assertEquals("${context.packageName}.autoart", uri.authority)
            for (secret in listOf("127.0.0.1", "driver", "s3cret", "rest", "u=", "p=", "t=", "s=")) {
                assertFalse("$uri leaks $secret", uri.toString().contains(secret))
            }
        }
        assertEquals(listOf("cover", "1", "al-1/front"), cover.pathSegments)
        assertEquals(listOf("artist", "1", "ar 1"), artist.pathSegments)
    }

    @Test
    fun aCoverIsRenderedFromTheServerThroughTheSharedLoader() =
        runBlocking {
            served["al-1"] = Color.RED

            val file = artwork.file(AutoArtUris.cover(context, 1, "al-1"))

            assertNotEquals(artwork.placeholder(), file)
            val image = decode(file)
            assertEquals(320, image.width)
            assertTrue(isRed(image.getPixel(160, 160)))
        }

    @Test
    fun unknownStaleOrMalformedIdsGetThePlaceholderWithoutThrowing() =
        runBlocking {
            served["al-1"] = Color.RED
            val placeholder = artwork.placeholder()
            val authority = AutoArtUris.authority(context)

            assertEquals(placeholder, artwork.file(AutoArtUris.cover(context, 1, "missing")))
            assertEquals(placeholder, artwork.file(AutoArtUris.cover(context, 2, "al-1")))
            assertEquals(placeholder, artwork.file(AutoArtUris.artist(context, 1, "nobody")))
            assertEquals(placeholder, artwork.file(Uri.parse("content://$authority/cover/x/al-1")))
            assertEquals(placeholder, artwork.file(Uri.parse("content://$authority/song/1/al-1")))
            assertEquals(placeholder, artwork.file(Uri.parse("content://elsewhere/cover/1/al-1")))
            assertTrue(decode(placeholder).width > 0)
        }

    @Test
    fun offlineModeServesTheDiskCacheWithoutTouchingTheNetwork() =
        runBlocking {
            cache(coverArtKey(1, "al-2", thumbnail = true), solid(Color.BLUE))
            prefs.setOfflineMode(true)
            withTimeout(TEST_TIMEOUT_MS) { sources.offline.first { it } }

            val file = artwork.file(AutoArtUris.cover(context, 1, "al-2"))

            assertNotEquals(artwork.placeholder(), file)
            assertTrue(isBlue(decode(file).getPixel(160, 160)))
            assertEquals(emptyList<String>(), requested)
        }

    @Test
    fun anArtistWithoutItsOwnImageGetsTheCoverCollageAsOnThePhone() =
        runBlocking {
            served["c1"] = Color.RED
            served["c2"] = Color.BLUE
            db.libraryDao().upsertArtists(listOf(Artist(1, "ar1", "Band", 2, null, coverArts = listOf("c1", "c2"))))

            val image = decode(artwork.file(AutoArtUris.artist(context, 1, "ar1")))

            assertTrue(isRed(image.getPixel(60, 160)))
            assertTrue(isBlue(image.getPixel(260, 160)))
        }

    @Test
    fun actionIconsAreBundledResourceUrisThatResolveToTheirVectors() {
        for (icon in AutoIcon.entries) {
            val uri = AutoArtUris.icon(context, icon)
            assertEquals("android.resource", uri.scheme)
            val (type, name) = uri.pathSegments
            assertEquals("drawable", type)
            assertEquals(icon.name, icon.drawable, context.resources.getIdentifier(name, type, uri.authority))
        }
    }

    private fun cache(
        key: String,
        bitmap: Bitmap,
    ) {
        val cache = requireNotNull(loader.diskCache)
        val editor = requireNotNull(cache.openEditor(key))
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
        cache.fileSystem.write(editor.data) { write(bytes) }
        editor.commit()
    }

    private fun solid(color: Int): Bitmap = createBitmap(400, 400).apply { eraseColor(color) }

    private fun decode(file: File): Bitmap = requireNotNull(BitmapFactory.decodeFile(file.path)) { "$file is not an image" }

    private fun isRed(pixel: Int) = Color.red(pixel) > 200 && Color.green(pixel) < 60 && Color.blue(pixel) < 60

    private fun isBlue(pixel: Int) = Color.blue(pixel) > 200 && Color.red(pixel) < 60 && Color.green(pixel) < 60
}
