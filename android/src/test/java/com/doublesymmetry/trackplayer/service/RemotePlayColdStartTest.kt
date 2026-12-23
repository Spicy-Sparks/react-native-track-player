package com.doublesymmetry.trackplayer.service

import android.app.Application
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.doublesymmetry.trackplayer.TrackPlayerReactHostProvider
import com.doublesymmetry.trackplayer.module.MusicEvents
import com.doublesymmetry.trackplayer.utils.PendingRemoteRequest
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.JavaOnlyMap
import com.facebook.react.bridge.WritableMap
import com.facebook.react.internal.featureflags.ReactNativeFeatureFlags
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * A request to play that finds the service up and no JS behind it, on the real
 * MusicService: the process was started by whoever asks, as Gemini does in Android Auto
 * while Lyra is not the car's current media app (124ckhdh402).
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = RemotePlayColdStartTest.App::class,
    shadows = [RemotePlayColdStartTest.JvmArguments::class]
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

    private val app get() = RuntimeEnvironment.getApplication() as App
    private lateinit var service: MusicService
    private lateinit var session: MediaLibrarySession
    private lateinit var callback: MediaLibrarySession.Callback

    @Before
    fun setUp() {
        useJvmFeatureFlags()
        PendingRemoteRequest.take()
        service = Robolectric.buildService(MusicService::class.java).create().get()
        session = MusicService::class.java.getDeclaredField("mediaSession")
            .apply { isAccessible = true }.get(service) as MediaLibrarySession
        callback = Class.forName("${MusicService::class.java.name}\$APMMediaSessionCallback")
            .getDeclaredConstructor(MusicService::class.java)
            .apply { isAccessible = true }.newInstance(service) as MediaLibrarySession.Callback
    }

    @After
    fun tearDown() {
        PendingRemoteRequest.take()
    }

    @Test
    fun aVoiceSearchFromTheGoogleAppStartsJsAndWaitsForIt() {
        val gemini = controller("com.google.android.googlequicksearchbox")
        callback.onConnect(session, gemini)
        assertEquals("connecting alone starts nothing for the Google app", 0, app.starts)

        ask(gemini, search("Albachiara Vasco Rossi"))

        assertEquals(1, app.starts)
        val (event, data) = PendingRemoteRequest.take()!!
        assertEquals(MusicEvents.BUTTON_PLAY_FROM_SEARCH, event)
        assertEquals("Albachiara Vasco Rossi", data.getString("query"))
    }

    @Test
    fun aPickedItemStartsJsToo() {
        ask(controller("com.example.unknown"), MediaItem.Builder().setMediaId("track-1").build())

        assertEquals(1, app.starts)
        val (event, data) = PendingRemoteRequest.take()!!
        assertEquals(MusicEvents.BUTTON_PLAY_FROM_ID, event)
        assertEquals("track-1", data.getString("id"))
    }

    @Test
    fun requestsMadeWhileJsStartsDoNotStartItAgainAndTheLastOneIsKept() {
        val gemini = controller("com.google.android.googlequicksearchbox")
        ask(gemini, search("La solitudine"))
        ask(gemini, search("Azzurro"))

        assertEquals(1, app.starts)
        assertEquals("Azzurro", PendingRemoteRequest.take()!!.second.getString("query"))
    }

    @Test
    fun aRequestWithNothingToPlayStartsNothing() {
        callback.onSetMediaItems(session, controller("com.example.unknown"), mutableListOf(), 0, 0L)

        assertEquals(0, app.starts)
        assertNull(PendingRemoteRequest.take())
    }

    private fun ask(from: MediaSession.ControllerInfo, item: MediaItem) {
        callback.onSetMediaItems(session, from, mutableListOf(item), 0, 0L)
    }

    private fun search(query: String): MediaItem = MediaItem.Builder()
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(query).build())
        .build()

    private fun controller(packageName: String): MediaSession.ControllerInfo =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            packageName, 1, 1, 1, 1, true, Bundle.EMPTY
        )

    /** The feature flags ask native code, which a JVM test does not have: their own defaults instead. */
    private fun useJvmFeatureFlags() {
        val accessor = Class.forName(
            "com.facebook.react.internal.featureflags.ReactNativeFeatureFlagsLocalAccessor"
        ).getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val setter = ReactNativeFeatureFlags::class.java.methods.first { it.name.startsWith("setAccessorProvider") }
        setter.invoke(ReactNativeFeatureFlags, { accessor })
        ReactNativeFeatureFlags.override(
            com.facebook.react.internal.featureflags.ReactNativeNewArchitectureFeatureFlagsDefaults()
        )
    }
}
