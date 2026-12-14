package com.termfold.app.adb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Asks whichever ShellForge window is running (the app or its bubble) to open the ADB screen.
 * The bubble notification cannot carry a full navigation request the way a folder can, so this
 * one-shot flag hands the screen over after the activity has started. The composition consumes it,
 * so a later normal launch is not hijacked.
 */
object AdbSettingsRequest {

    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    fun request() {
        _pending.value = true
    }

    fun consume() {
        _pending.value = false
    }
}
