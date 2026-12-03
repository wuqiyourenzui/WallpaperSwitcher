package com.wallpaperswitcher.engine

import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.util.LogText

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import androidx.room.withTransaction
import com.wallpaperswitcher.data.AppDatabase
import com.wallpaperswitcher.data.SettingsKeys
import com.wallpaperswitcher.data.SettingsDao
import com.wallpaperswitcher.data.ScaleMode
import com.wallpaperswitcher.data.ShuffleShown
import com.wallpaperswitcher.data.SwitchMode
import com.wallpaperswitcher.data.WallpaperImage
import com.wallpaperswitcher.data.getBool
import com.wallpaperswitcher.data.getLong
import com.wallpaperswitcher.data.incrementLong
import com.wallpaperswitcher.data.getString
import com.wallpaperswitcher.data.setLong

/**
 * Applies wallpapers to the system wallpaper via [WallpaperManager].
 *
 * Used in "static wallpaper" mode: when the live wallpaper engine is NOT
 * running, scheduled switches and "set as wallpaper" actions go through here.
 * Videos and GIFs are rendered as their first frame.
 */
object WallpaperApplier {

    private const val TAG = "WallpaperApplier"

    /**
     * The user's "自动旋转适配" preferences, used for static (full-bleed) writes
     * too: the engine reads them on every live switch, and the static path used
     * to hard-code `true/true`, so a lock-screen image ignored the direction the
     * user picked (and a rotated media could be turned the wrong way).
     */
    suspend fun rotatePrefs(dao: SettingsDao): Pair<Boolean, Boolean> {
        val enabled = try {
            dao.getBool(SettingsKeys.ROTATE_MISMATCH_ENABLED, false)
        } catch (_: Exception) {
            true
        }
        val clockwise = try {
            dao.getBool(SettingsKeys.ROTATE_MISMATCH_CW, true)
        } catch (_: Exception) {
            true
        }
        return enabled to clockwise
    }
    // Static-mode media acquisition (video frame extraction / GIF first frame /
    // bitmap decode) can block indefinitely on a stuck cloud/SAF provider. A
    // stuck call used to leave staticApplyInProgress=true forever, silently
    // killing every later timed switch until the process restarted.
    private const val MEDIA_LOAD_TIMEOUT_MS = 15_000L
    /**
     * How long a write to one screen counts as "this media is already there"
     * (see [writtenRecently]). A group with a single media - or a shuffle deck
     * that just wrapped - would otherwise decode and re-apply the identical
     * image on every tick: a full decode plus a WallpaperManager write that
     * changes nothing on screen.
     */
    private const val WRITE_REPEAT_WINDOW_MS = 30 * 60_000L

    /** Throttle for the "write blocked" log line (see [staticWriteBlocked]). */
    private const val BLOCKED_LOG_MIN_INTERVAL_MS = 5 * 60_000L
    private val lastBlockedLogAt = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Whether a static write can be attempted at all, checked BEFORE the decode.
     *
     * The two queries are cheap binder calls; the alternative is paying a full
     * decode + JPEG encode per timed tick and then logging a refused write that
     * reads exactly like an unreadable file. `isWallpaperSupported` is false on
     * a device without a system wallpaper at all, `isSetWallpaperAllowed` is
     * false when a device policy (DPM / managed profile) forbids setting one.
     *
     * A query that throws never blocks the write: the attempt is exactly what
     * happened before this gate existed.
     *
     * @return null when a write may be attempted, otherwise the failing check's
     *   description (see [wallpaperRefusalName]).
     */
    fun staticWriteBlocked(context: Context): String? {
        val reason = try {
            val manager = WallpaperManager.getInstance(context)
            wallpaperRefusalName(manager.isWallpaperSupported, manager.isSetWallpaperAllowed)
        } catch (t: Throwable) {
            AppLog.w(TAG, "wallpaper capability query failed; attempting the write anyway", t)
            null
        }
        if (reason != null) {
            // The refusal itself is never throttled (the return value stays
            // truthful for every caller) - only the log line is. A restricted
            // device ticks every 10s, and runtime.log rotates at ~10KB, so one
            // line per tick would rotate away the switches worth reading.
            val now = SystemClock.elapsedRealtime()
            val last = lastBlockedLogAt.get()
            if (now - last >= BLOCKED_LOG_MIN_INTERVAL_MS &&
                lastBlockedLogAt.compareAndSet(last, now)
            ) {
                AppLog.w(TAG, "static wallpaper write blocked: $reason")
            }
        }
        return reason
    }

    /**
     * Pure mapping of the two capability flags, so the gate itself can be
     * unit-tested without a device: reading them the wrong way round would
     * silently stop every wallpaper switch with no error to look at.
     */
    internal fun wallpaperRefusalName(supported: Boolean, allowed: Boolean): String? = when {
        !supported -> "isWallpaperSupported=false (no system wallpaper on this device)"
        !allowed -> "isSetWallpaperAllowed=false (device policy restricts wallpaper)"
        else -> null
    }

