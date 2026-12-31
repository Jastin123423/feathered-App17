package com.unera.social.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.unera.social.data.audio.CallAudioEngine
import com.unera.social.data.calls.CallQualityMode
import com.unera.social.service.IncomingRingtonePlayer
import com.unera.social.ui.theme.InterFontFamily
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

enum class CallMode {
    VOICE,
    VIDEO;

    companion object {
        fun fromString(value: String): CallMode =
            if (value.equals("video", ignoreCase = true)) VIDEO else VOICE
    }
}

enum class CallPhase {
    OUTGOING,
    INCOMING,
    CONNECTING,
    ACTIVE,
    ENDED;

    companion object {
        fun fromString(value: String): CallPhase = when (value.lowercase()) {
            "incoming" -> INCOMING
            "connecting" -> CONNECTING
            "active" -> ACTIVE
            "ended" -> ENDED
            "calling", "outgoing" -> OUTGOING
            else -> OUTGOING
        }
    }
}

/**
 * CallScreen - Production WebRTC Voice & Video Call UI
 *
 * - Real `SurfaceViewRenderer` rendering for both remote and local camera tracks
 * - Picture-in-picture overlay with proper `setZOrderMediaOverlay(true)` and tap-to-swap
 * - Front camera mirroring on local preview
 * - Live connection status pill (Direct HD / Direct / Relay / Reconnecting…)
 * - Quality mode selector chip & overlay sheet (Auto, Data Saver, Balanced, High)
 * - Audio-priority video paused banner during extreme congestion
 * - Accessible 56dp round controls with clean visual states
 */
