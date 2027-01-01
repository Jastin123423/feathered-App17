package com.unera.social.ui.live

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.unera.social.data.live.LiveModAction
import com.unera.social.data.live.LiveReactionType
import com.unera.social.data.live.LiveRole
import com.unera.social.data.live.LiveSessionCoordinator
import com.unera.social.data.live.LiveStreamSession
import com.unera.social.data.live.LiveStreamStatus
import com.unera.social.data.live.LiveUiState
import com.unera.social.model.User
import com.unera.social.ui.theme.InterFontFamily
import androidx.compose.ui.zIndex
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicReference

private val LiveScreenBg = Color(0xFF0A0A0D)
private val LiveRedPrimary = Color(0xFFFE2C55)

/**
 * Full-screen immersive vertical 9:16 Live Streaming experience connected to:
 * - `GET/POST /api/live/streams` (active streams, replays, start broadcast)
 * - `GET/PATCH/POST/DELETE /api/live/:id` (details, heartbeat/title edit, end+save_recording, delete)
 * - `GET /api/live/:id/sync` (unified comments, deletions, reactions, viewers, WebRTC signals)
 * - `POST/DELETE /api/live/:id/comment`, `POST /api/live/:id/react`, `POST /api/live/:id/signal`, `POST /api/live/:id/moderate`
 */
