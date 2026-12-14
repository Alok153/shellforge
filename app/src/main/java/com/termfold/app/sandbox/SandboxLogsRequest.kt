package com.termfold.app.sandbox

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Asks whichever ShellForge window is running (the app or its bubble) to open
 * Settings → APK Sandbox so the newest event, including the crash that produced the notification,
 * is visible immediately.
 *
 * A notification cannot carry a full navigation request: the tapped activity may already be
 * alive, and its intent only needs to say which screen to reveal. The flag is consumed by the
 * composition, so an ordinary later launch is not hijacked.
 */
object SandboxLogsRequest {

    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    fun request() {
        _pending.value = true
    }

    fun consume() {
        _pending.value = false
    }
}
