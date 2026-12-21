package com.landxcape.synkromesh.presentation.intercom.components

import com.landxcape.synkromesh.BuildConfig
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import com.landxcape.synkromesh.domain.model.HelmetAcousticProfile
import com.landxcape.synkromesh.domain.model.HotspotClientState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.landxcape.synkromesh.domain.model.GroupingMode
import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.model.MeshState
import com.landxcape.synkromesh.presentation.intercom.IntercomUiEvent
import com.landxcape.synkromesh.presentation.intercom.IntercomUiState
import com.landxcape.synkromesh.presentation.theme.AccentAmber
import com.landxcape.synkromesh.presentation.theme.AccentCyan
import com.landxcape.synkromesh.presentation.theme.AccentGreen
import com.landxcape.synkromesh.presentation.theme.ActionOffWhite
import com.landxcape.synkromesh.presentation.theme.ActionOffWhitePressed
import com.landxcape.synkromesh.presentation.theme.ActionOffWhiteSubtext
import com.landxcape.synkromesh.presentation.theme.BorderFocus
import com.landxcape.synkromesh.presentation.theme.BorderSubtle
import com.landxcape.synkromesh.presentation.theme.DarkBackground
import com.landxcape.synkromesh.presentation.theme.DarkSurface
import com.landxcape.synkromesh.presentation.theme.DarkSurfaceElevated
import com.landxcape.synkromesh.presentation.theme.TextMuted
import com.landxcape.synkromesh.presentation.theme.TextPrimary
import com.landxcape.synkromesh.presentation.theme.TextSecondary
import com.landxcape.synkromesh.util.RideQrData
import com.landxcape.synkromesh.util.RideQrManager
import kotlinx.coroutines.launch

/**
 * Phase 1: Ride Staging Lobby
 * Swappable PageView.builder-style HorizontalPager with synchronized top tabs.
 * Tab Order: [ OPEN MESH ] [ LEAD PACK ] [ JOIN PACK ].
 * Includes Transmission Mode Selector (PTT / TOGGLE / ALWAYS ON) and bottom-pinned hero CTA.
 */
