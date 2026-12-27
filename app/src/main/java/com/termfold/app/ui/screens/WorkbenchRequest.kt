package com.termfold.app.ui.screens

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One-shot request from Chat code blocks ("Use in Project" -> Open in Workbench) to switch the
 * top-level mode to Workbench, register the project folder, and open the saved file in the editor.
 */
object WorkbenchRequest {
    data class Open(
        val projectDir: String,
        val filePath: String? = null,
    )

    private val _pending = MutableStateFlow<Open?>(null)
    val pending: StateFlow<Open?> = _pending.asStateFlow()

    fun request(projectDir: String, filePath: String? = null) {
        _pending.value = Open(projectDir, filePath)
    }

    fun consume(open: Open) {
        if (_pending.value == open) _pending.value = null
    }
}
