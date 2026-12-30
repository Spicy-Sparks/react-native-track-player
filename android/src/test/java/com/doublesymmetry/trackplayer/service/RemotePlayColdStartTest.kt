package com.doublesymmetry.trackplayer.service

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession as MediaSession3
import com.doublesymmetry.trackplayer.TrackPlayerReactHostProvider
import com.doublesymmetry.trackplayer.module.MusicEvents
import com.doublesymmetry.trackplayer.utils.PendingRemoteRequest
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.JavaOnlyMap
import com.facebook.react.bridge.WritableMap
import com.facebook.react.internal.featureflags.ReactNativeFeatureFlags
import com.facebook.react.internal.featureflags.ReactNativeNewArchitectureFeatureFlagsDefaults
import java.lang.reflect.Proxy
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaSession

/**
 * A song asked for when the service is up and no JS is behind it: the process was started by
 * whoever asks, as Gemini does in Android Auto while the app is not the car's current media
 * app (124ckhdh402). The requests go through media3's own session, on the real MusicService.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = RemotePlayColdStartTest.App::class,
    shadows = [RemotePlayColdStartTest.JvmArguments::class, RemotePlayColdStartTest.AskedSession::class]
)
class RemotePlayColdStartTest {

    /** An app whose React host was never built, and which counts who starts it. */
    class App : Application(), ReactApplication, TrackPlayerReactHostProvider {
        var starts = 0
        override val existingReactHost: ReactHost? = null
        override val reactHost: ReactHost = Proxy.newProxyInstance(
            ReactHost::class.java.classLoader, arrayOf(ReactHost::class.java)
        ) { _, method, _ ->
            if (method.name == "start") starts += 1
            null
        } as ReactHost
    }

    /** The headless task's config is a native map in the app, and a plain Java one here. */
    @Implements(Arguments::class)
    class JvmArguments {
        companion object {
            @JvmStatic
            @Implementation
            fun createMap(): WritableMap = JavaOnlyMap()
        }
    }

    /** The system's session, which says who is asking. */
    @Implements(MediaSession::class)
    class AskedSession : ShadowMediaSession() {
        @Implementation
        fun getCurrentControllerInfo(): MediaSessionManager.RemoteUserInfo = asking

        companion object {
            lateinit var asking: MediaSessionManager.RemoteUserInfo
        }
    }

    private val app get() = RuntimeEnvironment.getApplication() as App
    private lateinit var service: MusicService
    private lateinit var session: MediaLibrarySession

    @Before
    fun setUp() {
        useJvmFeatureFlags()
        PendingRemoteRequest.take()
        shadowOf(app.packageManager).setPackagesForUid(GOOGLE_UID, GOOGLE_APP)
        shadowOf(app.packageManager).setPackagesForUid(OTHER_UID, "com.example.other")
        AskedSession.asking = MediaSessionManager.RemoteUserInfo(GOOGLE_APP, 1, GOOGLE_UID)
        service = Robolectric.buildService(MusicService::class.java).create().get()
        session = MusicService::class.java.getDeclaredField("mediaSession")
            .apply { isAccessible = true }.get(service) as MediaLibrarySession
    }

    @After
    fun tearDown() {
        PendingRemoteRequest.take()
    }

    @Test
    fun aSongAskedByTheGoogleAppStartsJsAndWaitsForIt() {
        ask("onPlayFromSearch", "Albachiara Vasco Rossi")

        assertEquals(1, app.starts)
        val (event, data) = PendingRemoteRequest.take()!!
        assertEquals(MusicEvents.BUTTON_PLAY_FROM_SEARCH, event)
        assertEquals("Albachiara Vasco Rossi", data.getString("query"))
    }

    /** "Beatrice" can be a song or a playlist: the words do not tell, the assistant can. */
    @Test
    fun aPlaylistAskedByNameReachesJsAsAPlaylist() {
        val data = asked("Beatrice", MediaStore.EXTRA_MEDIA_FOCUS to MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE,
            MediaStore.EXTRA_MEDIA_PLAYLIST to "Beatrice")

        assertEquals(mapOf("query" to "Beatrice", "focus" to "playlist", "playlist" to "Beatrice"), data)
    }

    @Test
    fun aSongReachesJsWithItsTitleArtistAndAlbum() {
        val data = asked("Albachiara Vasco Rossi", MediaStore.EXTRA_MEDIA_FOCUS to "vnd.android.cursor.item/audio",
            MediaStore.EXTRA_MEDIA_TITLE to "Albachiara", MediaStore.EXTRA_MEDIA_ARTIST to "Vasco Rossi",
            MediaStore.EXTRA_MEDIA_ALBUM to "Non siamo mica gli americani!")

        assertEquals(mapOf("query" to "Albachiara Vasco Rossi", "focus" to "song", "title" to "Albachiara",
            "artist" to "Vasco Rossi", "album" to "Non siamo mica gli americani!"), data)
    }

    @Test
    fun anArtistAnAlbumAndAGenreSayWhatTheyAre() {
        for ((type, focus) in listOf(
            MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE to "artist",
            MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE to "album",
            MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE to "genre"
        )) assertEquals(focus, asked("Vasco Rossi", MediaStore.EXTRA_MEDIA_FOCUS to type)["focus"])
    }

    /** What Gemini sends for a song: the kind is "anything", and it names nothing. */
    @Test
    fun plainWordsReachJsAsBefore() {
        val words = mapOf("query" to "Albachiara Vasco Rossi")

        assertEquals(words, asked("Albachiara Vasco Rossi"))
        assertEquals(words, asked("Albachiara Vasco Rossi", MediaStore.EXTRA_MEDIA_FOCUS to "vnd.android.cursor.item/*",
            "android.intent.extra.user_query_language" to "it-IT", MediaStore.EXTRA_MEDIA_PLAYLIST to " "))
    }

    /** They come from another app, and Android reads them only when somebody looks inside. */
    @Test
    fun extrasThatCannotBeReadLeaveTheWords() {
        ask("onPlayFromSearch", "Azzurro", unreadable())

        assertEquals("Azzurro", PendingRemoteRequest.take()!!.second.getString("query"))
    }

    @Test
    fun aSongTheGoogleAppOnlyPreparesStartsNothingAndIsNotKept() {
        ask("onPrepareFromSearch", "Albachiara Vasco Rossi")

        assertEquals(0, app.starts)
        assertNull("or it would play once the app is opened", PendingRemoteRequest.take())
    }

    @Test
    fun aSongPreparedAfterTheOneToPlayDoesNotTakeItsPlace() {
        ask("onPlayFromSearch", "La solitudine")
        ask("onPrepareFromSearch", "Azzurro")

        assertEquals(1, app.starts)
        assertEquals("La solitudine", PendingRemoteRequest.take()!!.second.getString("query"))
    }

    @Test
    fun aPauseInTheSameGroupStartsNothing() {
        val google = controller(MediaSession3.ControllerInfo.LEGACY_CONTROLLER_VERSION)
        callback.onSetMediaItems(session, google, mutableListOf(song("Azzurro")), C.INDEX_UNSET, C.TIME_UNSET)
        session.player.prepare()
        session.player.pause()
        callback.onPlayerInteractionFinished(session, google, Player.Commands.Builder()
            .addAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_PREPARE, Player.COMMAND_PLAY_PAUSE).build())

        assertEquals(0, app.starts)
        assertNull(PendingRemoteRequest.take())
    }

    @Test
    fun aRequestCutShortLeavesNothingBehind() {
        val google = controller(MediaSession3.ControllerInfo.LEGACY_CONTROLLER_VERSION)
        callback.onSetMediaItems(session, google, mutableListOf(song("Azzurro")), C.INDEX_UNSET, C.TIME_UNSET)
        shadowOf(Looper.getMainLooper()).idle()

        session.player.play()

        assertTrue("the next play is the placeholder's own again", session.player.playWhenReady)
        assertEquals(0, app.starts)
        assertNull(PendingRemoteRequest.take())
    }

    @Test
    fun aMedia3ControllerIsAnsweredAsBefore() {
        callback.onSetMediaItems(session, controller(1), mutableListOf(song("Azzurro")), C.INDEX_UNSET, C.TIME_UNSET)

        assertEquals("Azzurro", PendingRemoteRequest.take()!!.second.getString("query"))
    }

    @Test
    fun theSessionStandsStillWhileJsStarts() {
        ask("onPlayFromSearch", "Albachiara Vasco Rossi")

        assertEquals(Player.STATE_IDLE, session.player.playbackState)
        assertFalse(session.player.playWhenReady)
    }

    @Test
    fun anotherAppStartsNothing() {
        AskedSession.asking = MediaSessionManager.RemoteUserInfo("com.example.other", 1, OTHER_UID)
        ask("onPlayFromSearch", "Albachiara Vasco Rossi")

        assertEquals(0, app.starts)
    }

    @Test
    fun anotherAppUnderTheGoogleAppsNameStartsNothing() {
        AskedSession.asking = MediaSessionManager.RemoteUserInfo(GOOGLE_APP, 1, OTHER_UID)
        ask("onPlayFromSearch", "Albachiara Vasco Rossi")

        assertEquals(0, app.starts)
    }

    @Test
    fun aTvStartsNothing() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        ask("onPlayFromSearch", "Albachiara Vasco Rossi")

        assertEquals(0, app.starts)
    }

    @Test
    fun aSecondRequestStartsNothingMoreAndIsTheOneKept() {
        ask("onPlayFromSearch", "La solitudine")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        val notification = shadowOf(service).lastForegroundNotification
        assertNotNull("the service went foreground for the first request", notification)

        ask("onPlayFromSearch", "Azzurro")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))

        assertEquals(1, app.starts)
        assertSame("and not again for the second", notification, shadowOf(service).lastForegroundNotification)
        assertEquals("Azzurro", PendingRemoteRequest.take()!!.second.getString("query"))
    }

    /**
     * Android binds the service for the car once and keeps handing out that binder for as long as
     * the service lives, and the binder belongs to one session. The task can go before the player
     * is set up: swiped from the recents with music in the car, the app kills its process inside
     * onTaskRemoved, and Android restarts the service for the car and can make the call again.
     */
    @Test
    fun theCarKeepsItsSessionWhenTheTaskGoesBeforeThePlayerIsSetUp() {
        val car = bindAsTheCarDoes()
        assertNotNull(car)

        service.onTaskRemoved(Intent())

        assertSame("the car still holds the first one", car, bindAsTheCarDoes())
    }

    private fun bindAsTheCarDoes() = service.onBind(Intent("android.media.browse.MediaBrowserService"))

    /** What the system's session tells media3's, which keeps it to itself. */
    private fun ask(method: String, query: String, extras: Bundle = Bundle.EMPTY) {
        val stub = inside(inside(session, "impl"), "sessionLegacyStub")
        stub.javaClass.getMethod(method, String::class.java, Bundle::class.java)
            .apply { isAccessible = true }.invoke(stub, query, extras)
    }

    /** What JS gets of a request with these extras, but for its number. */
    private fun asked(query: String, vararg extras: Pair<String, String>): Map<String, String?> {
        ask("onPlayFromSearch", query, Bundle().apply { extras.forEach { (key, value) -> putString(key, value) } })
        val (event, data) = PendingRemoteRequest.take()!!
        assertEquals(MusicEvents.BUTTON_PLAY_FROM_SEARCH, event)
        return (data.keySet() - PendingRemoteRequest.SEQ_KEY).associateWith { data.getString(it) }
    }

    /** A bundle as another process sends it, with a value of no known type inside. */
    private fun unreadable(): Bundle {
        val content = Parcel.obtain().apply {
            writeInt(1)
            writeString(MediaStore.EXTRA_MEDIA_FOCUS)
            writeInt(9999)
        }
        return Parcel.obtain().run {
            writeInt(content.dataSize())
            writeInt(BUNDLE_MAGIC)
            appendFrom(content, 0, content.dataSize())
            setDataPosition(0)
            readBundle(null)!!
        }
    }

    private val callback get() = inside(inside(session, "impl"), "callback") as MediaLibrarySession.Callback

    private fun inside(owner: Any, name: String): Any =
        generateSequence<Class<*>>(owner.javaClass) { it.superclass }
            .firstNotNullOf { type -> type.declaredFields.firstOrNull { it.name == name } }
            .apply { isAccessible = true }.get(owner)!!

    private fun controller(version: Int) = MediaSession3.ControllerInfo.createTestOnlyControllerInfo(
        GOOGLE_APP, 1, GOOGLE_UID, version, 0, false, Bundle.EMPTY
    )

    private fun song(query: String) = MediaItem.Builder()
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(query).build())
        .build()

    /** The feature flags ask native code, which a JVM test does not have: their own defaults instead. */
    private fun useJvmFeatureFlags() {
        val accessor = Class.forName(
            "com.facebook.react.internal.featureflags.ReactNativeFeatureFlagsLocalAccessor"
        ).getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val setter = ReactNativeFeatureFlags::class.java.methods.first { it.name.startsWith("setAccessorProvider") }
        setter.invoke(ReactNativeFeatureFlags, { accessor })
        ReactNativeFeatureFlags.override(ReactNativeNewArchitectureFeatureFlagsDefaults())
    }

    private companion object {
        const val GOOGLE_APP = "com.google.android.googlequicksearchbox"
        const val GOOGLE_UID = 10_100
        const val OTHER_UID = 10_200
        const val BUNDLE_MAGIC = 0x4C444E42 // "BNDL"
    }
}
