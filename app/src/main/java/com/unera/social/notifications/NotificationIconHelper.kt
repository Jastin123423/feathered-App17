package com.unera.social.notifications

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import com.unera.social.R

/**
 * Shared helper so every system notification (live API pop-ups, FCM pushes,
 * offline reminders, badge summaries, calls, and uploads) uses the exact same
 * Feathered app icon consistently.
 */
object NotificationIconHelper {

    val SMALL_ICON_RES: Int = R.mipmap.ic_launcher
    private const val LARGE_ICON_MAX_PX = 192

    @Volatile
    private var cachedLargeIcon: Bitmap? = null

    fun getLargeIcon(context: Context): Bitmap? {
        cachedLargeIcon?.takeIf { !it.isRecycled }?.let { return it }
        val appCtx = context.applicationContext
        val decoded = decodeScaledIcon(appCtx, R.drawable.app_icon)
            ?: decodeScaledIcon(appCtx, R.drawable.ic_feathered_splash_logo)
        if (decoded != null) {
            cachedLargeIcon = decoded
        }
        return decoded
    }

    fun applyAppIcon(
        context: Context,
        builder: NotificationCompat.Builder
    ): NotificationCompat.Builder {
        builder.setSmallIcon(SMALL_ICON_RES)
        getLargeIcon(context)?.let { largeIcon ->
            builder.setLargeIcon(largeIcon)
        }
        return builder
    }

    private fun decodeScaledIcon(context: Context, resId: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeResource(context.resources, resId, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) {
                return@runCatching BitmapFactory.decodeResource(context.resources, resId)
            }
            var sampleSize = 1
            while ((srcW / sampleSize) > LARGE_ICON_MAX_PX * 2 || (srcH / sampleSize) > LARGE_ICON_MAX_PX * 2) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val raw = BitmapFactory.decodeResource(context.resources, resId, opts) ?: return@runCatching null
            val maxDim = maxOf(raw.width, raw.height)
            if (maxDim <= LARGE_ICON_MAX_PX) {
                raw
            } else {
                val scale = LARGE_ICON_MAX_PX.toFloat() / maxDim.toFloat()
                val scaledW = (raw.width * scale).toInt().coerceAtLeast(1)
                val scaledH = (raw.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(raw, scaledW, scaledH, true).also { scaled ->
                    if (scaled !== raw) raw.recycle()
                }
            }
        }.getOrNull()
    }
}