    /**
     * JPEG quality used for the wallpaper stream handed to
     * [WallpaperManager.setStream] (see [writeWallpaper]).
     *
     * The lock screen displays the picture 1:1 at screen size, and the sources
     * are photos: 95 is visually lossless there while staying far cheaper to
     * encode than the PNG that `setBitmap()` would produce.
     */
    private const val WALLPAPER_JPEG_QUALITY = 95

    /**
     * How many encoded wallpapers are kept for reuse, how large one may be and
     * how long they stay valid (see [CachedJpeg]).
     *
     * Two entries cover the A -> B -> A pattern the timers produce (a small
     * group, a shuffle deck that wraps); the byte cap keeps the whole cache at a
     * few MB, and the TTL bounds how long a file replaced behind its URI can be
     * served from it (the size check below catches that case too).
     */
    private const val JPEG_CACHE_MAX_ENTRIES = 2
    private const val JPEG_CACHE_MAX_ENTRY_BYTES = 4 * 1024 * 1024
    private const val JPEG_CACHE_TTL_MS = 15 * 60_000L

    /**
     * The JPEG bytes a static write handed to [WallpaperManager.setStream], plus
     * the source size they were produced from.
     */
    private class CachedJpeg(
        val bytes: ByteArray,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val createdAt: Long
    )

