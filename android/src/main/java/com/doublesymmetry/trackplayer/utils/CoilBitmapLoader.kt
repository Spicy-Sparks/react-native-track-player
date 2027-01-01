package com.doublesymmetry.trackplayer.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.Util.isBitmapFactorySupportedMimeType
import androidx.media3.common.util.UnstableApi
import coil.ImageLoader
import coil.memory.MemoryCache
import coil.request.ImageRequest
import com.lovegaoshi.kotlinaudio.utils.getEmbeddedBitmap
import com.google.common.util.concurrent.ListenableFuture
import jp.wasabeef.transformers.coil.CropSquareTransformation
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.guava.future
import java.io.IOException
import javax.inject.Inject

// https://github.com/androidx/media/issues/121

@UnstableApi
class CoilBitmapLoader @Inject constructor(
    private val context: Context,
    private val cropSquare: Boolean = false,
) : BitmapLoader {

    private val scope = MainScope()

    // The session shows one cover at a time and asks for the next and the previous one. Coil's own
    // limit is a fifth of the app's heap, 102 MB with largeHeap: some 65 covers that stayed in memory
    // while music played in the background, when Android chooses which app to close (124ckhdhu4h).
    @VisibleForTesting
    internal val imageLoader = ImageLoader.Builder(context)
        .memoryCache {
            val coilLimit = MemoryCache.Builder(context).build().maxSize
            MemoryCache.Builder(context)
                .maxSizeBytes(minOf(coilLimit, MAX_COVER_CACHE_BYTES))
                .build()
        }
        .build()

    override fun supportsMimeType(mimeType: String): Boolean {
        return isBitmapFactorySupportedMimeType(mimeType)
    }

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        val bitmap = BitmapFactory.decodeByteArray(data,  /* offset= */0, data.size)
        return scope.future {
            bitmap ?: throw IOException("Unable to decode bitmap")
        }
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = scope.future {
        val bitmap: Bitmap? = try {
            val parsedUri = uri.toString()
            if (parsedUri.startsWith("file://")) {
                // uri.path drops the scheme and any query params; image thumbnails
                // decode directly, audio files fall back to embedded artwork
                BitmapFactory.decodeFile(uri.path) ?: getEmbeddedBitmap(uri.path)
            } else {
                var imgrequest = ImageRequest.Builder(context)
                    .data(uri)
                    .allowHardware(false)
                // HACK: header implementation should be done via parsed data from uri

                if (Build.MANUFACTURER == "samsung" || cropSquare) {
                    imgrequest = imgrequest.transformations(CropSquareTransformation())
                }
                val response = imageLoader.execute(imgrequest.build())
                (response.drawable as? BitmapDrawable)?.bitmap
            }
        } catch (e: Exception) {
            null
        }
        bitmap ?: Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)

    }

    companion object {
        /** About 15 covers of 640x640. Older ones are read again from Coil's disk cache. */
        @VisibleForTesting
        internal const val MAX_COVER_CACHE_BYTES = 24 * 1024 * 1024
    }
}
