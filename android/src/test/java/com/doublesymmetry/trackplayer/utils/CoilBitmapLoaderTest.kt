package com.doublesymmetry.trackplayer.utils

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import androidx.media3.common.util.UnstableApi
import coil.memory.MemoryCache
import com.doublesymmetry.trackplayer.utils.CoilBitmapLoader.Companion.MAX_COVER_CACHE_BYTES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** How much memory the covers of the media session may hold (124ckhdhu4h). */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoilBitmapLoaderTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    // Coil's own limit follows the heap. 512 MB is what a phone gives Lyra and eSound, which ask for
    // the large one; Robolectric can only set the size of the normal one.
    private fun cacheWithHeapOf(megabytes: Int): MemoryCache {
        shadowOf(manager).setMemoryClass(megabytes)
        return CoilBitmapLoader(context).imageLoader.memoryCache!!
    }

    @Test
    fun `a phone with a large heap keeps no more covers than the limit`() {
        shadowOf(manager).setMemoryClass(512)
        assertTrue(MemoryCache.Builder(context).build().maxSize > 100 * 1024 * 1024)

        assertEquals(MAX_COVER_CACHE_BYTES, cacheWithHeapOf(512).maxSize)
    }

    @Test
    fun `a phone with a small heap keeps Coil's smaller limit`() {
        val cache = cacheWithHeapOf(64)

        assertEquals(MemoryCache.Builder(context).build().maxSize, cache.maxSize)
        assertTrue(cache.maxSize < MAX_COVER_CACHE_BYTES)
    }

    @Test
    fun `a hundred songs leave only the latest covers in memory`() {
        val cache = cacheWithHeapOf(512)
        val covers = (1..100).map { MemoryCache.Key("cover-$it") }

        covers.forEach {
            cache[it] = MemoryCache.Value(Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888))
        }

        assertTrue("${cache.size} bytes", cache.size <= MAX_COVER_CACHE_BYTES)
        // The song that plays and its neighbours are still there.
        covers.takeLast(10).forEach { assertNotNull(it.key, cache[it]) }
    }
}