@Composable
fun RideStagingPage(
    uiState: IntercomUiState,
    onEvent: (IntercomUiEvent) -> Unit,
    onScanQr: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()

    // Map GroupingMode to Page Index: 0 -> AUDIO, 1 -> OPEN_MESH, 2 -> LEAD, 3 -> JOIN
    val initialPage = when (uiState.groupingMode) {
        GroupingMode.OPEN_MESH -> 1
        GroupingMode.LEAD -> 2
        GroupingMode.JOIN -> 3
    }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { 4 })
    val latestGroupingMode by rememberUpdatedState(uiState.groupingMode)

    // Synchronize pager swipe with ViewModel groupingMode ONLY on tabs 1..3 (Tab 0 AUDIO preserves active grouping/token)
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val targetMode = when (page) {
                1 -> GroupingMode.OPEN_MESH
                2 -> GroupingMode.LEAD
                3 -> GroupingMode.JOIN
                else -> null
            }
            if (targetMode != null && targetMode != latestGroupingMode) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onEvent(IntercomUiEvent.SelectGroupingMode(targetMode))
            }
        }
    }

    // Keep pager synced if external state changes groupingMode (e.g. from QR scan)
    var lastObservedMode by remember { mutableStateOf(uiState.groupingMode) }
    LaunchedEffect(uiState.groupingMode) {
        if (uiState.groupingMode != lastObservedMode) {
            lastObservedMode = uiState.groupingMode
            val expectedPage = when (uiState.groupingMode) {
                GroupingMode.OPEN_MESH -> if (pagerState.currentPage in 0..1) pagerState.currentPage else 1
                GroupingMode.LEAD -> 2
                GroupingMode.JOIN -> 3
            }
            if (pagerState.settledPage != expectedPage && pagerState.targetPage != expectedPage && !pagerState.isScrollInProgress) {
                pagerState.animateScrollToPage(expectedPage)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 1. Top Technical Header Bar
                TechnicalHeaderBar(
                    callsign = uiState.callsign,
                    isScoConnected = uiState.audioRouting.isScoConnected,
                    headsetName = uiState.audioRouting.connectedDeviceName,
                    onEditCallsign = { onEvent(IntercomUiEvent.SetCallsignDialogVisible(true)) },
                    onToggleSco = { onEvent(IntercomUiEvent.ToggleBluetoothScoClicked) },
                    onOpenSettings = { onEvent(IntercomUiEvent.SetSettingsVisible(true)) }
                )

                Spacer(modifier = Modifier.height(14.dp))

                // 2. Perfectly Aligned 4-Segment Tabs
                BalancedSegmentedTabs(
                    selectedPage = pagerState.targetPage,
                    onSelectPage = { pageIndex ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        coroutineScope.launch {
                            pagerState.animateScrollToPage(pageIndex)
                        }
                    }
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // 3. Swappable Horizontal Pager (Full-bleed viewport; pages own their horizontal padding)
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) { page ->
                when (page) {
                    0 -> AudioHardwareContent(
                        uiState = uiState,
                        onEvent = onEvent
                    )
                    1 -> OpenMeshContent(
                        selectedChannel = uiState.rideChannel,
                        onSelectChannel = { ch ->
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onEvent(IntercomUiEvent.SaveRideChannel(ch))
                        }
                    )
                    2 -> LeadPackContent(
                        channel = uiState.rideChannel,
                        callsign = uiState.callsign,
                        packToken = uiState.packToken,
                        riderCount = uiState.riders.size,
                        onRegenerateToken = { onEvent(IntercomUiEvent.RegenerateLeadToken) }
                    )
                    3 -> JoinPackContent(
                        rideChannel = uiState.rideChannel,
                        meshState = uiState.meshState,
                        clientState = uiState.hotspotClientState,
                        connectedSsid = uiState.connectedHotspotSsid,
                        packToken = uiState.packToken,
                        joinedLeadCallsign = uiState.joinedLeadCallsign,
                        groupingMode = uiState.groupingMode,
                        onScanQr = onScanQr,
                        onClearPair = { onEvent(IntercomUiEvent.ClearJoinedPack) },
                        onDisconnect = { onEvent(IntercomUiEvent.DisconnectHotspotClicked) }
                    )
                }
            }

            // Clearance for bottom pinned launch action console + system navigation bar
            Spacer(
                modifier = Modifier
                    .navigationBarsPadding()
                    .height(86.dp)
            )
        }

        // 4. Bottom-Pinned Hero Action Console
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
            color = DarkBackground.copy(alpha = 0.98f),
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            val formattedCh = if (uiState.rideChannel < 10) "0${uiState.rideChannel}" else "${uiState.rideChannel}"
            val activeLabel = when (uiState.groupingMode) {
                GroupingMode.OPEN_MESH -> "ENGAGE OPEN MESH // CH $formattedCh"
                GroupingMode.LEAD -> "START LEAD PACK // CH $formattedCh"
                GroupingMode.JOIN -> "START JOINED PACK // CH $formattedCh"
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp)
            ) {
                PrecisionActionButton(
                    text = "START INTERCOM",
                    subtext = when (pagerState.targetPage) {
                        0 -> "$activeLabel (AUDIO READY)"
                        1 -> "ENGAGE OPEN MESH // CH $formattedCh"
                        2 -> "START LEAD PACK // CH $formattedCh"
                        3 -> "START JOINED PACK // CH $formattedCh"
                        else -> activeLabel
                    },
                    isOnline = pagerState.targetPage == 2 && uiState.packToken != null,
                    isLoading = uiState.isSessionEngaging,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        val targetMode = when (pagerState.targetPage) {
                            1 -> GroupingMode.OPEN_MESH
                            2 -> GroupingMode.LEAD
                            3 -> GroupingMode.JOIN
                            else -> uiState.groupingMode
                        }
                        if (targetMode != uiState.groupingMode) {
                            onEvent(IntercomUiEvent.SelectGroupingMode(targetMode))
                        }
                        onEvent(IntercomUiEvent.EngageIntercom)
                    }
                )
            }
        }
    }
}

