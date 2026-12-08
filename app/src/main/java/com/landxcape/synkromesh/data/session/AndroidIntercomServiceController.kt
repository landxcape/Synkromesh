package com.landxcape.synkromesh.data.session

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.landxcape.synkromesh.domain.session.IntercomServiceController
import com.landxcape.synkromesh.service.IntercomForegroundService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AndroidIntercomServiceController @Inject constructor(
    @ApplicationContext private val context: Context
) : IntercomServiceController {

    override fun startIntercomService() {
        val intent = Intent(context, IntercomForegroundService::class.java).apply {
            action = IntercomForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    override fun stopIntercomService() {
        runCatching {
            context.stopService(Intent(context, IntercomForegroundService::class.java))
        }
    }
}
