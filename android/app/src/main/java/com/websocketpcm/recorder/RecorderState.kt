package com.websocketpcm.recorder

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 录音状态单例，供 Service 写入、UI 观察。 */
object RecorderState {
    private val _status = MutableStateFlow("Ready")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _frameCount = MutableStateFlow(0L)
    val frameCount: StateFlow<Long> = _frameCount.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    fun updateStatus(s: String) { _status.value = s }
    fun updateFrameCount(n: Long) { _frameCount.value = n }
    fun updateIsRunning(running: Boolean) { _isRunning.value = running }
    fun reset() {
        _status.value = "Ready"
        _frameCount.value = 0L
        _isRunning.value = false
    }
}