@Composable
private fun BalancedSegmentedTabs(
    selectedPage: Int,
    onSelectPage: (Int) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp),
        color = DarkSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val tabs = listOf("AUDIO", "OPEN MESH", "LEAD PACK", "JOIN PACK")
            tabs.forEachIndexed { index, title ->
                val isSelected = selectedPage == index
                val bgColor by animateColorAsState(
                    targetValue = if (isSelected) DarkSurfaceElevated else Color.Transparent,
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "tabBg"
                )
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) TextPrimary else TextMuted,
                    label = "tabText"
                )

                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(9.dp))
                        .clickable { onSelectPage(index) },
                    color = bgColor,
                    shape = RoundedCornerShape(9.dp),
                    border = if (isSelected) BorderStroke(1.dp, BorderFocus) else null
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = title,
                            fontSize = 10.sp,
                            fontWeight = if (isSelected) FontWeight.Black else FontWeight.Bold,
                            letterSpacing = 0.2.sp,
                            color = textColor
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TechnicalHeaderBar(
    callsign: String,
    isScoConnected: Boolean,
    headsetName: String?,
    onEditCallsign: () -> Unit,
    onToggleSco: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left: Branding & Callsign
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onEditCallsign() }
                .padding(vertical = 2.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "SYNKROMESH",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextMuted,
                    letterSpacing = 2.sp
                )
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Default.Edit,
                    contentDescription = null,
                    tint = TextMuted,
                    modifier = Modifier.size(12.dp)
                )
            }
            Text(
                text = callsign.uppercase(),
                fontSize = 18.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = (-0.5).sp,
                color = TextPrimary
            )
        }

        // Right: Hardware SCO Audio Pill + Preflight Settings Button
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onToggleSco() },
                color = DarkSurface,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (isScoConnected) BorderFocus else BorderSubtle)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (isScoConnected) AccentGreen else AccentAmber)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (isScoConnected) {
                            (headsetName ?: "BT HEADSET").take(12).uppercase()
                        } else {
                            "PHONE MIC"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Surface(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onOpenSettings() },
                color = DarkSurface,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "Settings",
                        tint = TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioHardwareContent(
    uiState: IntercomUiState,
    onEvent: (IntercomUiEvent) -> Unit
) {
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
            // Title & Preflight Status
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "HARDWARE PREFLIGHT",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextMuted,
                    letterSpacing = 1.sp
                )

                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onEvent(IntercomUiEvent.SetPermissionSheetVisible(true)) },
                    color = if (uiState.preflightStatus.isReadyForIntercom) AccentGreen.copy(alpha = 0.15f) else AccentAmber.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, if (uiState.preflightStatus.isReadyForIntercom) AccentGreen else AccentAmber)
                ) {
                    Text(
                        text = if (uiState.preflightStatus.isReadyForIntercom) "SYSTEM READY" else "PERMISSIONS",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (uiState.preflightStatus.isReadyForIntercom) AccentGreen else AccentAmber,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // 1. Live VU Mic Audio Level Meter
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "LIVE MIC INPUT LEVEL",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextSecondary
                    )
                    Text(
                        text = "${(uiState.micAudioLevel * 100).toInt()}%",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (uiState.micAudioLevel > 0.05f) AccentGreen else TextMuted
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                // Progress Bar
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                    color = DarkBackground,
                    shape = RoundedCornerShape(4.dp),
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(fraction = uiState.micAudioLevel.coerceIn(0f, 1f))
                                .background(if (uiState.micAudioLevel > 0.6f) AccentAmber else AccentGreen)
                        )
                    }
                }
            }

            // 2. Audio Routing Cards: Bluetooth SCO & Speakerphone
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Bluetooth SCO Card
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onEvent(IntercomUiEvent.ToggleBluetoothScoClicked) },
                    color = if (uiState.audioRouting.isScoConnected) DarkSurfaceElevated else DarkBackground,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (uiState.audioRouting.isScoConnected) AccentGreen else BorderSubtle)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Headset,
                                contentDescription = null,
                                tint = if (uiState.audioRouting.isScoConnected) AccentGreen else TextMuted,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "BLUETOOTH",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (uiState.audioRouting.isScoConnected) AccentGreen else TextMuted
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (uiState.audioRouting.isScoConnected) {
                                (uiState.audioRouting.connectedDeviceName ?: "HELMET HEADSET").take(12)
                            } else {
                                "CONNECT"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )
                    }
                }

                // Speakerphone Card
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onEvent(IntercomUiEvent.ToggleSpeakerphoneClicked) },
                    color = if (uiState.isSpeakerphoneOn) DarkSurfaceElevated else DarkBackground,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (uiState.isSpeakerphoneOn) AccentCyan else BorderSubtle)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Speaker,
                                contentDescription = null,
                                tint = if (uiState.isSpeakerphoneOn) AccentCyan else TextMuted,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "SPEAKER",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (uiState.isSpeakerphoneOn) AccentCyan else TextMuted
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (uiState.isSpeakerphoneOn) "ACTIVE" else "OFF",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )
                    }
                }
            }

            // 3. Helmet Acoustic Profile & Dynamic Speed Gain Card
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp)),
                color = DarkBackground,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // Header with Master Speed Gain Status
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "HELMET ACOUSTIC PROFILE",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = TextSecondary
                            )
                            Text(
                                text = "Voice tuning & wind rejection",
                                fontSize = 9.sp,
                                color = TextMuted
                            )
                        }

                        // Real-time gain status badge
                        Surface(
                            color = if (uiState.isSpeedGainEnabled && uiState.dynamicGain > 1.05f) AccentAmber.copy(alpha = 0.15f) else DarkSurface,
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, if (uiState.isSpeedGainEnabled && uiState.dynamicGain > 1.05f) AccentAmber else BorderSubtle)
                        ) {
                            Text(
                                text = if (!uiState.isSpeedGainEnabled) "FLAT (1.0x)" else String.format(java.util.Locale.US, "%.1fx BOOST", uiState.dynamicGain),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (!uiState.isSpeedGainEnabled) TextMuted else if (uiState.dynamicGain > 1.05f) AccentAmber else AccentCyan,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                        }
                    }

                    // 4-Segment Profile Selector
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        HelmetAcousticProfile.entries.forEach { profile ->
                            val isSelected = profile == uiState.helmetProfile
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onEvent(IntercomUiEvent.SelectHelmetProfile(profile)) },
                                color = if (isSelected) AccentCyan.copy(alpha = 0.15f) else DarkSurface,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, if (isSelected) AccentCyan else BorderSubtle)
                            ) {
                                Column(
                                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = when (profile) {
                                            HelmetAcousticProfile.STANDARD_FLAT -> "NORMAL"
                                            HelmetAcousticProfile.FULL_FACE_QUIET -> "FULL-FACE"
                                            HelmetAcousticProfile.MODULAR_URBAN -> "MODULAR"
                                            HelmetAcousticProfile.OPEN_FACE_CRUISER -> "OPEN-WIND"
                                        },
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) AccentCyan else TextPrimary,
                                        maxLines = 1
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "${profile.opusBitrateKbps}k",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 8.sp,
                                        color = TextMuted
                                    )
                                }
                            }
                        }
                    }

                    // Dynamic Speed Boost Master Toggle Switch
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onEvent(IntercomUiEvent.ToggleSpeedGain(!uiState.isSpeedGainEnabled)) },
                        color = DarkSurface,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, if (uiState.isSpeedGainEnabled) AccentCyan.copy(alpha = 0.5f) else BorderSubtle)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = "DYNAMIC SPEED BOOST",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (uiState.isSpeedGainEnabled) TextPrimary else TextMuted
                                )
                                Text(
                                    text = if (uiState.isSpeedGainEnabled) "Auto-boosts volume (+0 to +6 dB) with riding velocity" else "Disabled • Fixed flat audio output",
                                    fontSize = 9.sp,
                                    color = TextMuted
                                )
                            }

                            Surface(
                                color = if (uiState.isSpeedGainEnabled) AccentCyan else DarkBackground,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, if (uiState.isSpeedGainEnabled) AccentCyan else BorderSubtle)
                            ) {
                                Text(
                                    text = if (uiState.isSpeedGainEnabled) "AUTO" else "OFF",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Black,
                                    color = if (uiState.isSpeedGainEnabled) DarkBackground else TextMuted,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 4. Audio Loopback Self-Test Button
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onEvent(IntercomUiEvent.ToggleLoopbackClicked) },
                color = if (uiState.isLoopbackActive) AccentGreen.copy(alpha = 0.15f) else DarkBackground,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (uiState.isLoopbackActive) AccentGreen else BorderSubtle)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (uiState.isLoopbackActive) AccentGreen else TextMuted)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "LOOPBACK SELF-TEST",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary
                            )
                            Text(
                                text = if (uiState.isLoopbackActive) "Echoing mic to headset in real-time" else "Tap to verify audio pipeline & latency",
                                fontSize = 10.sp,
                                color = TextMuted
                            )
                        }
                    }

                    Text(
                        text = if (uiState.isLoopbackActive) "STOP" else "TEST",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Black,
                        color = if (uiState.isLoopbackActive) AccentGreen else TextPrimary
                    )
                }
            }

            // 4. DSP Status Indicators
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "AEC // NS // AGC : ACTIVE",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = AccentGreen
                )
                Text(
                    text = "OPUS 48kHz CVBR",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = TextMuted
                )
            }

            // 5. Network & Power Diagnostics Card
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp)),
                color = DarkBackground,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "NETWORK & POWER DIAGNOSTICS",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextSecondary
                        )

                        Text(
                            text = if (uiState.isLowLatencyPowerMode) "LOW LATENCY // PERFORMANCE" else "ECO POWER // 45s IDLE",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (uiState.isLowLatencyPowerMode) AccentGreen else AccentAmber
                        )
                    }

                    val remoteRiders = uiState.riders.filter { !it.isLocalUser }
                    if (remoteRiders.isEmpty()) {
                        Text(
                            text = "No active peers // Standing by for mesh traffic",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = TextMuted
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (rider in remoteRiders) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = rider.callsign.uppercase(),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = TextPrimary
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            text = "RTT ${rider.latencyMs}ms",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = AccentGreen
                                        )
                                        Text(
                                            text = "LOSS ${rider.packetLossPercent.toInt()}%",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (rider.packetLossPercent > 10f) AccentAmber else TextSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 6. Virtual Convoy Ride Simulator Card (Debug Harness Only)
            if (BuildConfig.DEBUG) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onEvent(IntercomUiEvent.ToggleVirtualSimulation) },
                    color = if (uiState.isSimulating) AccentAmber.copy(alpha = 0.15f) else DarkBackground,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (uiState.isSimulating) AccentAmber else BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(if (uiState.isSimulating) AccentAmber else TextMuted)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "VIRTUAL CONVOY SIMULATOR",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = TextPrimary
                                )
                                Text(
                                    text = if (uiState.isSimulating) "Simulating Apex Lead, Mid Relay & Sweeper" else "Test map, radar, relays & audio gain",
                                    fontSize = 10.sp,
                                    color = TextMuted
                                )
                            }
                        }

                        Text(
                            text = if (uiState.isSimulating) "STOP" else "SIMULATE",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Black,
                            color = if (uiState.isSimulating) AccentAmber else AccentCyan
                        )
                    }
                }
            }

            // Bottom clearance for floating bottom dock
            Spacer(modifier = Modifier.height(110.dp))
        }
}

