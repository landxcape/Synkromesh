package com.landxcape.synkromesh.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.landxcape.synkromesh.R
import com.landxcape.synkromesh.data.datasource.audio.AudioToneFeedbackGenerator
import com.landxcape.synkromesh.data.datasource.audio.FeedbackTone
import com.landxcape.synkromesh.data.datasource.audio.TacticalVoiceCueEngine
import com.landxcape.synkromesh.data.session.SessionController
import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.model.SessionPhase
import com.landxcape.synkromesh.domain.repository.IntercomRepository
import com.landxcape.synkromesh.domain.repository.MeshNetworkRepository
import com.landxcape.synkromesh.presentation.MainActivity
import com.landxcape.synkromesh.util.DiagnosticsLogStore
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class IntercomForegroundService : Service() {

    @Inject
    lateinit var sessionController: SessionController

    @Inject
    lateinit var intercomRepository: IntercomRepository

    @Inject
    lateinit var meshNetworkRepository: MeshNetworkRepository

    @Inject
    lateinit var headsetMediaButtonManager: HeadsetMediaButtonManager

    @Inject
    lateinit var audioToneFeedbackGenerator: AudioToneFeedbackGenerator

    @Inject
    lateinit var tacticalVoiceCueEngine: TacticalVoiceCueEngine

    @Inject
    lateinit var diagnostics: DiagnosticsLogStore

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var peerMonitoringJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var lastNotificationStatusText: String? = null

    companion object {
        private const val TAG = "IntercomService"
        const val CHANNEL_ID = "synkromesh_intercom_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "ACTION_START_INTERCOM"
        const val ACTION_STOP = "ACTION_STOP_INTERCOM"
        const val ACTION_STOP_AND_EXIT = "ACTION_STOP_AND_EXIT"

        private val _isLowLatencyModeFlow = MutableStateFlow(false)
        val isLowLatencyModeFlow: StateFlow<Boolean> = _isLowLatencyModeFlow.asStateFlow()
    }

    override fun onCreate() {
        super.onCreate()
        acquireWakeLock()
        acquireWifiLock()
        acquireMulticastLock()
        createNotificationChannel()
        setupHeadsetButtonInterception()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            diagnostics.warn(TAG, "Null intent onStartCommand; stopping service")
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP, ACTION_STOP_AND_EXIT -> {
                handleStopAction()
                return START_NOT_STICKY
            }
            else -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    diagnostics.warn(TAG, "RECORD_AUDIO missing; refusing foreground promotion")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!startForegroundWithNotification()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                headsetMediaButtonManager.activateMediaSession()
                startPeerNotificationMonitoring()
                return START_NOT_STICKY
            }
        }
    }

    private fun handleStopAction() {
        peerMonitoringJob?.cancel()
        peerMonitoringJob = null
        headsetMediaButtonManager.deactivateMediaSession()
        serviceScope.launch {
            withContext(NonCancellable) {
                runCatching { sessionController.standbySession() }
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startPeerNotificationMonitoring() {
        if (peerMonitoringJob?.isActive == true) return
        val knownPeers = mutableMapOf<String, String>()
        val batteryAlerted = mutableSetOf<String>()
        peerMonitoringJob = serviceScope.launch {
            meshNetworkRepository.observePeers().collect { peers ->
                val activeChannel = (sessionController.sessionPhase.value as? SessionPhase.Active)?.channel ?: 1
                val currentPeers = peers.associate { it.id to it.callsign }
                for (peer in peers) {
                    if (!knownPeers.containsKey(peer.id)) {
                        tacticalVoiceCueEngine.announcePeerJoined(peer.callsign, activeChannel)
                    }
                    val bat = peer.batteryPercent
                    if (bat != null && bat <= 20 && batteryAlerted.add(peer.id)) {
                        tacticalVoiceCueEngine.announceBatteryCritical(peer.callsign, bat)
                    } else if (bat != null && bat > 25) {
                        batteryAlerted.remove(peer.id)
                    }
                }
                for ((oldId, oldCallsign) in knownPeers) {
                    if (!currentPeers.containsKey(oldId)) {
                        tacticalVoiceCueEngine.announcePeerLost(oldCallsign)
                        batteryAlerted.remove(oldId)
                    }
                }
                knownPeers.clear()
                knownPeers.putAll(currentPeers)

                val statusText = if (peers.isEmpty()) {
                    "Mesh Searching • Helmet SCO Ready"
                } else {
                    "Mesh Active • ${peers.size} Rider(s) Connected"
                }
                if (statusText != lastNotificationStatusText) {
                    lastNotificationStatusText = statusText
                    val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(statusText))
                }
            }
        }
    }

    private fun setupHeadsetButtonInterception() {
        headsetMediaButtonManager.onButtonEventListener = { isDown ->
            serviceScope.launch {
                val mode = intercomRepository.observeIntercomMode().first()
                if (mode == IntercomMode.PUSH_TO_TALK) {
                    if (isDown) {
                        intercomRepository.handlePttPress(true)
                        audioToneFeedbackGenerator.playFeedbackTone(FeedbackTone.MIC_OPEN)
                    } else {
                        intercomRepository.handlePttPress(false)
                        audioToneFeedbackGenerator.playFeedbackTone(FeedbackTone.MIC_MUTED)
                    }
                } else if (isDown) {
                    intercomRepository.toggleMicrophoneMute().onSuccess { isMuted ->
                        val tone = if (isMuted) FeedbackTone.MIC_MUTED else FeedbackTone.MIC_OPEN
                        audioToneFeedbackGenerator.playFeedbackTone(tone)
                    }
                }
            }
        }
    }

    private fun startForegroundWithNotification(): Boolean {
        val initialStatus = "Intercom Active - Helmet SCO & Mesh Ready"
        lastNotificationStatusText = initialStatus
        val notification = buildNotification(initialStatus)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                startForeground(NOTIFICATION_ID, notification, serviceType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            diagnostics.error(TAG, "startForeground failed", t)
            false
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, IntercomForegroundService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.intercom_notification_title))
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "STOP INTERCOM",
                stopIntent
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.intercom_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.intercom_notification_channel_desc)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Synkromesh::IntercomWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val isLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val lockType = if (isLowLatency) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = runCatching {
            wifiManager?.createWifiLock(lockType, "Synkromesh::IntercomWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { err ->
            diagnostics.warn(TAG, "Failed to acquire Wi-Fi lock: ${err.message}")
        }.getOrNull()
        _isLowLatencyModeFlow.value = isLowLatency && wifiLock?.isHeld == true
    }

    private fun acquireMulticastLock() {
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("Synkromesh::IntercomMulticastLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (err: Exception) {
            diagnostics.warn(TAG, "Failed to acquire multicast lock: ${err.message}")
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        peerMonitoringJob?.cancel()
        peerMonitoringJob = null
        headsetMediaButtonManager.deactivateMediaSession()
        serviceScope.launch {
            withContext(NonCancellable) {
                runCatching { sessionController.standbySession() }
            }
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        peerMonitoringJob?.cancel()
        peerMonitoringJob = null
        headsetMediaButtonManager.onButtonEventListener = null
        headsetMediaButtonManager.onButtonClickListener = null
        headsetMediaButtonManager.deactivateMediaSession()
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
        wifiLock = null
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        multicastLock = null
        _isLowLatencyModeFlow.value = false
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