@Composable
fun CallScreen(
    open: Boolean,
    mode: CallMode,
    phase: CallPhase,
    peerName: String,
    peerAvatar: String? = null,
    localVideoTrack: VideoTrack? = null,
    remoteVideoTrack: VideoTrack? = null,
    eglBaseContext: EglBase.Context? = null,
    localStreamUrl: String? = null,
    remoteStreamUrl: String? = null,
    micOn: Boolean = true,
    camOn: Boolean = true,
    speakerOn: Boolean? = null,
    isFrontCamera: Boolean = true,
    connectionBadge: String = "Connecting…",
    isRelayConnection: Boolean = false,
    isVideoPausedForAudio: Boolean = false,
    reconnectingMessage: String? = null,
    qualityMode: CallQualityMode = CallQualityMode.AUTO,
    onSelectQualityMode: ((CallQualityMode) -> Unit)? = null,
    onAccept: (() -> Unit)? = null,
    onDecline: (() -> Unit)? = null,
    onHangup: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleCam: () -> Unit = {},
    onToggleSpeaker: () -> Unit = {},
    onFlipCamera: (() -> Unit)? = null,
    topLabel: String = "End-to-end encrypted",
    subtitle: String? = null,
    swapped: Boolean = false,
    onSwap: (() -> Unit)? = null
) {
    if (!open) return

    BackHandler {
        if (phase == CallPhase.INCOMING && onDecline != null) {
            onDecline()
        } else {
            onHangup()
        }
    }

    val context = LocalContext.current
    val showVideo = mode == CallMode.VIDEO
    val isIncoming = phase == CallPhase.INCOMING
    val isActive = phase == CallPhase.ACTIVE
    val canSwap = showVideo

    var internalMicOn by remember(open) { mutableStateOf(micOn) }
    var internalCamOn by remember(open, mode) { mutableStateOf(camOn) }
    var internalFrontCam by remember(open, mode) { mutableStateOf(isFrontCamera) }
    var internalSwapped by remember(open, mode) { mutableStateOf(swapped) }
    var internalSpeakerOn by remember(open, mode) { mutableStateOf(speakerOn ?: showVideo) }
    var showQualitySheet by remember { mutableStateOf(false) }

    LaunchedEffect(micOn) { internalMicOn = micOn }
    LaunchedEffect(camOn) { internalCamOn = camOn }
    LaunchedEffect(isFrontCamera) { internalFrontCam = isFrontCamera }
    LaunchedEffect(swapped) { internalSwapped = swapped }
    LaunchedEffect(speakerOn) {
        if (speakerOn != null) internalSpeakerOn = speakerOn
    }

    LaunchedEffect(open, phase, peerName, mode) {
        if (open && phase == CallPhase.INCOMING) {
            IncomingRingtonePlayer.start(context, "$peerName:${mode.name}")
        } else {
            IncomingRingtonePlayer.stop()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            IncomingRingtonePlayer.stop()
        }
    }

    val effectiveRemoteTrack = if (showVideo && isActive) remoteVideoTrack else null
    val effectiveLocalTrack = if (showVideo && internalCamOn) localVideoTrack else null

    val fullTrack = if (internalSwapped) effectiveLocalTrack else effectiveRemoteTrack
    val smallTrack = if (internalSwapped) effectiveRemoteTrack else effectiveLocalTrack
    val fullIsLocal = internalSwapped
    val smallIsLocal = !internalSwapped

    val showFullVideo = showVideo && fullTrack != null
    val showSmallVideo = showVideo && (smallTrack != null || (smallIsLocal && internalCamOn))

    val sub = subtitle ?: when (phase) {
        CallPhase.INCOMING -> "Incoming call…"
        CallPhase.OUTGOING -> "Calling…"
        CallPhase.CONNECTING -> "Connecting…"
        CallPhase.ACTIVE -> ""
        CallPhase.ENDED -> "Call ended"
    }

    Dialog(
        onDismissRequest = {
            if (isIncoming && onDecline != null) onDecline() else onHangup()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0F14))
                .testTag("call_screen")
        ) {
            // Gradient base backdrop
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color(0xFF111827),
                                Color(0xFF1F2937),
                                Color(0xFF050505)
                            )
                        )
                    )
            )

            // Blurred backdrop avatar
            if (!peerAvatar.isNullOrBlank()) {
                AsyncImage(
                    model = peerAvatar,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            alpha = if (showFullVideo) 0.1f else 0.25f
                            scaleX = 1.25f
                            scaleY = 1.25f
                        }
                )
            }

            // Dark scrim for legibility
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (showFullVideo) 0.25f else 0.45f))
            )

            // Full-screen WebRTC Video Renderer
            if (showFullVideo && eglBaseContext != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(enabled = canSwap) {
                            internalSwapped = !internalSwapped
                            onSwap?.invoke()
                        }
                ) {
                    WebRtcVideoRenderer(
                        videoTrack = fullTrack,
                        eglBaseContext = eglBaseContext,
                        mirror = fullIsLocal && internalFrontCam,
                        isOverlay = false,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            // Subtle top & bottom gradient vignettes when video is active
            if (showFullVideo) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)
                            )
                        )
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))
                            )
                        )
                )
            }

            // Top Header: Encryption label, Connection badge, and Quality selector
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(top = 12.dp, start = 16.dp, end = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Quality Mode selector chip (available for active/outgoing/connecting calls)
                    if (!isIncoming && onSelectQualityMode != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color.Black.copy(alpha = 0.45f))
                                .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(18.dp))
                                .clickable { showQualitySheet = true }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("call_quality_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = "Call quality",
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = qualityMode.shortLabel,
                                color = Color.White,
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.width(64.dp))
                    }

                    // Encryption + path status badge
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.Black.copy(alpha = 0.45f))
                            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                            .testTag("call_top_label")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = "Encrypted",
                            tint = when {
                                reconnectingMessage != null -> Color(0xFFFBBF24)
                                isVideoPausedForAudio -> Color(0xFFF97316)
                                isActive && !isRelayConnection -> Color(0xFF4ADE80)
                                isActive && isRelayConnection -> Color(0xFF38BDF8)
                                else -> Color.White.copy(alpha = 0.75f)
                            },
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = if (isActive || reconnectingMessage != null) {
                                connectionBadge
                            } else {
                                topLabel
                            },
                            color = Color.White.copy(alpha = 0.92f),
                            fontSize = 11.sp,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.width(64.dp))
                }

                // Compact peer header during full-screen active video
                if (showFullVideo) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = peerName,
                        color = Color.White,
                        fontSize = 20.sp,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("call_peer_name")
                    )
                    if (sub.isNotBlank()) {
                        Text(
                            text = sub,
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 13.sp,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.testTag("call_subtitle")
                        )
                    }
                }
            }

            // Center Info Section (when not rendering full-screen live video)
            if (!showFullVideo) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(top = 84.dp, start = 20.dp, end = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (isIncoming) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .padding(bottom = 16.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color.White.copy(alpha = 0.14f))
                                .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(20.dp))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                                .testTag("call_incoming_badge")
                        ) {
                            Icon(
                                imageVector = if (showVideo) Icons.Default.Videocam else Icons.Default.Call,
                                contentDescription = null,
                                tint = Color(0xFF4ADE80),
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = if (showVideo) "Incoming Video Call" else "Incoming Voice Call",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    AvatarCircle(
                        src = peerAvatar,
                        name = peerName
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    Text(
                        text = peerName,
                        color = Color.White,
                        fontSize = 32.sp,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        lineHeight = 36.sp,
                        modifier = Modifier.testTag("call_peer_name")
                    )

                    if (sub.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = sub,
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 18.sp,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.testTag("call_subtitle")
                        )
                    }

                    if (showVideo && isActive && isVideoPausedForAudio) {
                        Spacer(modifier = Modifier.height(14.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0xFFF97316).copy(alpha = 0.2f))
                                .border(1.dp, Color(0xFFF97316).copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                                .testTag("call_audio_priority_banner")
                        ) {
                            Icon(
                                imageVector = Icons.Default.SignalCellularAlt,
                                contentDescription = null,
                                tint = Color(0xFFFDBA74),
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Video paused to protect voice quality",
                                color = Color(0xFFFFEDD5),
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }

            // Small Floating Picture-In-Picture Video Preview
            if (showSmallVideo) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(top = 68.dp, end = 16.dp)
                        .width(106.dp)
                        .height(156.dp)
                        .shadow(24.dp, RoundedCornerShape(16.dp))
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
                        .clickable(enabled = canSwap) {
                            internalSwapped = !internalSwapped
                            onSwap?.invoke()
                        }
                        .testTag("call_small_video_preview")
                ) {
                    if (smallTrack != null && eglBaseContext != null) {
                        WebRtcVideoRenderer(
                            videoTrack = smallTrack,
                            eglBaseContext = eglBaseContext,
                            mirror = smallIsLocal && internalFrontCam,
                            isOverlay = true,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        VideoPlaceholderBackdrop(
                            isLocal = smallIsLocal,
                            isFrontCamera = internalFrontCam,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }

            // Audio-priority banner overlay when full video is still visible
            if (showFullVideo && isVideoPausedForAudio) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 114.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0F172A).copy(alpha = 0.85f))
                        .border(1.dp, Color(0xFFF97316).copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("call_audio_priority_banner")
                ) {
                    Icon(
                        imageVector = Icons.Default.SignalCellularAlt,
                        contentDescription = null,
                        tint = Color(0xFFFDBA74),
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Weak signal • Audio priority active",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Bottom In-Call Controls Section
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 36.dp, start = 20.dp, end = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (isIncoming) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 360.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CallIconBtn(
                            icon = Icons.Default.CallEnd,
                            onClick = { (onDecline ?: onHangup).invoke() },
                            danger = true,
                            label = "Decline",
                            testTag = "call_decline_btn"
                        )

                        CallIconBtn(
                            icon = Icons.Default.Call,
                            onClick = { onAccept?.invoke() },
                            isSuccess = true,
                            label = "Accept",
                            testTag = "call_accept_btn"
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 430.dp),
                        horizontalArrangement = Arrangement.spacedBy(
                            if (showVideo) 14.dp else 20.dp,
                            Alignment.CenterHorizontally
                        ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (showVideo) {
                            CallIconBtn(
                                icon = if (internalCamOn) Icons.Default.Videocam else Icons.Default.VideocamOff,
                                onClick = {
                                    internalCamOn = !internalCamOn
                                    onToggleCam()
                                },
                                muted = !internalCamOn,
                                label = "Camera",
                                testTag = "call_cam_btn"
                            )

                            CallIconBtn(
                                icon = Icons.Default.Cameraswitch,
                                onClick = {
                                    internalFrontCam = !internalFrontCam
                                    onFlipCamera?.invoke()
                                },
                                label = "Flip camera",
                                testTag = "call_flip_cam_btn"
                            )
                        }

                        CallIconBtn(
                            icon = if (internalSpeakerOn) Icons.Default.VolumeUp else Icons.Default.VolumeOff,
                            onClick = {
                                internalSpeakerOn = !internalSpeakerOn
                                CallAudioEngine.setSpeakerphoneOn(internalSpeakerOn)
                                onToggleSpeaker()
                            },
                            muted = !internalSpeakerOn,
                            label = "Speaker",
                            testTag = "call_speaker_btn"
                        )

                        CallIconBtn(
                            icon = if (internalMicOn) Icons.Default.Mic else Icons.Default.MicOff,
                            onClick = {
                                internalMicOn = !internalMicOn
                                CallAudioEngine.setMicrophoneMuted(!internalMicOn)
                                onToggleMic()
                            },
                            muted = !internalMicOn,
                            label = "Mic",
                            testTag = "call_mic_btn"
                        )

                        CallIconBtn(
                            icon = Icons.Default.CallEnd,
                            onClick = onHangup,
                            danger = true,
                            label = "End call",
                            testTag = "call_hangup_btn"
                        )
                    }
                }
            }

            // Quality Mode Selection Overlay
            AnimatedVisibility(
                visible = showQualitySheet && onSelectQualityMode != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable { showQualitySheet = false },
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Surface(
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        color = Color(0xFF111827),
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 520.dp)
                            .clickable(enabled = false) {}
                            .navigationBarsPadding()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Call quality & data usage",
                                color = Color.White,
                                fontSize = 17.sp,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Saves mobile data automatically and switches smoothly between Wi-Fi and cellular.",
                                color = Color.White.copy(alpha = 0.65f),
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            CallQualityMode.entries.forEach { option ->
                                val selected = option == qualityMode
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(
                                            if (selected) Color(0xFF1877F2).copy(alpha = 0.22f)
                                            else Color.White.copy(alpha = 0.06f)
                                        )
                                        .border(
                                            width = 1.dp,
                                            color = if (selected) Color(0xFF1877F2) else Color.White.copy(alpha = 0.08f),
                                            shape = RoundedCornerShape(14.dp)
                                        )
                                        .clickable {
                                            onSelectQualityMode?.invoke(option)
                                            showQualitySheet = false
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp)
                                        .testTag("call_quality_option_${option.id}"),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = option.label,
                                            color = Color.White,
                                            fontSize = 15.sp,
                                            fontFamily = InterFontFamily,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = option.description,
                                            color = Color.White.copy(alpha = 0.68f),
                                            fontSize = 12.sp,
                                            fontFamily = InterFontFamily
                                        )
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = "Selected",
                                            tint = Color(0xFF38BDF8),
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Hardware-accelerated WebRTC video view wrapping `org.webrtc.SurfaceViewRenderer`.
 */
@Composable
private fun WebRtcVideoRenderer(
    videoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context,
    mirror: Boolean,
    isOverlay: Boolean,
    modifier: Modifier = Modifier
) {
    var rendererRef by remember { mutableStateOf<SurfaceViewRenderer?>(null) }

    DisposableEffect(videoTrack, rendererRef) {
        val r = rendererRef
        if (videoTrack != null && r != null) {
            try { videoTrack.addSink(r) } catch (_: Exception) {}
        }
        onDispose {
            if (videoTrack != null && r != null) {
                try { videoTrack.removeSink(r) } catch (_: Exception) {}
            }
        }
    }

    AndroidView(
        factory = { ctx ->
            SurfaceViewRenderer(ctx).apply {
                init(eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setEnableHardwareScaler(true)
                setMirror(mirror)
                setZOrderMediaOverlay(isOverlay)
                rendererRef = this
            }
        },
        update = { view ->
            view.setMirror(mirror)
            rendererRef = view
        },
        onRelease = { view ->
            try { videoTrack?.removeSink(view) } catch (_: Exception) {}
            try { view.release() } catch (_: Exception) {}
        },
        modifier = modifier
    )
}

@Composable
private fun AvatarCircle(
    src: String?,
    name: String
) {
    val initials = remember(name) {
        val parts = (name.ifBlank { "U" }).trim().split("\\s+".toRegex()).take(2)
        parts.mapNotNull { it.firstOrNull()?.uppercase() }.joinToString("").take(2).ifBlank { "U" }
    }

    if (!src.isNullOrBlank()) {
        AsyncImage(
            model = src,
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(104.dp)
                .shadow(16.dp, CircleShape)
                .clip(CircleShape)
                .border(1.5.dp, Color.White.copy(alpha = 0.25f), CircleShape)
        )
    } else {
        Box(
            modifier = Modifier
                .size(104.dp)
                .shadow(16.dp, CircleShape)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.15f))
                .border(1.5.dp, Color.White.copy(alpha = 0.25f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = initials,
                color = Color.White,
                fontSize = 30.sp,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun CallIconBtn(
    icon: ImageVector,
    onClick: () -> Unit,
    danger: Boolean = false,
    isSuccess: Boolean = false,
    muted: Boolean = false,
    label: String? = null,
    testTag: String = "call_btn"
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.94f else 1.0f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "BtnScale"
    )

    val containerColor = when {
        danger -> Color(0xFFFF3B30)
        isSuccess -> Color(0xFF34C759)
        muted -> Color.White.copy(alpha = 0.22f)
        else -> Color.Black.copy(alpha = 0.48f)
    }

    Box(
        modifier = Modifier
            .size(56.dp)
            .scale(scale)
            .shadow(12.dp, CircleShape)
            .clip(CircleShape)
            .background(containerColor)
            .border(1.dp, Color.White.copy(alpha = if (danger || isSuccess) 0.25f else 0.18f), CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(23.dp)
        )
    }
}

@Composable
private fun VideoPlaceholderBackdrop(
    isLocal: Boolean,
    isFrontCamera: Boolean = true,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.background(
            Brush.linearGradient(
                colors = if (isLocal) {
                    listOf(Color(0xFF0F172A), Color(0xFF1E293B), Color(0xFF0A101D))
                } else {
                    listOf(Color(0xFF1E293B), Color(0xFF111827), Color(0xFF050B18))
                }
            )
        ),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1877F2).copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isLocal) Icons.Default.Person else Icons.Default.Videocam,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(20.dp)
                )
            }
            if (isLocal) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (isFrontCamera) "Front" else "Rear",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 11.sp,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