@Composable
private fun OpenMeshContent(
    selectedChannel: Int,
    onSelectChannel: (Int) -> Unit
) {
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "OPEN MESH CHANNELS",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextMuted,
                            letterSpacing = 1.sp
                        )
                        Text(
                            text = if (selectedChannel < 10) "Channel 0$selectedChannel Active" else "Channel $selectedChannel Active",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Black,
                            color = TextPrimary
                        )
                    }

                    Surface(
                        color = DarkSurfaceElevated,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, BorderFocus)
                    ) {
                        Text(
                            text = "NO PAIRING REQ.",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = AccentGreen,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "SELECT FREQUENCY",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(10.dp))

                // Ergonomic 4x4 Grid - Zero horizontal scroll, glove-friendly touch targets
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (rowIndex in 0 until 4) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for (colIndex in 0 until 4) {
                                val ch = rowIndex * 4 + colIndex + 1
                                val isSelected = ch == selectedChannel
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(54.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onSelectChannel(ch) },
                                    color = if (isSelected) TextPrimary else DarkSurfaceElevated,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, if (isSelected) TextPrimary else BorderSubtle)
                                ) {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = if (ch < 10) "0$ch" else "$ch",
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Black,
                                            fontSize = 15.sp,
                                            color = if (isSelected) DarkBackground else TextPrimary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = DarkSurfaceElevated,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Text(
                    text = "All riders on Channel ${if (selectedChannel < 10) "0$selectedChannel" else "$selectedChannel"} talk and listen simultaneously via self-healing peer-to-peer mesh.",
                    fontSize = 12.sp,
                    color = TextSecondary,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
}

@Composable
private fun LeadPackContent(
    channel: Int,
    callsign: String,
    packToken: String?,
    riderCount: Int,
    onRegenerateToken: () -> Unit
) {
    val scrollState = rememberScrollState()
    val qrData = remember(channel, callsign, packToken) {
        if (packToken.isNullOrBlank()) null
        else RideQrData(
            channel = channel,
            callsign = callsign,
            packToken = packToken,
            protocolVersion = com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2.PROTOCOL_VERSION.toInt(),
            appVersion = BuildConfig.VERSION_NAME
        )
    }

    val qrBitmap = remember(qrData) {
        qrData?.let { RideQrManager.generateQrBitmap(it, sizePx = 720) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .verticalScroll(scrollState),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (packToken != null) AccentGreen else AccentAmber)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (packToken != null) "LEAD PACK READY • NEARBY P2P STAR" else "GENERATING PACK KEY...",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (packToken != null) AccentGreen else AccentAmber
                        )
                    }
                    Text(
                        text = "Scan QR on follower bikes, then tap START INTERCOM",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                }

                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onRegenerateToken() },
                    color = DarkSurfaceElevated,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Text(
                        text = "NEW KEY",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = AccentCyan,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            // Precision QR Frame - Immediate v2 matrix
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(12.dp)),
                color = Color(0xFFF1F5F9),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    if (qrBitmap != null) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "Pairing Matrix",
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(10.dp)
                        )
                    } else {
                        Text(
                            text = "INITIALIZING MATRIX",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = Color.Black
                        )
                    }
                }
            }

            // Live Telemetry Footer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(DarkSurfaceElevated, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (channel < 10) "CH 0$channel" else "CH $channel",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextMuted
                )
                Text(
                    text = "$riderCount ${if (riderCount == 1) "RIDER" else "RIDERS"} JOINED",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (riderCount > 0) AccentGreen else TextSecondary
                )
            }
        }
}

