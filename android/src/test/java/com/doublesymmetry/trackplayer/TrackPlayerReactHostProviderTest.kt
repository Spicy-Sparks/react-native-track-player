package com.doublesymmetry.trackplayer

import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class TrackPlayerReactHostProviderTest {
    private fun host() = Proxy.newProxyInstance(
        ReactHost::class.java.classLoader, arrayOf(ReactHost::class.java)
    ) { _, _, _ -> error("Looking up a host must not start React") } as ReactHost

    private class LazyApp(factory: () -> ReactHost) : ReactApplication, TrackPlayerReactHostProvider {
        private val delegate = lazy(factory)
        override val reactHost by delegate
        override val existingReactHost: ReactHost?
            get() = if (delegate.isInitialized()) delegate.value else null
    }

    @Test
    fun coldEventsDoNotBuildPackages() {
        val app = LazyApp { error("Event created a host") }
        repeat(5) { assertNull(app.reactHostForEvent()) }
    }

    @Test
    fun aTaskCanStillCreateTheHostAfterAColdEvent() {
        var creations = 0
        val app = LazyApp { creations++; host() }
        assertNull(app.reactHostForEvent())
        val started = app.reactHost
        repeat(5) { assertSame(started, app.reactHostForEvent()) }
        assertEquals(1, creations)
    }

    @Test
    fun eventLookupDoesNotCacheAStaleHost() {
        val app = object : ReactApplication, TrackPlayerReactHostProvider {
            override val reactHost: ReactHost get() = error("Event used the starting getter")
            override var existingReactHost: ReactHost? = host()
        }
        assertSame(app.existingReactHost, app.reactHostForEvent())
        app.existingReactHost = null
        assertNull(app.reactHostForEvent())
        app.existingReactHost = host()
        assertSame(app.existingReactHost, app.reactHostForEvent())
    }

    @Test
    fun applicationsWithoutTheProviderKeepTheirUsualLookup() {
        val app = object : ReactApplication {
            override val reactHost = host()
        }
        assertSame(app.reactHost, app.reactHostForEvent())
    }
}
