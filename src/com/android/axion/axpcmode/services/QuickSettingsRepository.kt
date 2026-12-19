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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.hardware.display.BrightnessInfo
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.provider.Settings
import com.android.axion.compose.preferences.SettingsFlow
import com.android.axion.compose.preferences.SettingsType
import com.android.axion.platform.AxFeatureState
import com.android.axion.platform.AxPlatformClient
import com.android.axion.platform.AxPlatformFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn

data class QSTileData(
    val spec: String,
    val label: String,
    val secondaryLabel: String,
    val state: Int,
    val isTransient: Boolean,
    val icon: Icon? = null,
)

data class AvailableTileData(
    val spec: String,
    val label: String,
    val icon: Icon? = null,
)

class QuickSettingsRepository(
    val context: Context,
    private val platformRepo: AxPlatformRepository,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val systemSettings = SettingsFlow(context.contentResolver, SettingsType.SYSTEM)

    private val _brightnessInfo = MutableStateFlow<BrightnessInfo?>(null)
    val brightnessInfo = _brightnessInfo.asStateFlow()

    val isAutoBrightness = systemSettings
        .observeInt(Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        .map { it == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC }
        .onEach { _brightnessInfo.value = context.display?.brightnessInfo }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            systemSettings.getInt(
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC,
        )

    private val _volume = MutableStateFlow(0f)
    val volume = _volume.asStateFlow()

    private val _maxVolume = MutableStateFlow(1f)
    val maxVolume = _maxVolume.asStateFlow()

    private val _qsTiles = MutableStateFlow<List<QSTileData>>(emptyList())
    val qsTiles = _qsTiles.asStateFlow()

    private val _availableTiles = MutableStateFlow<List<AvailableTileData>>(emptyList())
    val availableTiles = _availableTiles.asStateFlow()

    private var savedSpecs = platformRepo.getSavedTileSpecs()
    private val tileCollectorJobs = mutableListOf<Job>()
    private var panelVisible = false
    private var refreshJob: Job? = null
    private var customUnbindJob: Job? = null

    private var userSlidingVolume = false
    private var volumeDebounceJob: Job? = null

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != "android.media.VOLUME_CHANGED_ACTION") return
            if (userSlidingVolume) return
            val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
            if (stream == AudioManager.STREAM_MUSIC) {
                _volume.value = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
            }
        }
    }

    init {
        _maxVolume.value = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toFloat()
        _volume.value = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
        _brightnessInfo.value = context.display?.brightnessInfo

        context.registerReceiver(
            volumeReceiver,
            IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
            Context.RECEIVER_NOT_EXPORTED,
        )

        platformRepo.connect()
        platformRepo.keysFlow
            .onEach { key ->
                if (key == AxPlatformClient.KEY_SUPPORTED_FEATURES ||
                    _availableTiles.value.isEmpty()
                ) {
                    refreshTiles()
                } else if (AxPlatformFeature.isCustomFeature(key)) {
                    updateAvailableTileLabelOrIcon(key)
                }
            }
            .launchIn(scope)
        refreshTiles()
        collectTileStates()
    }

    private fun updateAvailableTileLabelOrIcon(spec: String) {
        scope.launch {
            val state = withContext(Dispatchers.IO) { platformRepo.getState(spec) }
            if (state.isEmpty) return@launch
            val current = _availableTiles.value
            val idx = current.indexOfFirst { it.spec == spec }
            if (idx >= 0) {
                val updated = current.toMutableList()
                updated[idx] = AvailableTileData(
                    spec = spec,
                    label = state.label ?: updated[idx].label,
                    icon = state.icon ?: updated[idx].icon,
                )
                _availableTiles.value = updated
            }
        }
    }

    private fun applySingleTileState(spec: String, state: AxFeatureState) {
        if (state.isEmpty) return
        val current = _qsTiles.value
        val idx = current.indexOfFirst { it.spec == spec }
        if (idx >= 0) {
            val next = stateToTileData(spec, state)
            if (current[idx] != next) {
                val mutable = current.toMutableList()
                mutable[idx] = next
                _qsTiles.value = mutable
            }
        }
    }

    fun refreshTiles() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val (supported, allStates) =
                withContext(Dispatchers.IO) {
                    platformRepo.getSupportedFeatures().toList() to platformRepo.getAllStates()
                }
            if (supported.isNotEmpty() && !platformRepo.hasSavedTileSpecs()) {
                val supportedSet = supported.toSet()
                val prunedDefaults = AxPlatformRepository.DEFAULT_TILES.filter { it in supportedSet }
                if (prunedDefaults.isNotEmpty() && prunedDefaults != savedSpecs) {
                    savedSpecs = prunedDefaults
                    collectTileStates()
                }
            }
            val activeSnapshot = savedSpecs
            val previous = _qsTiles.value.associateBy { it.spec }
            _qsTiles.value =
                activeSnapshot.map { spec ->
                    val state = allStates[spec]
                    if (state == null || state.isEmpty) {
                        previous[spec] ?: stateToTileData(spec, AxFeatureState.fromBundle(null))
                    } else {
                        stateToTileData(spec, state)
                    }
                }
            if (supported.isNotEmpty()) {
                val activeSet = activeSnapshot.toSet()
                _availableTiles.value =
                    supported
                        .filter { it !in activeSet }
                        .map { spec ->
                            val state = allStates[spec]
                            AvailableTileData(
                                spec = spec,
                                label = state?.label ?: spec,
                                icon = state?.icon,
                            )
                        }
            }
        }
    }

    fun clickTile(spec: String) {
        platformRepo.toggle(spec)
    }

    fun onEditModeEntered() {
        scope.launch(Dispatchers.IO) {
            platformRepo.discoverCustomTiles()
        }
        refreshTiles()
    }

    fun setPanelVisible(visible: Boolean) {
        if (panelVisible == visible) return
        panelVisible = visible
        customUnbindJob?.cancel()
        if (visible) {
            pushCustomListeningNow(active = true)
            refreshTiles()
        } else {
            customUnbindJob = scope.launch {
                delay(CUSTOM_UNBIND_GRACE_MS)
                if (!panelVisible) {
                    pushCustomListeningNow(active = false)
                }
            }
        }
    }

    private fun pushCustomListeningNow(active: Boolean) {
        val customCsv =
            if (active) {
                savedSpecs.filter { AxPlatformFeature.isCustomFeature(it) }.joinToString(",")
            } else {
                ""
            }
        scope.launch(Dispatchers.IO) {
            platformRepo.setCustomTilesListening(customCsv)
        }
    }

    fun saveTiles(specs: List<String>) {
        savedSpecs = specs
        platformRepo.saveTileSpecs(specs)
        collectTileStates()
        refreshTiles()
    }

    private fun collectTileStates() {
        tileCollectorJobs.forEach { it.cancel() }
        tileCollectorJobs.clear()
        if (panelVisible) {
            pushCustomListeningNow(active = true)
        }
        savedSpecs.forEach { spec ->
            val job =
                platformRepo
                    .stateFlow(spec)
                    .onEach { state -> applySingleTileState(spec, state) }
                    .launchIn(scope)
            tileCollectorJobs.add(job)
        }
    }

    fun setBrightness(linear: Float) {
        displayManager.setBrightness(context.display?.displayId ?: 0, linear)
    }

    fun setAutoBrightness(enabled: Boolean) {
        systemSettings.putInt(
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            if (enabled) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
        )
    }

    fun setVolume(volume: Float) {
        userSlidingVolume = true
        volumeDebounceJob?.cancel()
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume.toInt(), 0)
        _volume.value = volume
        volumeDebounceJob = scope.launch {
            delay(300)
            userSlidingVolume = false
        }
    }

    fun onDestroy() {
        panelVisible = false
        refreshJob?.cancel()
        customUnbindJob?.cancel()
        volumeDebounceJob?.cancel()
        tileCollectorJobs.forEach { it.cancel() }
        tileCollectorJobs.clear()
        runCatching { context.unregisterReceiver(volumeReceiver) }
        scope.launch(Dispatchers.IO) {
            platformRepo.setCustomTilesListening("")
            platformRepo.disconnect()
        }
    }

    companion object {
        private const val CUSTOM_UNBIND_GRACE_MS = 15_000L

        private fun stateToTileData(spec: String, state: AxFeatureState): QSTileData =
            QSTileData(
                spec = spec,
                label = state.label ?: spec,
                secondaryLabel = state.secondaryLabel ?: "",
                state = state.tileState,
                isTransient = false,
                icon = state.icon,
            )
    }
}