    /**
     * media+screens size -> encoded wallpaper bytes. Access-ordered LRU.
     *
     * A static switch costs a full-resolution decode, a full-image JPEG encode
     * and (for media with alpha) a full-size ARGB flatten copy; a group with a
     * few images - or a shuffle deck coming around again - repeats exactly those
     * steps for pixels that did not change. Reusing the bytes turns that switch
     * into a single `setStream()` call.
     */
    private val jpegCache = object : LinkedHashMap<String, CachedJpeg>(4, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedJpeg>?
        ): Boolean = size > JPEG_CACHE_MAX_ENTRIES
    }

    /**
     * Cache key of one static write: the media plus every input that changes the
     * encoded pixels (rotation preferences, the stored EXIF rotation and the
     * screen the image was decoded for). Pure, unit-tested.
     */
    internal fun jpegCacheKey(
        uri: String,
        rotateMismatch: Boolean,
        rotateClockwise: Boolean,
        rotationDegrees: Int,
        screenW: Int,
        screenH: Int
    ): String = "$uri|rm=$rotateMismatch|rc=$rotateClockwise|rot=$rotationDegrees|${screenW}x$screenH"

    /**
     * May a cached entry be reused for [rowW]x[rowH]? Pure, unit-tested.
     *
     * The size the bytes were made from is compared against the media row's
     * stored source size: a mismatch means the file behind the URI was replaced
     * (album edit, another image saved over it), which is the same condition
     * [BitmapUtils] re-reads on. A zero means "not stored by an older build" and
     * skips the check.
     */
    internal fun isCachedJpegUsable(
        cacheSourceW: Int,
        cacheSourceH: Int,
        rowW: Int,
        rowH: Int,
        ageMs: Long,
        ttlMs: Long = JPEG_CACHE_TTL_MS
    ): Boolean {
        if (ageMs > ttlMs) return false
        if (rowW > 0 && rowH > 0 && cacheSourceW > 0 && cacheSourceH > 0 &&
            (cacheSourceW != rowW || cacheSourceH != rowH)
        ) {
            return false
        }
        return true
    }

    /** The cached bytes for [key], or null when there is none / it is stale. */
    private fun cachedJpeg(key: String, image: WallpaperImage): ByteArray? {
        val entry = synchronized(jpegCache) { jpegCache[key] } ?: return null
        val age = SystemClock.elapsedRealtime() - entry.createdAt
        val usable = isCachedJpegUsable(
            entry.sourceWidth, entry.sourceHeight, image.width, image.height, age
        )
        if (!usable) {
            synchronized(jpegCache) { jpegCache.remove(key) }
            return null
        }
        return entry.bytes
    }

    /** Remember the bytes just encoded for [key] (bounded, best effort). */
    private fun rememberJpeg(key: String, bytes: ByteArray, image: WallpaperImage) {
        if (bytes.size > JPEG_CACHE_MAX_ENTRY_BYTES) return
        synchronized(jpegCache) {
            jpegCache[key] = CachedJpeg(
                bytes = bytes,
                sourceWidth = image.width,
                sourceHeight = image.height,
                createdAt = SystemClock.elapsedRealtime()
            )
        }
    }

    /**
     * Drop the encoded-wallpaper cache: called on memory pressure (one entry can
     * be a few MB, and the next switch simply re-decodes).
     */
    fun trimMemory() {
        synchronized(jpegCache) { jpegCache.clear() }
    }

    /**
     * Render a single media item as the system wallpaper. Static wallpapers
     * cannot animate, so videos/GIFs are applied as their first frame.
     *
     * @param which [WallpaperManager.FLAG_SYSTEM] (home), [FLAG_LOCK] (lock
     *   screen) or both OR-ed together.
     * @return true when the wallpaper was applied successfully.
     */
    fun apply(
        context: Context,
        image: WallpaperImage,
        which: Int = WallpaperManager.FLAG_SYSTEM,
        rotateMismatch: Boolean = true,
        rotateClockwise: Boolean = true
    ): Boolean {
        // Capability gate before ANY write work: a device with no system
        // wallpaper, or one where a device policy forbids setting it, would
        // otherwise pay the decode + encode on every timed tick and then fail
        // with the same log line an unreadable file produces. See
        // [staticWriteBlocked].
        if (staticWriteBlocked(context) != null) return false

        // Reuse the bytes of an identical earlier write when possible: this skips
        // the decode, the flatten copy and the JPEG encode, leaving one
        // setStream() call (see jpegCache).
        val metrics = BitmapUtils.getScreenMetrics(context)
        val cacheKey = jpegCacheKey(
            uri = image.uri,
            rotateMismatch = rotateMismatch,
            rotateClockwise = rotateClockwise,
            rotationDegrees = image.rotationDegrees,
            screenW = metrics.widthPixels,
            screenH = metrics.heightPixels
        )
        val cachedBytes = cachedJpeg(cacheKey, image)
        if (cachedBytes != null &&
            writeCachedWallpaper(context, cachedBytes, which, image.displayName)
        ) {
            AppLog.d(
                TAG,
                "Static wallpaper from cache (${cachedBytes.size / 1024}KB): ${image.displayName}"
            )
            return true
        }

        // ===== 原样直传（不 resave）=====
        // 只有当媒体是**没被改过的 JPEG**（无需烘焙 EXIF 旋转、无需补 90° 方向）时
        // 才走这条：把文件字节直接交给 WallpaperManager.setStream，
        // 不做 decode→JPEG 重编码 —— 原图的量化表/色度细节完整保留。
        // 任何不满足或失败的情况都退回下面的解码+编码老路径，所以不会牺牲成功率。
        if (tryPassThroughJpeg(context, image, which, rotateMismatch, rotateClockwise)) {
            AppLog.d(TAG, "Static wallpaper passed through untouched JPEG: ${image.displayName}")
            return true
        }

        val bitmap = loadMediaBitmapWithTimeout(context, image, rotateMismatch, rotateClockwise)
        if (bitmap == null) {
            AppLog.e(TAG, "No bitmap for: ${image.displayName} uri=${LogText.short(image.uri)}")
            return false
        }

        var applied = false
        try {
            val manager = WallpaperManager.getInstance(context)
            // Diagnostic (same idea as the engine's "Bitmap loaded" line): the
            // lock screen displays this bitmap full-bleed, so its size is what
            // decides whether the result looks sharp or upscaled.
            AppLog.d(
                TAG,
                "Static bitmap: ${bitmap.width}x${bitmap.height} for ${image.displayName}"
            )
            // Only claim success when the framework accepted one of the two
            // writes (see writeWallpaper): `applied` drives both the cursor
            // advance and the "已设为壁纸" toast.
            applied = writeWallpaper(manager, bitmap, which, image.displayName, cacheKey, image)
            if (!applied) {
                AppLog.e(TAG, "Wallpaper write refused: ${image.displayName}")
            }
        } catch (e: Throwable) {
            AppLog.e(TAG, "apply failed for ${image.displayName}", e)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }

        if (applied) {
            val where = when (which) {
                WallpaperManager.FLAG_SYSTEM -> "home"
                WallpaperManager.FLAG_LOCK -> "lock"
                else -> "home+lock"
            }
            AppLog.d(TAG, "Wallpaper applied ($where): ${image.displayName}")
        } else {
            AppLog.e(TAG, "Wallpaper write refused (non-positive id): ${image.displayName}")
        }
        return applied
    }

    /**
     * Hand [bitmap] to the system wallpaper service.
     *
     * `setBitmap()` does not just pass the bitmap along: it PNG-encodes the
     * whole image **in this process** first (`WallpaperManager.setBitmap` ->
     * `fullImage.compress(Bitmap.CompressFormat.PNG, 90, fos)`, AOSP 14 line
     * 2102) and only then streams it to the service. On a 3K tablet that is
     * 2.2-3.5s of CPU per write for a 6.8MP lock wallpaper - measured as ~33%
     * of one core at a 10s lock interval, which is what made the timed lock
     * switch the single most expensive thing this app did (see the power
     * review in docs/TECHNICAL_DOCUMENTATION.md).
     *
     * `setStream()` copies the stream instead, so the same picture goes out as
     * a JPEG that costs a fraction of the encode time (and a fraction of the
     * written file size). The visible result is unchanged: the same bitmap
     * pixels, at the same resolution, in the same wallpaper slot.
     *
     * Any failure on the new path falls back to [WallpaperManager.setBitmap]
     * so a wallpaper write never depends on the encoding succeeding.
     */
    /**
     * 把**未经改动的 JPEG 文件**直接交给系统，避免 decode → JPEG 重编码。
     *
     * 这条路径解决的问题：原来每设一次静态壁纸都会把原图重新编码成
     * `WALLPAPER_JPEG_QUALITY` 的 JPEG —— 相当于每次设壁纸都"再压一遍"。
     * 原图是 JPEG 且不需要旋转/补方向时，直接传原始字节既更快也更清晰。
     *
     * 不满足条件（非 JPEG、需要烘焙 EXIF 旋转、需要补 90°、读不到文件、
     * setStream 抛异常或被系统拒绝）时返回 false，调用方走老路径。
     */
    private fun tryPassThroughJpeg(
        context: Context,
        image: WallpaperImage,
        which: Int,
        rotateMismatch: Boolean,
        rotateClockwise: Boolean,
    ): Boolean {
        if (image.mediaType != MediaTypes.IMAGE) return false
        if (image.rotationDegrees != 0) return false
        // 需要"补 90°"时必然要重新编码（旋转不能靠传字节完成）。
        if (image.width > 0 && image.height > 0) {
            val metrics = BitmapUtils.getScreenMetrics(context)
            if (BitmapUtils.wantsQuarterTurn(
                    image.width, image.height,
                    metrics.widthPixels, metrics.heightPixels,
                    rotateMismatch,
                )
            ) {
                return false
            }
        }
        val uri = try {
            android.net.Uri.parse(image.uri)
        } catch (_: Throwable) {
            return false
        }
        return try {
            val manager = WallpaperManager.getInstance(context)
            val stream = if (uri.scheme == "file") {
                val path = uri.path ?: return false
                val file = java.io.File(path)
                if (!file.isFile) return false
                if (!looksLikeJpegFile(file)) return false
                java.io.FileInputStream(file)
            } else {
                // content:// : READ 权限由 SAF 授予；不是 JPEG 就不冒险。
                val input = context.contentResolver.openInputStream(uri) ?: return false
                val head = java.io.BufferedInputStream(input)
                head.mark(8)
                if (!looksLikeJpegStream(head)) {
                    try { head.close() } catch (_: Throwable) {}
                    return false
                }
                head.reset()
                head
            }
            stream.use { manager.setStream(it, null, false, which) }
            true
        } catch (t: Throwable) {
            AppLog.d(TAG, "pass-through failed (${t.javaClass.simpleName}); re-encoding instead")
            false
        }
    }

    /** 文件头是 SOI（`FF D8 FF`）说明是 JPEG —— 只有它才能原样直传。 */
    private fun looksLikeJpegFile(file: java.io.File): Boolean = try {
        java.io.FileInputStream(file).use { looksLikeJpegStream(it) }
    } catch (_: Throwable) {
        false
    }

    private fun looksLikeJpegStream(input: java.io.InputStream): Boolean = try {
        val head = ByteArray(3)
        val read = input.read(head)
        read == 3 && head[0] == 0xFF.toByte() &&
            head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()
    } catch (_: Throwable) {
        false
    }

    private fun writeWallpaper(
        manager: WallpaperManager,
        bitmap: Bitmap,
        which: Int,
        name: String,
        cacheKey: String,
        image: WallpaperImage
    ): Boolean {
        val jpeg = encodeJpegForWallpaper(bitmap)
        if (jpeg != null) {
            // Keep the bytes for the next identical write (see jpegCache).
            rememberJpeg(cacheKey, jpeg, image)
            try {
                java.io.ByteArrayInputStream(jpeg).use { stream ->
                    // allowBackup=false (the third argument): this app replaces
                    // the wallpaper on a timer, so handing every write to the
                    // system's wallpaper backup only rewrites that copy on each
                    // switch - a restore should never bring back the image from
                    // ten seconds ago.
                    manager.setStream(stream, null, false, which)
                }
                return true
            } catch (t: Throwable) {
                AppLog.w(TAG, "setStream failed for $name, falling back to setBitmap", t)
            }
        }
        // setBitmap() reports its result as an Int - the id of the newly set
        // wallpaper - and uses a non-positive value when the framework refused it
        // (it can also throw, which writeCachedWallpaper already handles). The
        // result used to be dropped and `true` returned unconditionally, so a
        // refused write was indistinguishable from a success: the caller advanced
        // the cursor and told the user the wallpaper had been set while the screen
        // never changed.
        // allowBackup=false for the same reason as the setStream call above.
        return manager.setBitmap(bitmap, null, false, which) > 0
    }

    /**
     * Write already-encoded wallpapers bytes.
     *
     * @return false when the framework refused the stream, so the caller decodes
     *   and re-encodes instead of failing the switch.
     */
    private fun writeCachedWallpaper(
        context: Context,
        bytes: ByteArray,
        which: Int,
        name: String
    ): Boolean = try {
        val manager = WallpaperManager.getInstance(context)
        java.io.ByteArrayInputStream(bytes).use { stream ->
            // allowBackup=false: see the setStream call in writeWallpaper.
            manager.setStream(stream, null, false, which)
        }
        true
    } catch (t: Throwable) {
        AppLog.w(TAG, "Cached wallpaper write failed for $name; re-decoding", t)
        false
    }

    /**
     * JPEG bytes for [bitmap], or null when the platform encoder refused them
     * (the caller then falls back to `setBitmap`).
     *
     * JPEG has no alpha channel, so a bitmap that carries transparency is first
     * drawn onto opaque black - the colour the wallpaper service composites it
     * over anyway. The encode is timed and logged because it is the step whose
     * cost decides whether a timed switch is cheap or expensive.
     */
    private fun encodeJpegForWallpaper(bitmap: Bitmap): ByteArray? {
        val startedAt = SystemClock.elapsedRealtime()
        var flattened: Bitmap? = null
        return try {
            val source = if (bitmap.hasAlpha()) {
                val target = Bitmap.createBitmap(
                    bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888
                )
                flattened = target
                val canvas = Canvas(target)
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(bitmap, 0f, 0f, null)
                target
            } else {
                bitmap
            }
            val out = java.io.ByteArrayOutputStream(1 shl 19)
            if (!source.compress(Bitmap.CompressFormat.JPEG, WALLPAPER_JPEG_QUALITY, out)) {
                AppLog.w(TAG, "JPEG encoder refused ${bitmap.width}x${bitmap.height}")
                null
            } else {
                val bytes = out.toByteArray()
                AppLog.d(
                    TAG,
                    "Wallpaper JPEG: ${bitmap.width}x${bitmap.height} " +
                        "${bytes.size / 1024}KB in ${SystemClock.elapsedRealtime() - startedAt}ms"
                )
                bytes
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "JPEG encoding failed", t)
            null
        } finally {
            flattened?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /**
     * Acquire the wallpaper bitmap on a helper thread with a hard timeout.
     * MediaMetadataRetriever / BitmapFactory / ImageDecoder calls cannot be
     * interrupted by coroutine cancellation, so the caller abandons the thread
     * after [MEDIA_LOAD_TIMEOUT_MS]; if it ever finishes, its bitmap is
     * recycled. A timeout returns null and the caller reports failure, keeping
     * the static-switch guard from being stuck forever.
     */
    private fun loadMediaBitmapWithTimeout(
        context: Context,
        image: WallpaperImage,
        rotateMismatch: Boolean,
        rotateClockwise: Boolean
    ): Bitmap? {
        // Same process-wide bound as the live engine's loader: the static apply
        // path must not stack a third screen-size decode on top of an in-flight
        // switch/prefetch (the engine and the applier share this process).
        if (!DecodeThrottle.acquire()) {
            AppLog.w(TAG, "decode throttle busy; static load skipped: ${image.uri.takeLast(60)}")
            return null
        }
        try {
        val result = java.util.concurrent.atomic.AtomicReference<Bitmap?>(null)
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        val thread = Thread({
            try {
                val bmp = when (mediaTypeOf(context, image)) {
                    MediaTypes.VIDEO -> FirstFrame.video(context, image.uri)
                    MediaTypes.GIF -> FirstFrame.gif(context, image.uri)
                    else -> BitmapUtils.loadBitmap(
                        // FILL, not FIT: a static wallpaper (lock screen, or the
                        // home screen while our live wallpaper is not active) is
                        // displayed FULL-BLEED, i.e. cropped to cover the screen.
                        // Decoding at the FIT rect produced a bitmap narrower than
                        // the screen for landscape images, which the lock screen
                        // then upscaled ~2.4x - the "锁屏壁纸显示不清晰" report.
                        context, image.uri, ScaleMode.FILL, null, null,
                        rotateMismatch, rotateClockwise,
                        // Stored decode metadata: one media read instead of three.
                        image.width, image.height, image.rotationDegrees
                    )
                }
                if (abandoned.get()) {
                    if (bmp != null && !bmp.isRecycled) bmp.recycle()
                } else {
                    result.set(bmp)
                    // Timed out between the check above and this store: the caller
                    // also empties the reference (below), and getAndSet() makes
                    // sure exactly ONE side ends up holding the bitmap.
                    if (abandoned.get()) {
                        val stored = result.getAndSet(null)
                        if (stored != null && !stored.isRecycled) stored.recycle()
                    }
                }
            } catch (_: Throwable) {}
        }, "StaticMediaLoad").apply {
            // Never keep the process alive because a provider is stuck.
            isDaemon = true
            start()
        }
        try {
            thread.join(MEDIA_LOAD_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) {
            abandoned.set(true)
            // The other half of the handshake above: the worker may have stored the
            // bitmap in the window between its `abandoned` check and this flag. Not
            // taking it here (the old behaviour) left a full-screen bitmap alive
            // until the next GC - and reported the tick as FAILED for nothing.
            val stored = result.getAndSet(null)
            if (stored != null && !stored.isRecycled) stored.recycle()
            thread.interrupt()
            return null
        }
        // Finished within the budget: take it and clear the reference.
        return result.getAndSet(null)
        } finally {
            DecodeThrottle.release()
        }
    }

    /**
     * Media type honouring the provider's real MIME type (see
     * [MediaTypes.resolveStored]): a row stored as IMAGE by an older build can
     * actually be a video/GIF (SAF returns extension-less display names on
     * non-Xiaomi devices). Falls back to the stored type when the provider
     * reports nothing useful.
     */
    private fun mediaTypeOf(context: Context, image: WallpaperImage): String {
        return MediaTypes.resolveStored(
            image.mediaType,
            MediaTypes.mimeOf(context, Uri.parse(image.uri))
        )
    }

    /**
     * Pick the next media for one screen (honoring the global switch mode) and
     * apply it there. Call from a background coroutine.
     *
     * [slot] is [WallpaperTarget.SLOT_HOME] or [WallpaperTarget.SLOT_LOCK]: the
     * pick only considers enabled groups whose 应用位置 includes that screen,
     * and the item is written to that screen's wallpaper slot. Each screen has
     * its own cursor / shuffle deck, so home and lock rotate independently.
     *
     * @param which wallpaper slot to write. Defaults to the slot's own screen.
     * @return the id of the media that was applied, or null when nothing could
     *   be applied (no media targets this screen, or the write failed). Use
     *   [applyNextOutcome] when the caller has to tell "written now" from
     *   "already on that screen".
     */
    suspend fun applyNext(
        context: Context,
        slot: String = WallpaperTarget.SLOT_HOME,
        which: Int = if (slot == WallpaperTarget.SLOT_LOCK) {
            WallpaperManager.FLAG_LOCK
        } else {
            WallpaperManager.FLAG_SYSTEM
        },
        groupId: Long = 0L
    ): Long? = applyNextOutcome(context, slot, which, groupId).imageId.takeIf { it > 0L }

    /** What one static tick actually did (see [applyNextOutcome]). */
    internal enum class StaticTickOutcome {
        /** A wallpaper was written to the screen. */
        APPLIED,
        /** That exact media was already on the screen: the re-write was skipped. */
        ALREADY_SHOWING,
        /** No enabled media targets this screen. */
        NO_MEDIA,
        /** The media could not be read or written. */
        FAILED
    }

    /**
     * Result of [applyNextOutcome]. [imageId] is > 0 only for [APPLIED] and
     * [ALREADY_SHOWING] (i.e. when the screen really shows that media), so a
     * caller can report "switched" and "was already showing" differently - the
     * log used to claim a switch even when nothing was written.
     */
    internal data class StaticTickResult(
        val outcome: StaticTickOutcome,
        val imageId: Long = 0L
    )

    /**
     * Same as [applyNext], but tells the caller WHY nothing was applied.
     */
    internal suspend fun applyNextOutcome(
        context: Context,
        slot: String = WallpaperTarget.SLOT_HOME,
        which: Int = if (slot == WallpaperTarget.SLOT_LOCK) {
            WallpaperManager.FLAG_LOCK
        } else {
            WallpaperManager.FLAG_SYSTEM
        },
        groupId: Long = 0L
    ): StaticTickResult {
        val db = AppDatabase.getInstance(context)
        // No "are there any enabled groups" query here: every pick query below
        // already filters by enabled group + slot and returns null, so the extra
        // full-table read only duplicated work the timer loop had done (the loop
        // still needs it for its "no enabled groups" stop rule).

        val lockSlot = slot == WallpaperTarget.SLOT_LOCK
        val lastIdKey =
            if (lockSlot) SettingsKeys.LAST_IMAGE_ID_LOCK else SettingsKeys.LAST_IMAGE_ID
        val imageDao = db.wallpaperImageDao()
        val shuffleDao = db.shuffleDao()
        val dao = db.settingsDao()
        // Group-scoped tick (see GroupPacing): stay inside the chosen group, use
        // its own cursor/mode and fall back to the screen-wide path when the
        // group was disabled or retargeted since the tick was scheduled.
        val scopedGroup = if (groupId > 0L) {
            try {
                db.wallpaperGroupDao().getGroupById(groupId)?.takeIf {
                    it.isEnabled && WallpaperTarget.fromName(it.target).suitsSlot(slot)
                }
            } catch (_: Exception) {
                null
            }
        } else null
        var scopedGroupId = scopedGroup?.id ?: 0L
        val scopedFilter = scopedGroup?.let {
            com.wallpaperswitcher.engine.GroupRules.mediaFilter(it)
        } ?: ""
        val scopedNewest = com.wallpaperswitcher.engine.GroupRules.newestFirst(scopedGroup)
        val lastId = if (scopedGroupId > 0L) {
            try {
                db.groupScheduleDao().get(scopedGroupId, slot)?.lastMediaId ?: 0L
            } catch (_: Exception) {
                0L
            }
        } else dao.getLong(lastIdKey)
        val globalMode = try {
            SwitchMode.valueOf(dao.getString(SettingsKeys.GLOBAL_SWITCH_MODE, SwitchMode.RANDOM.name))
        } catch (_: Exception) {
            SwitchMode.RANDOM
        }
        // 切换模式是全局设置（分组级模式已取消）。
        val mode = globalMode

        // SHUFFLE bookkeeping is persisted here (static mode has no in-memory
        // deck): the shown set is only written back AFTER a successful apply,
        // and the deck resets under exactly the same rule as the live engine.
        // The "all count" memo is NOT written here any more: nothing reads it
        // for the static path (only the live engine's log does, and it keeps its
        // own copy in SHUFFLE_ALL_COUNT).
        //
        // Since schema v6 the deck lives in the `shuffle_shown` table (one row per
        // shown media): reading it is one indexed scan and adding to it is a
        // single tiny INSERT, instead of decoding and re-encoding the whole deck
        // as a comma-separated string on every tick.
        var shuffleDeckCleared = false

        // Honor the global switch mode the same way the live engine does.
        // Same pick seed as the preview: the applied-switch counter (it only
        // moves below, once this tick really wrote the wallpaper).
        val pickSeq = try {
            dao.getLong(SettingsKeys.PICK_SEQ)
        } catch (_: Exception) {
            0L
        }
        // 收藏优先 / 最近 N 张不重复 (same helpers the engine + preview use).
        val favoriteWeight = PickOptions.favoriteWeight(dao)
        val recentIds = PickOptions.recentIds(db, slot, PickOptions.recentWindow(dao))
        val picked: WallpaperImage? = if (scopedGroupId > 0L) {
            if (mode == SwitchMode.SEQUENTIAL) {
                // 顺序模式（本组走完 → 下一个分组）：和实时引擎 / 预取 /
                // 下一张预览共用同一个 walker，边界行为逐字一致（旧实现只在
                // 本组内绕回第一张，静态模式看不到"下一组"）。
                val walk = GroupPick.pickSequential(
                    db, slot, scopedGroupId, lastId, pickSeq = pickSeq,
                    favoriteWeight = favoriteWeight,
                    recentIds = recentIds,
                    // 顺序模式接屏幕上那张往下走（见 SwitchPicking.sequentialAnchor）：
                    // 随机/洗牌期间分组游标不推进，只按游标会从旧位置继续。
                    displayedId = dao.getLong(lastIdKey),
                )
                if (walk != null) {
                    scopedGroupId = walk.groupId
                    walk.image
                } else {
                    db.groupPickDao().getFirstInGroup(slot, scopedGroupId, scopedFilter)
                }
            } else {
                GroupPick.pick(
                    db, slot, scopedGroupId, mode, lastId, pickSeq = pickSeq,
                    filter = scopedFilter,
                    newestFirst = scopedNewest,
                    favoriteWeight = favoriteWeight,
                    recentIds = recentIds,
                ) ?: (if (scopedNewest) {
                    db.groupPickDao().getNewestInGroup(slot, scopedGroupId, scopedFilter)
                } else {
                    db.groupPickDao().getFirstInGroup(slot, scopedGroupId, scopedFilter)
                })
            }
        } else when (mode) {
            SwitchMode.RANDOM -> {
                // 随机：所有启用分组（时间规则允许的）的媒体池。
                val groups = MediaPick.eligibleGroups(db, slot)
                val rows = MediaPick.poolFor(
                    db.wallpaperImageDao(), db.groupPickDao(), slot, groups, favoriteWeight
                )
                MediaPick.randomFromPool(imageDao, rows, lastId, pickSeq, recentIds)
            }
            SwitchMode.SEQUENTIAL -> {
                // 顺序切换：和实时引擎完全一致 —— 从当前媒体开始按分组
                // 逐个推进（本组走完 → 下一个分组），见
                // [MediaPick.sequentialAcrossGroups]。
                val groups = MediaPick.eligibleGroups(db, slot)
                MediaPick.sequentialAcrossGroups(
                    imageDao, db.groupPickDao(), slot, groups, lastId
                )
            }
            SwitchMode.SHUFFLE -> {
                // 洗牌：牌堆 = 所有启用分组的媒体池（和实时引擎同一实现）。
                val groups = MediaPick.eligibleGroups(db, slot)
                val poolRows = MediaPick.poolFor(
                    db.wallpaperImageDao(), db.groupPickDao(), slot, groups, favoriteWeight
                )
                val total = poolRows.size
                if (total == 0) null else {
                    val shown = shuffleDao.getShownIds(slot).toMutableSet()
                    // Only a finished pass restarts (see shouldResetShuffleDeck):
                    // an enabled-set change keeps the pass going, the next pick
                    // simply filters the enabled ids by the shown ones.
                    if (SwitchPicking.shouldResetShuffleDeck(shown.size, total)) {
                        shown.clear()
                        shuffleDeckCleared = true
                    }
                    var candidate = MediaPick.shuffleUnseenFromPool(
                        imageDao = imageDao,
                        poolRows = poolRows,
                        favoriteIds = MediaPick.poolFavorites(slot, favoriteWeight),
                        shownIds = shown,
                        excludeId = lastId,
                        pickSeq = pickSeq,
                        favoriteWeight = favoriteWeight,
                    )
                    if (candidate == null) {
                        // The pass is over (or only one media exists): start a
                        // fresh one, like the engine (the pre-review fallback,
                        // restored on request).
                        shown.clear()
                        shuffleDeckCleared = true
                        candidate = MediaPick.randomFromPool(
                            imageDao, poolRows, lastId, pickSeq, emptyList()
                        )
                    }
                    candidate
                }
            }
        }
        val image: WallpaperImage = picked
            ?: (if (scopedGroupId > 0L) null else imageDao.getFirstFromEnabledGroups(slot))
            ?: run {
            // No media targets this screen: leave that wallpaper untouched.
            AppLog.d(TAG, "No media for $slot (group=$scopedGroupId); skipping")
            return StaticTickResult(StaticTickOutcome.NO_MEDIA)
        }

        // The cursor advances for the media this tick picked, whether or not the
        // write below succeeds: a media that cannot be read must not pin the
        // screen to the same pick for the rest of the pass (the static path has
        // no failure blocklist like the live engine, so leaving the cursor
        // behind would make every following tick retry the same broken file).
        // The media is retried on the next pass; the row itself is kept unless
        // the file is really gone (see dropIfGone).
        // 只推进游标：PICK_SEQ / 洗牌行在下面成功分支的事务里，所以写盘失败时
        // 游标已前进而 pick 序号未动 —— 有意如此，避免坏文件钉住整个屏。
        dao.setLong(lastIdKey, image.id)
        // If this very media is already on that screen (small library, one-item
        // deck, shuffle wrap) re-decoding and re-writing it changes nothing and
        // costs a full decode + setBitmap.
        if (writtenRecently(dao, slot, image.id)) {
            AppLog.d(
                TAG,
                "Static $slot already shows ${image.displayName}; skipping re-write"
            )
            return StaticTickResult(StaticTickOutcome.ALREADY_SHOWING, image.id)
        }
        val (rotateMismatch, rotateClockwise) = rotatePrefs(dao)
        val applied = apply(context, image, which, rotateMismatch, rotateClockwise)
        if (!applied) {
            // The static (lock/home) loop used to retry the same unreadable
            // media on every timer tick. Drop the row when the file is really
            // gone (deleted/moved/permission revoked); transient failures keep
            // the row so a busy provider or an OOM is not treated as data loss.
            dropIfGone(context, image)
            return StaticTickResult(StaticTickOutcome.FAILED)
        }
        // The cursor advance, the "written" memo and the shuffle row all belong to
        // the same completed switch, so they commit as ONE transaction: the three
        // separate commits this used to be (2-3 settings rows + the deck write on
        // every tick) were pure SQLite journal/fsync work.
        db.withTransaction {
            recordWrite(dao, slot, image.id)
            // Advance the pick seed for the next tick / preview.
            dao.incrementLong(SettingsKeys.PICK_SEQ)
            // 最近 N 张不重复 (no-op while the window is off).
            PickOptions.recordShown(db, slot, image.id)
            if (scopedGroupId > 0L) {
                val scheduleDao = db.groupScheduleDao()
                scheduleDao.ensureRow(scopedGroupId, slot)
                scheduleDao.updateLastMedia(
                    scopedGroupId, slot, image.id, System.currentTimeMillis()
                )
            }
            if (mode == SwitchMode.SHUFFLE && image.id != 0L) {
                // One tiny row (plus one indexed DELETE when the pass restarted)
                // instead of re-writing the whole deck as a comma-separated string.
                if (shuffleDeckCleared) shuffleDao.clearSlot(slot, scopedGroupId)
                shuffleDao.insertShown(
                    listOf(
                        ShuffleShown(slot = slot, groupId = scopedGroupId, mediaId = image.id)
                    )
                )
            }
        }
        return StaticTickResult(StaticTickOutcome.APPLIED, image.id)
    }

    /**
     * Remember which media was written to [slot], and when. Shared by the timed
     * loops and the manual "set as wallpaper" path so [writtenRecently] sees the
     * truth for both screens (the lock memo used to live only in the switch
     * service).
     */
    internal suspend fun recordWrite(dao: SettingsDao, slot: String, imageId: Long) {
        try {
            val now = System.currentTimeMillis()
            if (slot == WallpaperTarget.SLOT_LOCK) {
                dao.setLong(SettingsKeys.LAST_LOCK_WRITE_ID, imageId)
                dao.setLong(SettingsKeys.LAST_LOCK_WRITE_AT, now)
            } else {
                dao.setLong(SettingsKeys.LAST_HOME_WRITE_ID, imageId)
                dao.setLong(SettingsKeys.LAST_HOME_WRITE_AT, now)
            }
        } catch (_: Exception) {
            // Bookkeeping only: never fail an already-applied wallpaper.
        }
    }

    /** True when [imageId] was written to [slot] within [WRITE_REPEAT_WINDOW_MS]. */
    internal suspend fun writtenRecently(
        dao: SettingsDao,
        slot: String,
        imageId: Long
    ): Boolean {
        if (imageId <= 0L) return false
        return try {
            val idKey =
                if (slot == WallpaperTarget.SLOT_LOCK) SettingsKeys.LAST_LOCK_WRITE_ID
                else SettingsKeys.LAST_HOME_WRITE_ID
            val atKey =
                if (slot == WallpaperTarget.SLOT_LOCK) SettingsKeys.LAST_LOCK_WRITE_AT
                else SettingsKeys.LAST_HOME_WRITE_AT
            val lastId = dao.getLong(idKey, 0L)
            val lastAt = dao.getLong(atKey, 0L)
            lastId == imageId &&
                System.currentTimeMillis() - lastAt < WRITE_REPEAT_WINDOW_MS
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Delete a media row whose file is permanently gone (see
     * [MediaProbe.isGone]). Called from the static switch loop after a failed
     * apply. Shares one implementation with the engine's self-heal and the UI
     * delete paths so every one of them forgets the same cursors (see
     * [dropGoneMedia]).
     */
    private suspend fun dropIfGone(context: Context, image: WallpaperImage) =
        dropGoneMedia(context, image, TAG)

}