@Composable
fun LiveStreamOverlayHost(
    coordinator: LiveSessionCoordinator,
    currentUser: User,
    authToken: String?,
    modifier: Modifier = Modifier
) {
    val uiState by coordinator.uiState.collectAsState()
    if (!uiState.isOpen) return

    val context = LocalContext.current
    val localVideoTrack by coordinator.localVideoTrack.collectAsState()
    val remoteVideoTrack by coordinator.remoteVideoTrack.collectAsState()
    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val camGranted = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (camGranted) {
            coordinator.startCameraPreviewIfPermitted(uiState.isFrontCamera)
        }
    }

    LaunchedEffect(uiState.showSetupSheet) {
        if (uiState.showSetupSheet) {
            val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                .filter { perm ->
                    ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
                }
            if (missing.isEmpty()) {
                coordinator.startCameraPreviewIfPermitted(frontCamera = true)
            } else {
                permissionsLauncher.launch(missing.toTypedArray())
            }
        }
    }

    Dialog(
        onDismissRequest = {
            if (uiState.showSetupSheet) {
                coordinator.dismissSetupAndClose()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BoxWithConstraints(
            modifier = modifier
                .fillMaxSize()
                .background(LiveScreenBg),
            contentAlignment = Alignment.Center
        ) {
            val isWide = maxWidth > 620.dp
            val stageModifier = if (isWide) {
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(9f / 16f, matchHeightConstraintsFirst = true)
                    .clip(RoundedCornerShape(20.dp))
            } else {
                Modifier.fillMaxSize()
            }

            if (uiState.showSetupSheet) {
                LiveBroadcastSetupContent(
                    currentUserId = currentUser.id,
                    localVideoTrack = localVideoTrack,
                    eglBaseContext = coordinator.eglBaseContext,
                    micEnabled = uiState.micEnabled,
                    cameraEnabled = uiState.cameraEnabled,
                    isFrontCamera = uiState.isFrontCamera,
                    errorMessage = uiState.errorMessage,
                    activeStreams = uiState.activeStreams,
                    savedReplays = uiState.savedReplays,
                    onToggleMic = { coordinator.toggleMic() },
                    onToggleCamera = { coordinator.toggleCamera() },
                    onFlipCamera = { coordinator.flipCamera() },
                    onGoLive = { title -> coordinator.goLive(title, currentUser, authToken) },
                    onJoinStream = { streamId -> coordinator.joinStream(streamId, currentUser, authToken) },
                    onDeleteReplay = { streamId -> coordinator.deleteSavedStream(streamId) },
                    onClose = { coordinator.dismissSetupAndClose() },
                    onRequestPermissions = {
                        permissionsLauncher.launch(
                            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                        )
                    },
                    modifier = stageModifier
                )
            } else {
                LiveActiveStageContent(
                    currentUserId = currentUser.id,
                    uiState = uiState,
                    localVideoTrack = localVideoTrack,
                    remoteVideoTrack = remoteVideoTrack,
                    eglBaseContext = coordinator.eglBaseContext,
                    formattedViewerCount = coordinator.formatViewerCount(uiState.session?.viewerCount ?: 0),
                    formattedDuration = coordinator.formatDuration(uiState.elapsedSeconds),
                    totalReactionsText = coordinator.formatViewerCount(
                        uiState.reactionCounts.values.sum().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    ),
                    onFollowClick = { coordinator.toggleFollowBroadcaster() },
                    onSendComment = { text -> coordinator.sendComment(text) },
                    onReaction = { type -> coordinator.triggerReaction(type) },
                    onShare = { coordinator.shareCurrentStream(context) },
                    onToggleMic = { coordinator.toggleMic() },
                    onToggleCamera = { coordinator.toggleCamera() },
                    onFlipCamera = { coordinator.flipCamera() },
                    onDeleteComment = { id -> coordinator.deleteComment(id) },
                    onModerateViewer = { uid, action -> coordinator.moderateViewer(uid, action) },
                    onUpdateTitle = { newTitle -> coordinator.updateStreamTitle(newTitle) },
                    onSetChatSheet = { coordinator.setShowChatSheet(it) },
                    onSetGiftSheet = { coordinator.setShowGiftSheet(it) },
                    onSetModerationSheet = { coordinator.setShowModerationSheet(it) },
                    onSetTitleDialog = { coordinator.setShowTitleEditDialog(it) },
                    onDismissError = { coordinator.dismissError() },
                    onFirstFrameRendered = { coordinator.onFirstFrameRendered() },
                    onEndOrLeave = { saveRecording -> coordinator.endOrLeaveLive(saveRecording) },
                    modifier = stageModifier
                )
            }
        }
    }
}

@Composable
private fun LiveBroadcastSetupContent(
    currentUserId: Long,
    localVideoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context?,
    micEnabled: Boolean,
    cameraEnabled: Boolean,
    isFrontCamera: Boolean,
    errorMessage: String?,
    activeStreams: List<LiveStreamSession>,
    savedReplays: List<LiveStreamSession>,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    onFlipCamera: () -> Unit,
    onGoLive: (String) -> Unit,
    onJoinStream: (String) -> Unit,
    onDeleteReplay: (String) -> Unit,
    onClose: () -> Unit,
    onRequestPermissions: () -> Unit,
    modifier: Modifier = Modifier
) {
    var titleDraft by remember { mutableStateOf("") }

    BackHandler { onClose() }

    Box(modifier = modifier.background(LiveScreenBg)) {
        LiveCameraSurface(
            videoTrack = if (cameraEnabled) localVideoTrack else null,
            eglBaseContext = eglBaseContext,
            mirror = isFrontCamera,
            modifier = Modifier.fillMaxSize()
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent)))
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(340.dp)
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD000000))))
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .background(Color(0x66000000), CircleShape)
                    .testTag("live_setup_close_btn")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Cancel live setup",
                    tint = Color.White
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(
                    onClick = onFlipCamera,
                    modifier = Modifier
                        .background(Color(0x66000000), CircleShape)
                        .testTag("live_setup_flip_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Cameraswitch,
                        contentDescription = "Flip camera",
                        tint = Color.White
                    )
                }
                IconButton(
                    onClick = onToggleMic,
                    modifier = Modifier
                        .background(
                            if (micEnabled) Color(0x66000000) else LiveRedPrimary.copy(alpha = 0.85f),
                            CircleShape
                        )
                        .testTag("live_setup_mic_btn")
                ) {
                    Icon(
                        imageVector = if (micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                        contentDescription = "Toggle microphone",
                        tint = Color.White
                    )
                }
                IconButton(
                    onClick = onToggleCamera,
                    modifier = Modifier
                        .background(
                            if (cameraEnabled) Color(0x66000000) else LiveRedPrimary.copy(alpha = 0.85f),
                            CircleShape
                        )
                        .testTag("live_setup_camera_btn")
                ) {
                    Icon(
                        imageVector = if (cameraEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                        contentDescription = "Toggle camera",
                        tint = Color.White
                    )
                }
            }
        }

        if (!errorMessage.isNullOrBlank()) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 28.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xCC18191C))
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = errorMessage,
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                if (errorMessage.contains("permission", ignoreCase = true)) {
                    Button(
                        onClick = onRequestPermissions,
                        colors = ButtonDefaults.buttonColors(containerColor = LiveRedPrimary),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text("Grant Camera & Mic")
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val discoveryItems = remember(activeStreams, savedReplays) {
                (activeStreams + savedReplays).distinctBy { it.id }
            }
            if (discoveryItems.isNotEmpty()) {
                Text(
                    text = if (activeStreams.isNotEmpty()) "Live Now & Replays" else "Saved Replays",
                    color = Color.White.copy(alpha = 0.85f),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 20.dp)
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(discoveryItems, key = { it.id }) { stream ->
                        DiscoveryStreamCard(
                            stream = stream,
                            isOwner = stream.broadcasterId == currentUserId && currentUserId > 0L,
                            onOpen = { onJoinStream(stream.id) },
                            onDeleteReplay = { onDeleteReplay(stream.id) }
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0x66000000))
                        .border(0.5.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    if (titleDraft.isEmpty()) {
                        Text(
                            text = "Add a title for your live stream…",
                            color = Color.White.copy(alpha = 0.65f),
                            fontFamily = InterFontFamily,
                            fontSize = 15.sp
                        )
                    }
                    BasicTextField(
                        value = titleDraft,
                        onValueChange = { if (it.length <= 100) titleDraft = it },
                        textStyle = TextStyle(
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        cursorBrush = SolidColor(Color.White),
                        maxLines = 2,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_setup_title_input")
                    )
                }

                Button(
                    onClick = { onGoLive(titleDraft) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LiveRedPrimary,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("live_go_live_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RadioButtonChecked,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Go Live",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoveryStreamCard(
    stream: LiveStreamSession,
    isOwner: Boolean,
    onOpen: () -> Unit,
    onDeleteReplay: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x9918191C))
            .border(
                0.5.dp,
                if (stream.isReplay) Color.White.copy(alpha = 0.18f) else LiveRedPrimary.copy(alpha = 0.65f),
                RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onOpen)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("live_discovery_${stream.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(Color(0xFF2B2B30)),
            contentAlignment = Alignment.Center
        ) {
            if (!stream.broadcasterAvatar.isNullOrBlank()) {
                AsyncImage(
                    model = stream.broadcasterAvatar,
                    contentDescription = stream.broadcasterName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Column(modifier = Modifier.padding(end = 2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = if (stream.isReplay) "REPLAY" else "LIVE",
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (stream.isReplay) Color(0xFF4B5563) else LiveRedPrimary)
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
                if (!stream.isReplay) {
                    Icon(
                        imageVector = Icons.Rounded.Visibility,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.75f),
                        modifier = Modifier.size(11.dp)
                    )
                    Text(
                        text = stream.viewerCount.toString(),
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 10.sp
                    )
                }
            }
            Text(
                text = stream.title.ifBlank { stream.broadcasterName },
                color = Color.White,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (isOwner && stream.isReplay) {
            IconButton(
                onClick = onDeleteReplay,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Delete replay",
                    tint = Color(0xFFFF6B6B),
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun LiveActiveStageContent(
    currentUserId: Long,
    uiState: LiveUiState,
    localVideoTrack: VideoTrack?,
    remoteVideoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context?,
    formattedViewerCount: String,
    formattedDuration: String,
    totalReactionsText: String,
    onFollowClick: () -> Unit,
    onSendComment: (String) -> Unit,
    onReaction: (LiveReactionType) -> Unit,
    onShare: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    onFlipCamera: () -> Unit,
    onDeleteComment: (String) -> Unit,
    onModerateViewer: (Long, LiveModAction) -> Unit,
    onUpdateTitle: (String) -> Unit,
    onSetChatSheet: (Boolean) -> Unit,
    onSetGiftSheet: (Boolean) -> Unit,
    onSetModerationSheet: (Boolean) -> Unit,
    onSetTitleDialog: (Boolean) -> Unit,
    onDismissError: () -> Unit,
    onFirstFrameRendered: () -> Unit,
    onEndOrLeave: (saveRecording: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val session = uiState.session
    val isBroadcaster = session?.role == LiveRole.BROADCASTER
    val canModerate = session?.role == LiveRole.BROADCASTER || session?.role == LiveRole.MODERATOR

    var commentDraft by remember { mutableStateOf("") }
    var showReactionPicker by remember { mutableStateOf(false) }
    var showEndConfirmDialog by remember { mutableStateOf(false) }
    var saveRecordingChecked by remember { mutableStateOf(true) }
    var lastStageTapMs by remember { mutableStateOf(0L) }

    BackHandler {
        when {
            uiState.showChatSheet -> onSetChatSheet(false)
            uiState.showGiftSheet -> onSetGiftSheet(false)
            uiState.showModerationSheet -> onSetModerationSheet(false)
            uiState.showTitleEditDialog -> onSetTitleDialog(false)
            isBroadcaster && session?.isReplay == false -> showEndConfirmDialog = true
            else -> onEndOrLeave(true)
        }
    }

    Box(
        modifier = modifier
            .background(LiveScreenBg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                if (showReactionPicker) {
                    showReactionPicker = false
                }
                val now = System.currentTimeMillis()
                if (now - lastStageTapMs in 1L..299L) {
                    onReaction(LiveReactionType.LOVE)
                    lastStageTapMs = 0L
                } else {
                    lastStageTapMs = now
                }
            }
    ) {
        // 1. Video layer: Broadcaster camera | Viewer live WebRTC track | Replay ExoPlayer
        when {
            isBroadcaster && session?.isReplay == false -> {
                LiveCameraSurface(
                    videoTrack = if (uiState.cameraEnabled) localVideoTrack else null,
                    eglBaseContext = eglBaseContext,
                    mirror = uiState.isFrontCamera,
                    onFirstFrameRendered = onFirstFrameRendered,
                    modifier = Modifier.fillMaxSize().zIndex(0f)
                )
            }
            remoteVideoTrack != null && eglBaseContext != null && session?.isReplay == false -> {
                LiveCameraSurface(
                    videoTrack = remoteVideoTrack,
                    eglBaseContext = eglBaseContext,
                    mirror = false,
                    onFirstFrameRendered = onFirstFrameRendered,
                    modifier = Modifier.fillMaxSize().zIndex(0f)
                )
            }
            else -> {
                val hostLabel = session?.broadcasterName?.ifBlank { "broadcaster" } ?: "broadcaster"
                LiveViewerPlayerSurface(
                    playbackUrl = session?.playbackUrl,
                    waitingMessage = when {
                        uiState.status == LiveStreamStatus.ENDED -> "This live stream has ended."
                        uiState.kickedOrBlockedMessage != null -> uiState.kickedOrBlockedMessage
                        else -> "Connecting to $hostLabel…"
                    },
                    broadcasterName = session?.broadcasterName,
                    broadcasterAvatar = session?.broadcasterAvatar,
                    showAvatar = uiState.status != LiveStreamStatus.ENDED && uiState.kickedOrBlockedMessage == null,
                    modifier = Modifier.fillMaxSize().zIndex(0f)
                )
            }
        }

        // 2. Gradient scrims
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
                .align(Alignment.TopCenter)
                .zIndex(1f)
                .background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent)))
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp)
                .align(Alignment.BottomCenter)
                .zIndex(1f)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9000000))))
        )

        // 3. Connecting loader indicator — hidden immediately once first video frame renders
        val showConnectingOverlay = session?.isReplay == false &&
            uiState.kickedOrBlockedMessage == null &&
            (
                uiState.status == LiveStreamStatus.CONNECTING ||
                    (!isBroadcaster && remoteVideoTrack != null && !uiState.hasFirstVideoFrame)
                )
        if (showConnectingOverlay) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .zIndex(2f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (!isBroadcaster && remoteVideoTrack != null) {
                            "Loading live video…"
                        } else {
                            "Connecting to live stream…"
                        },
                        color = Color.White,
                        fontFamily = InterFontFamily,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        // 4. Top overlay + notices + banner
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .zIndex(3f)
                .statusBarsPadding()
        ) {
            LiveTopOverlay(
                session = session,
                status = uiState.status,
                formattedViewerCount = formattedViewerCount,
                formattedDuration = formattedDuration,
                isFollowLoading = uiState.isFollowRequestInFlight,
                onFollowClick = onFollowClick,
                onCloseClick = {
                    if (isBroadcaster && session?.isReplay == false) {
                        showEndConfirmDialog = true
                    } else {
                        onEndOrLeave(true)
                    }
                },
                onViewerCountClick = if (canModerate && session?.isReplay == false) {
                    { onSetModerationSheet(true) }
                } else {
                    null
                }
            )

            // Host quick title edit trigger
            if (isBroadcaster && session?.isReplay == false) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color(0x55000000))
                        .clickable { onSetTitleDialog(true) }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("live_edit_title_btn"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Edit stream title",
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = "Edit title",
                        color = Color.White.copy(alpha = 0.9f),
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp
                    )
                }
            }

            AnimatedVisibility(
                visible = !uiState.backendNotice.isNullOrBlank(),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xB8202227))
                        .border(0.5.dp, Color(0x55FFD166), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                        .testTag("live_backend_notice"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = Color(0xFFFFD166),
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = uiState.backendNotice.orEmpty(),
                        color = Color.White.copy(alpha = 0.92f),
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }

            AnimatedVisibility(
                visible = !uiState.errorMessage.isNullOrBlank(),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xCC9B1C1C))
                        .clickable { onDismissError() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = uiState.errorMessage.orEmpty(),
                        color = Color.White,
                        fontFamily = InterFontFamily,
                        fontSize = 12.sp
                    )
                }
            }

            LiveBannerOverlay(
                banner = uiState.activeBanner,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }

        // 5. Right-side broadcaster vertical control rail (must draw above video & scrims)
        if (isBroadcaster && session?.isReplay == false) {
            LiveBroadcasterControlsRail(
                micEnabled = uiState.micEnabled,
                cameraEnabled = uiState.cameraEnabled,
                totalReactionsText = totalReactionsText,
                onFlipCamera = onFlipCamera,
                onToggleMic = onToggleMic,
                onToggleCamera = onToggleCamera,
                onOpenModeration = { onSetModerationSheet(true) },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .zIndex(3f)
                    .padding(end = 10.dp, top = 40.dp)
            )
        }

        // 6. Floating animated hearts layer (must draw above video & scrims)
        LiveFloatingReactionsLayer(
            hearts = uiState.floatingHearts,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .zIndex(2f)
                .width(120.dp)
                .height(320.dp)
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = 76.dp)
        )

        // 7. Bottom section
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .zIndex(3f)
                .navigationBarsPadding()
                .imePadding()
        ) {
            LiveFloatingCommentsOverlay(
                comments = uiState.overlayComments,
                onTapComments = { onSetChatSheet(true) },
                modifier = Modifier.padding(start = 12.dp, bottom = 6.dp)
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 12.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                LiveReactionPickerBar(
                    visible = showReactionPicker,
                    onSelectReaction = { type -> onReaction(type) }
                )
            }

            LiveBottomToolbar(
                commentDraft = commentDraft,
                onCommentDraftChange = { commentDraft = it },
                onSendComment = {
                    val toSend = commentDraft.trim()
                    if (toSend.isNotEmpty()) {
                        onSendComment(toSend)
                        commentDraft = ""
                    }
                },
                isSending = uiState.isSendingComment,
                isBroadcaster = isBroadcaster,
                showReactionPicker = showReactionPicker,
                onToggleReactionPicker = { showReactionPicker = !showReactionPicker },
                onQuickHeartTap = { onReaction(LiveReactionType.LOVE) },
                onShareClick = onShare,
                onGiftClick = { onSetGiftSheet(true) },
                onOptionsClick = {
                    if (canModerate) onSetModerationSheet(true) else onSetChatSheet(true)
                },
                walletEnabled = session?.walletEnabled == true,
                shareConfirmationVisible = uiState.shareConfirmationVisible,
                onOpenChatSheet = { onSetChatSheet(true) },
                onEndBroadcastClick = if (isBroadcaster && session?.isReplay == false) {
                    { showEndConfirmDialog = true }
                } else {
                    null
                }
            )
        }
    }

    if (uiState.showChatSheet) {
        LiveChatBottomSheet(
            comments = uiState.comments,
            commentDraft = commentDraft,
            isSending = uiState.isSendingComment,
            canModerate = canModerate,
            currentUserId = currentUserId,
            onCommentDraftChange = { commentDraft = it },
            onSendComment = {
                val toSend = commentDraft.trim()
                if (toSend.isNotEmpty()) {
                    onSendComment(toSend)
                    commentDraft = ""
                }
            },
            onDeleteComment = onDeleteComment,
            onBlockUser = { uid -> onModerateViewer(uid, LiveModAction.BLOCK) },
            onDismiss = { onSetChatSheet(false) },
            hostId = session?.broadcasterId ?: 0L,
            isHost = isBroadcaster,
            onModerateUser = onModerateViewer
        )
    }

    if (uiState.showGiftSheet) {
        LiveGiftBottomSheet(
            walletEnabled = session?.walletEnabled == true,
            disabledReason = session?.walletDisabledReason
                ?: "Virtual gifts and wallets are not enabled on this server yet.",
            onDismiss = { onSetGiftSheet(false) }
        )
    }

    if (uiState.showModerationSheet) {
        LiveModerationBottomSheet(
            viewers = uiState.viewers,
            viewerCount = session?.viewerCount ?: 0,
            isHost = isBroadcaster,
            onModerateViewer = onModerateViewer,
            onDismiss = { onSetModerationSheet(false) }
        )
    }

    if (uiState.showTitleEditDialog) {
        var editedTitle by remember(session?.title) { mutableStateOf(session?.title.orEmpty()) }
        AlertDialog(
            onDismissRequest = { onSetTitleDialog(false) },
            containerColor = Color(0xFF1E2025),
            titleContentColor = Color.White,
            title = {
                Text(
                    text = "Update live title",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                OutlinedTextField(
                    value = editedTitle,
                    onValueChange = { if (it.length <= 100) editedTitle = it },
                    singleLine = true,
                    placeholder = { Text("Enter stream title") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = LiveRedPrimary,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.3f)
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = { onUpdateTitle(editedTitle) },
                    colors = ButtonDefaults.buttonColors(containerColor = LiveRedPrimary),
                    shape = RoundedCornerShape(50)
                ) {
                    Text("Save", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { onSetTitleDialog(false) }) {
                    Text("Cancel", color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }

    if (uiState.kickedOrBlockedMessage != null) {
        AlertDialog(
            onDismissRequest = { onEndOrLeave(false) },
            containerColor = Color(0xFF1E2025),
            titleContentColor = Color.White,
            textContentColor = Color.White.copy(alpha = 0.85f),
            title = {
                Text(
                    text = "Removed from live",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(text = uiState.kickedOrBlockedMessage, fontFamily = InterFontFamily, fontSize = 14.sp)
            },
            confirmButton = {
                Button(
                    onClick = { onEndOrLeave(false) },
                    colors = ButtonDefaults.buttonColors(containerColor = LiveRedPrimary),
                    shape = RoundedCornerShape(50)
                ) {
                    Text("Close", color = Color.White)
                }
            }
        )
    }

    if (showEndConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showEndConfirmDialog = false },
            containerColor = Color(0xFF1E2025),
            titleContentColor = Color.White,
            textContentColor = Color.White.copy(alpha = 0.85f),
            title = {
                Text(
                    text = "End live broadcast?",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Your stream will stop for all viewers and clean up active signaling sessions.",
                        fontFamily = InterFontFamily,
                        fontSize = 14.sp
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { saveRecordingChecked = !saveRecordingChecked },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = saveRecordingChecked,
                            onCheckedChange = { saveRecordingChecked = it },
                            colors = CheckboxDefaults.colors(
                                checkedColor = LiveRedPrimary,
                                uncheckedColor = Color.White.copy(alpha = 0.6f)
                            )
                        )
                        Text(
                            text = "Save recording as replay",
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontSize = 13.sp
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showEndConfirmDialog = false
                        onEndOrLeave(saveRecordingChecked)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LiveRedPrimary),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.testTag("live_confirm_end_btn")
                ) {
                    Text("End Live", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showEndConfirmDialog = false }) {
                    Text("Keep going", color = Color.White.copy(alpha = 0.85f))
                }
            }
        )
    }
}

@Composable
private fun LiveCameraSurface(
    videoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context?,
    mirror: Boolean,
    onFirstFrameRendered: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (videoTrack == null || eglBaseContext == null) {
        Box(
            modifier = modifier.background(
                Brush.verticalGradient(listOf(Color(0xFF191B22), Color(0xFF0A0A0D)))
            ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.VideocamOff,
                contentDescription = "Camera off",
                tint = Color.White.copy(alpha = 0.35f),
                modifier = Modifier.size(48.dp)
            )
        }
        return
    }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val attachedTrackRef = remember { AtomicReference<VideoTrack?>(null) }
    val releasedRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val firstFrameCallback = remember { AtomicReference(onFirstFrameRendered) }
    firstFrameCallback.set(onFirstFrameRendered)

    val rendererEvents = remember(eglBaseContext) {
        object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                mainHandler.post { firstFrameCallback.get().invoke() }
            }

            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) = Unit
        }
    }

    fun attachTrackSafely(renderer: SurfaceViewRenderer, track: VideoTrack) {
        mainHandler.post {
            if (releasedRef.get()) return@post
            if (attachedTrackRef.get() === track) return@post
            attachedTrackRef.getAndSet(track)?.let { prev ->
                try { prev.removeSink(renderer) } catch (_: Exception) {}
            }
            try {
                track.setEnabled(true)
                track.addSink(renderer)
            } catch (_: Exception) {
                attachedTrackRef.compareAndSet(track, null)
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            releasedRef.set(false)
            SurfaceViewRenderer(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setZOrderMediaOverlay(false)
                init(eglBaseContext, rendererEvents)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setEnableHardwareScaler(true)
                setMirror(mirror)
                attachTrackSafely(this, videoTrack)
            }
        },
        update = { renderer ->
            renderer.setMirror(mirror)
            attachTrackSafely(renderer, videoTrack)
        },
        onRelease = { renderer ->
            releasedRef.set(true)
            // Remove sink strictly BEFORE releasing the renderer to avoid native frame crashes/stalls.
            val prevTrack = attachedTrackRef.getAndSet(null)
            if (prevTrack != null) {
                try { prevTrack.removeSink(renderer) } catch (_: Exception) {}
            }
            try { renderer.clearImage() } catch (_: Exception) {}
            try { renderer.release() } catch (_: Exception) {}
        }
    )
}

@Composable
private fun LiveViewerPlayerSurface(
    playbackUrl: String?,
    waitingMessage: String,
    broadcasterName: String? = null,
    broadcasterAvatar: String? = null,
    showAvatar: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    if (playbackUrl.isNullOrBlank()) {
        Box(
            modifier = modifier.background(
                Brush.verticalGradient(listOf(Color(0xFF1B1D24), Color(0xFF0A0A0D)))
            ),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.padding(horizontal = 28.dp)
            ) {
                if (showAvatar) {
                    Box(
                        modifier = Modifier
                            .size(84.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF2B2D35))
                            .border(2.dp, LiveRedPrimary.copy(alpha = 0.85f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (!broadcasterAvatar.isNullOrBlank()) {
                            AsyncImage(
                                model = broadcasterAvatar,
                                contentDescription = broadcasterName ?: "Broadcaster",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Text(
                                text = (broadcasterName?.firstOrNull() ?: 'L').uppercase(),
                                color = Color.White,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 30.sp
                            )
                        }
                    }
                }
                Text(
                    text = waitingMessage,
                    color = Color.White.copy(alpha = 0.78f),
                    fontFamily = InterFontFamily,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    val exoPlayer = remember(playbackUrl) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(playbackUrl))
            repeatMode = Player.REPEAT_MODE_OFF
            playWhenReady = true
            prepare()
        }
    }

    DisposableEffect(exoPlayer) {
        onDispose {
            exoPlayer.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PlayerView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                player = exoPlayer
            }
        },
        update = { view ->
            if (view.player !== exoPlayer) view.player = exoPlayer
        }
    )
}
