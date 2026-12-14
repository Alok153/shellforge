package com.termfold.app.crash

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Asks whichever ShellForge window is running (the app or its bubble) to open
 * Settings → Device testing → Android Testing & Debug.
 *
 * A crash notification cannot carry a full navigation request: the tapped activity may already
 * be alive, and its intent only needs to say which screen to reveal. The flag is consumed by the
 * composition, so an ordinary later launch is not hijacked.
 */
object AndroidTestingRequest {

    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    fun request() {
        _pending.value = true
    }

    fun consume() {
        _pending.value = false
    }
}
