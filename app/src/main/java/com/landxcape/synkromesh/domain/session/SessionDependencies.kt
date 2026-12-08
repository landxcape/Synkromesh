package com.landxcape.synkromesh.domain.session

import com.landxcape.synkromesh.data.datasource.audio.FeedbackTone
import com.landxcape.synkromesh.util.PreflightStatus
import kotlinx.coroutines.flow.StateFlow

interface PreflightGateway {
    val statusFlow: StateFlow<PreflightStatus>
    fun refresh()
    fun getRequiredPermissions(): List<String>
}

interface IntercomServiceController {
    fun startIntercomService()
    fun stopIntercomService()
}

interface FeedbackTonePlayer {
    fun playFeedbackTone(tone: FeedbackTone)
}

interface DiagnosticsLogger {
    fun info(tag: String, message: String)
    fun warn(tag: String, message: String)
    fun error(tag: String, message: String, throwable: Throwable? = null)
}
