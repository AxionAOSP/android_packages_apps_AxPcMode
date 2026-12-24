/*
 * Copyright (C) 2025-2026 AxionOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.axion.axpcmode.services

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.android.axion.axpcmode.di.IoScope
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.pcWallpaperDataStore by preferencesDataStore(name = "pc_wallpaper")

@Singleton
class DesktopWallpaperRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoScope private val ioScope: CoroutineScope,
) {
    companion object {
        private const val TAG = "DesktopWallpaperRepo"
        private const val PC_WALLPAPER_FILE = "pc_wallpaper.jpg"
        private const val KEY_SCALE_MODE = "wallpaper_scale_mode"
        private const val MAX_WALLPAPER_DIM = 2560
        private const val REFRESH_DEBOUNCE_MS = 120L
    }

    enum class ScaleMode { FILL, FIT, STRETCH, CENTER }

    private val dataStore: DataStore<Preferences> = context.pcWallpaperDataStore
    private val loadMutex = Mutex()
    private val _wallpaperBitmap = MutableStateFlow<Bitmap?>(null)
    private val _scaleMode = MutableStateFlow(ScaleMode.FILL)
    private val _hasCustomWallpaper = MutableStateFlow(false)
    @Volatile private var systemRefreshJob: Job? = null

    val wallpaperBitmap: StateFlow<Bitmap?> = _wallpaperBitmap.asStateFlow()
    val scaleMode: StateFlow<ScaleMode> = _scaleMode.asStateFlow()
    val hasCustomWallpaper: StateFlow<Boolean> = _hasCustomWallpaper.asStateFlow()

    private val wallpaperChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_WALLPAPER_CHANGED) {
                scheduleSystemWallpaperRefresh()
            }
        }
    }

    private val colorsChangedListener =
        WallpaperManager.OnColorsChangedListener { _, which ->
            if ((which and WallpaperManager.FLAG_SYSTEM) != 0) {
                scheduleSystemWallpaperRefresh()
            }
        }

    init {
        registerWallpaperObservers()
        ioScope.launch {
            dataStore.data.first().let { prefs ->
                _scaleMode.value = parseScaleMode(
                    prefs[stringPreferencesKey(KEY_SCALE_MODE)]
                )
            }
            loadMutex.withLock {
                loadWallpaperLocked()
            }
        }
    }

    private fun registerWallpaperObservers() {
        try {
            context.registerReceiver(
                wallpaperChangedReceiver,
                IntentFilter(Intent.ACTION_WALLPAPER_CHANGED),
                Context.RECEIVER_EXPORTED,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register wallpaper receiver", e)
        }
        try {
            WallpaperManager.getInstance(context).addOnColorsChangedListener(
                colorsChangedListener,
                Handler(Looper.getMainLooper()),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register wallpaper color listener", e)
        }
    }

    private fun scheduleSystemWallpaperRefresh() {
        if (_hasCustomWallpaper.value) return
        systemRefreshJob?.cancel()
        systemRefreshJob = ioScope.launch {
            delay(REFRESH_DEBOUNCE_MS)
            loadMutex.withLock {
                if (!_hasCustomWallpaper.value) {
                    loadSystemWallpaperLocked()
                }
            }
        }
    }

    private fun parseScaleMode(value: String?): ScaleMode = when (value) {
        ScaleMode.FIT.name -> ScaleMode.FIT
        ScaleMode.STRETCH.name -> ScaleMode.STRETCH
        ScaleMode.CENTER.name -> ScaleMode.CENTER
        ScaleMode.FILL.name,
        "CENTER_CROP",
        null -> ScaleMode.FILL
        else -> ScaleMode.FILL
    }

    private fun loadWallpaperLocked() {
        val customFile = File(context.filesDir, PC_WALLPAPER_FILE)
        if (customFile.exists()) {
            try {
                decodeFileBounded(customFile)?.let { bitmap ->
                    _wallpaperBitmap.value = bitmap
                    _hasCustomWallpaper.value = true
                    return
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load custom wallpaper", e)
            }
        }
        loadSystemWallpaperLocked()
    }

    private fun loadSystemWallpaperLocked() {
        val wm = WallpaperManager.getInstance(context)
        var loaded: Bitmap? = null
        var usedBuiltInFallback = false
        try {
            loaded = wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)?.use { pfd ->
                decodePfdBounded(pfd)
            }
            if (loaded == null) {
                loaded = wm.getWallpaperInfo(WallpaperManager.FLAG_SYSTEM)
                    ?.loadThumbnail(context.packageManager)
                    ?.let { scaleBitmapIfNeeded(it.toBitmap()) }
            }
            if (loaded == null) {
                val sysDrawable = wm.getDrawable(WallpaperManager.FLAG_SYSTEM)
                if (sysDrawable != null) {
                    loaded = scaleBitmapIfNeeded(sysDrawable.toBitmap())
                } else if (_wallpaperBitmap.value == null) {
                    usedBuiltInFallback = true
                    loaded = wm.builtInDrawable?.let { scaleBitmapIfNeeded(it.toBitmap()) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load system wallpaper", e)
        }
        if (loaded != null) {
            _wallpaperBitmap.value = loaded
        }
        _hasCustomWallpaper.value = false
        if (usedBuiltInFallback) {
            systemRefreshJob?.cancel()
            systemRefreshJob = ioScope.launch {
                delay(400L)
                loadMutex.withLock {
                    if (!_hasCustomWallpaper.value) {
                        val refreshed =
                            runCatching {
                                wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)?.use { pfd ->
                                    decodePfdBounded(pfd)
                                } ?: wm.getDrawable(WallpaperManager.FLAG_SYSTEM)?.let {
                                    scaleBitmapIfNeeded(it.toBitmap())
                                }
                            }.getOrNull()
                        if (refreshed != null) {
                            _wallpaperBitmap.value = refreshed
                        }
                    }
                }
            }
        }
    }

    fun setWallpaper(uri: Uri) {
        systemRefreshJob?.cancel()
        ioScope.launch {
            loadMutex.withLock {
                val tmpFile = File(context.filesDir, "$PC_WALLPAPER_FILE.tmp")
                val outFile = File(context.filesDir, PC_WALLPAPER_FILE)
                try {
                    val bitmap = decodeUriBounded(uri) ?: return@withLock
                    tmpFile.outputStream().use { out ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                    _wallpaperBitmap.value = bitmap
                    _hasCustomWallpaper.value = true
                } catch (e: Exception) {
                    tmpFile.delete()
                    Log.e(TAG, "Failed to set wallpaper", e)
                }
            }
        }
    }

    fun removeWallpaper() {
        systemRefreshJob?.cancel()
        ioScope.launch {
            loadMutex.withLock {
                try {
                    File(context.filesDir, PC_WALLPAPER_FILE).delete()
                    loadSystemWallpaperLocked()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to remove wallpaper", e)
                }
            }
        }
    }

    private fun decodeUriBounded(uri: Uri): Bitmap? {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val maxEdge = max(w, h)
            if (maxEdge > MAX_WALLPAPER_DIM) {
                val ratio = MAX_WALLPAPER_DIM.toFloat() / maxEdge.toFloat()
                decoder.setTargetSize(
                    (w * ratio).roundToInt().coerceAtLeast(1),
                    (h * ratio).roundToInt().coerceAtLeast(1),
                )
            }
        }
    }

    private fun decodeFileBounded(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)?.let(::scaleBitmapIfNeeded)
    }

    private fun decodePfdBounded(pfd: ParcelFileDescriptor): Bitmap? {
        val fd = pfd.fileDescriptor
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(fd, null, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        Os.lseek(fd, 0L, OsConstants.SEEK_SET)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFileDescriptor(fd, null, opts)?.let(::scaleBitmapIfNeeded)
    }

    private fun computeSampleSize(width: Int, height: Int): Int {
        var sample = 1
        val maxEdge = max(width, height)
        while (maxEdge / (sample * 2) >= MAX_WALLPAPER_DIM) {
            sample *= 2
        }
        return sample
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap): Bitmap {
        val maxEdge = max(bitmap.width, bitmap.height)
        if (maxEdge <= MAX_WALLPAPER_DIM) return bitmap
        val ratio = MAX_WALLPAPER_DIM.toFloat() / maxEdge.toFloat()
        val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    fun setScaleMode(mode: ScaleMode) {
        _scaleMode.value = mode
        ioScope.launch {
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey(KEY_SCALE_MODE)] = mode.name
            }
        }
    }
}