@Composable
private fun JoinPackContent(
    rideChannel: Int,
    meshState: MeshState,
    clientState: HotspotClientState,
    connectedSsid: String?,
    packToken: String?,
    joinedLeadCallsign: String?,
    groupingMode: GroupingMode,
    onScanQr: () -> Unit,
    onClearPair: () -> Unit,
    onDisconnect: () -> Unit
) {
    val scrollState = rememberScrollState()
    val hasNearbyPackPairing = groupingMode == GroupingMode.JOIN && !packToken.isNullOrBlank()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .verticalScroll(scrollState),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "JOIN PACK INTERCOM",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextMuted,
                    letterSpacing = 1.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Scan the Lead Rider's QR code to sync pack key & channel for automatic background reconnection.",
                    fontSize = 12.sp,
                    color = TextSecondary,
                    textAlign = TextAlign.Center
                )
            }

            when {
                hasNearbyPackPairing && clientState == HotspotClientState.IDLE -> {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp)),
                        color = DarkSurfaceElevated,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AccentGreen)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(DarkSurface),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.WifiTethering,
                                    contentDescription = null,
                                    tint = AccentGreen,
                                    modifier = Modifier.size(28.dp)
                                )
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "PAIRED WITH LEAD PACK",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = 0.5.sp,
                                    color = AccentGreen
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Lead: ${joinedLeadCallsign ?: "Pack Lead"} • CH ${if (rideChannel < 10) "0$rideChannel" else "$rideChannel"}\nTap START INTERCOM below to connect.",
                                    fontSize = 12.sp,
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onClearPair() },
                                    color = DarkSurface,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, BorderSubtle)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "CLEAR",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TextMuted
                                        )
                                    }
                                }

                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onScanQr() },
                                    color = DarkSurface,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, BorderFocus)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "SCAN ANOTHER",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TextPrimary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                clientState == HotspotClientState.CONNECTING || clientState == HotspotClientState.RECONNECTING -> {
                    // Connecting / Associating / Reconnecting Card
                    val isReconnecting = clientState == HotspotClientState.RECONNECTING
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp)),
                        color = DarkSurfaceElevated,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AccentAmber)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(44.dp),
                                color = AccentAmber,
                                strokeWidth = 3.dp
                            )
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = if (isReconnecting) "RECONNECTING TO LEAD PACK..." else "ASSOCIATING WITH LEAD PACK...",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = 0.5.sp,
                                    color = TextPrimary
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = if (isReconnecting) {
                                        "Searching for ${connectedSsid ?: "Lead Hotspot"}...\nWill automatically link without re-scanning as soon as leader is in range."
                                    } else {
                                        "Connecting to ${connectedSsid ?: "Lead Hotspot"}...\nNegotiating Wi-Fi handshake and directed subnet routing."
                                    },
                                    fontSize = 12.sp,
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
                clientState == HotspotClientState.CONNECTED -> {
                    // Connected Status Card
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp)),
                        color = DarkSurfaceElevated,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AccentGreen)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(DarkSurface),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.WifiTethering,
                                    contentDescription = null,
                                    tint = AccentGreen,
                                    modifier = Modifier.size(28.dp)
                                )
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "CONNECTED TO LEAD PACK",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = 0.5.sp,
                                    color = AccentGreen
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Active Wi-Fi: ${connectedSsid ?: "Lead Hotspot"}\nPress START INTERCOM below to engage mesh audio.",
                                    fontSize = 12.sp,
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onDisconnect() },
                                    color = DarkSurface,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, BorderSubtle)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "DISCONNECT",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TextMuted
                                        )
                                    }
                                }

                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onScanQr() },
                                    color = DarkSurface,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, BorderFocus)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "SCAN ANOTHER",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TextPrimary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                clientState == HotspotClientState.FAILED -> {
                    // Failed Status Card
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp)),
                        color = DarkSurfaceElevated,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AccentAmber)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(DarkSurface),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = AccentAmber,
                                    modifier = Modifier.size(28.dp)
                                )
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "CONNECTION TIMED OUT",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = 0.5.sp,
                                    color = TextPrimary
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Could not associate with ${connectedSsid ?: "Lead Hotspot"}. Verify Leader hotspot is running.",
                                    fontSize = 12.sp,
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center
                                )
                            }

                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onScanQr() },
                                color = AccentAmber,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "RETRY SCAN",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.Black
                                    )
                                }
                            }
                        }
                    }
                }
                else -> {
                    // Big Technical Scanner Trigger
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(96.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onScanQr() },
                        color = DarkSurfaceElevated,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, BorderFocus)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(DarkSurface),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.QrCodeScanner,
                                        contentDescription = null,
                                        tint = TextPrimary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(14.dp))
                                Column {
                                    Text(
                                        text = "SCAN LEAD QR",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Black,
                                        letterSpacing = 0.5.sp,
                                        color = TextPrimary
                                    )
                                    Text(
                                        text = "Zero-Permission Instant Scan",
                                        fontSize = 11.sp,
                                        color = TextMuted
                                    )
                                }
                            }

                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = null,
                                tint = TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }

            // Telemetry Footer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(DarkSurfaceElevated, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "LAST SYNCED",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = TextMuted
                    )
                    Text(
                        text = "CHANNEL ${if (rideChannel < 10) "0$rideChannel" else "$rideChannel"}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                }

                Text(
                    text = when (clientState) {
                        HotspotClientState.CONNECTING -> "ASSOCIATING..."
                        HotspotClientState.RECONNECTING -> "RECONNECTING..."
                        HotspotClientState.CONNECTED -> "WI-FI LINKED"
                        HotspotClientState.FAILED -> "LINK TIMEOUT"
                        HotspotClientState.IDLE -> when (meshState) {
                            MeshState.CONNECTED -> "CONNECTED"
                            MeshState.SEARCHING -> "SEARCHING..."
                            MeshState.DISCONNECTED -> "AWAITING SCAN"
                        }
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = when (clientState) {
                        HotspotClientState.CONNECTING, HotspotClientState.RECONNECTING -> AccentAmber
                        HotspotClientState.CONNECTED -> AccentGreen
                        HotspotClientState.FAILED -> AccentAmber
                        HotspotClientState.IDLE -> when (meshState) {
                            MeshState.CONNECTED -> AccentGreen
                            MeshState.SEARCHING -> AccentAmber
                            MeshState.DISCONNECTED -> TextMuted
                        }
                    }
                )
            }
        }
}

@Composable
private fun PrecisionActionButton(
    text: String,
    subtext: String,
    isOnline: Boolean = false,
    isLoading: Boolean = false,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val scale by animateFloatAsState(
        targetValue = if (isPressed && !isLoading) 0.97f else 1.0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "btnScale"
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(62.dp)
            .scale(scale)
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = !isLoading,
                onClick = onClick
            ),
        color = if (isPressed && !isLoading) ActionOffWhitePressed else ActionOffWhite,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TextPrimary.copy(alpha = 0.28f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isOnline && !isLoading) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(AccentGreen)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = if (isLoading) "CONNECTING..." else text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.sp,
                        color = DarkBackground
                    )
                }
                Text(
                    text = if (isLoading) "ESTABLISHING AUDIO & MESH UPLINK" else subtext,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = ActionOffWhiteSubtext
                )
            }

            Surface(
                modifier = Modifier.size(36.dp),
                shape = CircleShape,
                color = DarkSurfaceElevated
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = ActionOffWhite,
                            strokeWidth = 2.5.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = ActionOffWhite,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}
