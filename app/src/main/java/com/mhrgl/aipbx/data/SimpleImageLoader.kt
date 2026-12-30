package com.mhrgl.aipbx.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

object SimpleImageLoader {

    private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024 // 10 MiB hard cap

    private val maxMemory = (Runtime.getRuntime().maxMemory() / 1024).toInt()
    private val cacheSize = maxMemory / 8

    private val memoryCache = object : LruCache<String, Bitmap>(cacheSize) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int {
            return bitmap.byteCount / 1024
        }
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    fun clearCache() {
        scope.coroutineContext.cancelChildren()
        memoryCache.evictAll()
    }

    /**
     * @param authToken chat media (/chat/media/…) needs a session — when given it
     *   is downloaded with an Authorization: Bearer header, otherwise the server returns 401.
     * @param fallbackUrl address tried when the first one cannot be downloaded
     *   (e.g. the original image when there is no thumbnail).
     */
    fun load(
        urlStr: String,
        imageView: ImageView,
        authToken: String? = null,
        fallbackUrl: String? = null,
        maxDim: Int = 800,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        imageView.tag = urlStr
        val appContext = imageView.context.applicationContext

        // The same address may be requested at different resolutions (list / full screen).
        val cacheKey = "$urlStr@$maxDim"
        val cached = memoryCache.get(cacheKey)
        if (cached != null) {
            imageView.setImageBitmap(cached)
            onDone?.invoke(true)
            return
        }

        imageView.setImageDrawable(null)

        scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                val allowedServer = runCatching { AppPreferences.getInstance(appContext).serverUrl }.getOrNull()
                downloadBitmap(urlStr, authToken, allowedServer, maxDim)
                    ?: fallbackUrl?.let { downloadBitmap(it, authToken, allowedServer, maxDim) }
            }
            if (bitmap != null) memoryCache.put(cacheKey, bitmap)
            if (imageView.tag == urlStr) {
                if (bitmap != null) imageView.setImageBitmap(bitmap)
                onDone?.invoke(bitmap != null)
            }
        }
    }

    private fun isSameOrigin(target: URL, serverUrl: String?): Boolean {
        if (serverUrl.isNullOrBlank()) return false
        val base = runCatching { URL(serverUrl) }.getOrNull() ?: return false
        val targetPort = if (target.port == -1) target.defaultPort else target.port
        val basePort = if (base.port == -1) base.defaultPort else base.port
        return target.protocol.equals("https", ignoreCase = true)
            && base.protocol.equals("https", ignoreCase = true)
            && target.host.equals(base.host, ignoreCase = true)
            && targetPort == basePort
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun downloadBitmap(urlStr: String, authToken: String?, allowedServerUrl: String?, maxDim: Int): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            val hasToken = !authToken.isNullOrEmpty()
            if (hasToken && (!url.protocol.equals("https", ignoreCase = true) || !isSameOrigin(url, allowedServerUrl))) {
                return null
            }
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 15000
                instanceFollowRedirects = !hasToken
                if (hasToken) {
                    setRequestProperty("Authorization", "Bearer $authToken")
                }
            }
            conn.connect()
            if (conn.responseCode !in 200..299) {
                return null
            }
            val contentLength = conn.contentLengthLong
            if (contentLength > MAX_IMAGE_BYTES) {
                return null
            }
            val bytes = conn.inputStream.use { readBoundedBytes(it, MAX_IMAGE_BYTES) } ?: return null
            if (bytes.isEmpty()) return null

            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return null

            var inSampleSize = 1
            if (options.outHeight > maxDim || options.outWidth > maxDim) {
                val halfHeight = options.outHeight / 2
                val halfWidth = options.outWidth / 2
                while ((halfHeight / inSampleSize) >= maxDim && (halfWidth / inSampleSize) >= maxDim) {
                    inSampleSize *= 2
                }
            }

            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
