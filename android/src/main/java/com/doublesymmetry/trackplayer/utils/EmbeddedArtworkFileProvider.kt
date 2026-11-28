package com.doublesymmetry.trackplayer.utils

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class EmbeddedArtworkFileProvider : FileProvider() {
    companion object {
        private const val ANDROID_AUTO = "com.google.android.projection.gearhead"
        private const val CACHE_DIRECTORY = "track-player-artwork"
        private const val MAX_ARTWORK_BYTES = 8 * 1024 * 1024
        private const val CACHE_BUDGET_BYTES = 32L * 1024 * 1024

        /**
         * Android Auto's compact card opens the artwork URI in another process.
         * Keep the embedded bitmap for Media3's normal consumers and grant the
         * Android Auto package access to a cached image keyed by its bytes.
         */
        @Synchronized
        internal fun publish(context: Context, artwork: ByteArray): Uri? {
            if (artwork.isEmpty() || artwork.size > MAX_ARTWORK_BYTES) return null
            if (!hasAndroidAuto(context)) return null

            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(artwork, 0, artwork.size, options)
            val mimeType = options.outMimeType ?: return null
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                ?: return null
            val digest = MessageDigest.getInstance("SHA-256").digest(artwork)
                .joinToString("") { "%02x".format(it) }
            val directory = File(context.cacheDir, CACHE_DIRECTORY)
            val image = File(directory, "$digest.$extension")
            val authority = "${context.packageName}.trackplayer.artwork"
            return try {
                if (!directory.isDirectory && !directory.mkdirs()) return null
                if (!image.isFile) writeImage(image, artwork)
                image.setLastModified(System.currentTimeMillis())
                val uri = FileProvider.getUriForFile(context, authority, image)
                context.grantUriPermission(ANDROID_AUTO, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                trimCache(context, authority, directory, image)
                uri
            } catch (error: IOException) {
                Timber.w(error, "Unable to cache embedded artwork for Android Auto")
                null
            } catch (error: IllegalArgumentException) {
                Timber.w(error, "Unable to publish embedded artwork for Android Auto")
                null
            } catch (error: SecurityException) {
                Timber.w(error, "Unable to grant Android Auto read access to embedded artwork")
                null
            }
        }

        private fun hasAndroidAuto(context: Context): Boolean = try {
            context.packageManager.getApplicationInfo(ANDROID_AUTO, 0).enabled
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

        private fun writeImage(image: File, artwork: ByteArray) {
            val atomicImage = AtomicFile(image)
            val stream = atomicImage.startWrite()
            try {
                stream.write(artwork)
                atomicImage.finishWrite(stream)
            } catch (error: IOException) {
                atomicImage.failWrite(stream)
                throw error
            }
        }

        private fun trimCache(context: Context, authority: String, directory: File, image: File) {
            var remaining = CACHE_BUDGET_BYTES - image.length()
            directory.listFiles()
                ?.filter { it.isFile && it != image }
                ?.sortedByDescending(File::lastModified)
                ?.forEach { cached ->
                    val length = cached.length()
                    if (length <= remaining) {
                        remaining -= length
                    } else if (cached.delete()) {
                        val uri = FileProvider.getUriForFile(context, authority, cached)
                        context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
        }
    }
}
