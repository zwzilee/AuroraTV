package com.example.auroratv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import java.util.concurrent.Executors

/** Bounded asynchronous image decoding; tagged views reject stale completions. */
internal object TvImageLoader {
    private val worker = java.util.concurrent.ThreadPoolExecutor(3, 3, 0L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(96),
        { task -> Thread(task, "tv-image").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy())
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceAtMost(24 * 1024)) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    fun load(api: EmbyApi, url: String?, target: ImageView, maxPixels: Int = 960) {
        if (url.isNullOrBlank()) return
        target.setTag(url)
        cache.get(url)?.let { target.setImageBitmap(it); return }
        worker.execute {
            val bitmap = runCatching {
                val bytes = api.imageBytes(url)
                require(bytes.size <= 4 * 1024 * 1024) { "image too large" }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= maxPixels || bounds.outHeight / (sample * 2) >= maxPixels) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()
            if (bitmap != null) {
                cache.put(url, bitmap)
                target.post { if (target.isAttachedToWindow && target.getTag() == url) target.setImageBitmap(bitmap) }
            }
        }
    }
}
