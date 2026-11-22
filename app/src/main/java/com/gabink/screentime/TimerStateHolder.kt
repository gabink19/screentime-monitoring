package com.gabink.screentime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TimerUiState(
    val isRunning: Boolean = false,
    val isFinishing: Boolean = false,
    val totalMillis: Long = DEFAULT_MINUTES * 60_000L,
    val remainingMillis: Long = DEFAULT_MINUTES * 60_000L,
    val userName: String = ""
) {
    companion object {
        const val DEFAULT_MINUTES = 20
    }
}

object TimerStateHolder {
    private val _state = MutableStateFlow(TimerUiState())
    val state: StateFlow<TimerUiState> = _state.asStateFlow()

    fun update(state: TimerUiState) {
        _state.value = state
    }

    fun reset(defaultMinutes: Int = TimerUiState.DEFAULT_MINUTES) {
        val millis = defaultMinutes * 60_000L
        _state.value = TimerUiState(
            isRunning = false,
            isFinishing = false,
            totalMillis = millis,
            remainingMillis = millis,
            userName = ""
        )
    }
}
