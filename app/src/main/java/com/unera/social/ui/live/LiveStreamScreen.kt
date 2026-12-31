package com.unera.social.ui.live

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import com.unera.social.data.live.LiveReactionType
import com.unera.social.data.live.LiveRole
import com.unera.social.data.live.LiveSessionCoordinator
import com.unera.social.data.live.LiveStreamStatus
import com.unera.social.data.live.LiveUiState
import com.unera.social.model.User
import com.unera.social.ui.theme.InterFontFamily
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

private val LiveScreenBg = Color(0xFF0A0A0D)
private val LiveRedPrimary = Color(0xFFFE2C55)

/**
 * Full-screen immersive vertical 9:16 Live Streaming experience (TikTok LIVE / Instagram Live style).
 *
 * - Keeps video surface composition isolated from high-frequency floating comments & heart particles.
 * - Adapts gracefully to phones and wide tablet/desktop windows using `BoxWithConstraints`.
 * - Uses real WebRTC `SurfaceViewRenderer` for broadcaster preview and Media3 `ExoPlayer` for viewer playback.
 * - Never fabricates viewer counts, comments, or wallet balances.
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
                    localVideoTrack = localVideoTrack,
                    eglBaseContext = coordinator.eglBaseContext,
                    micEnabled = uiState.micEnabled,
                    cameraEnabled = uiState.cameraEnabled,
                    isFrontCamera = uiState.isFrontCamera,
                    errorMessage = uiState.errorMessage,
                    onToggleMic = { coordinator.toggleMic() },
                    onToggleCamera = { coordinator.toggleCamera() },
                    onFlipCamera = { coordinator.flipCamera() },
                    onGoLive = { title -> coordinator.goLive(title, currentUser, authToken) },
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
                    uiState = uiState,
                    localVideoTrack = localVideoTrack,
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
                    onSetChatSheet = { coordinator.setShowChatSheet(it) },
                    onSetGiftSheet = { coordinator.setShowGiftSheet(it) },
                    onSetModerationSheet = { coordinator.setShowModerationSheet(it) },
                    onDismissError = { coordinator.dismissError() },
                    onEndOrLeave = { coordinator.endOrLeaveLive() },
                    modifier = stageModifier
                )
            }
        }
    }
}

@Composable
private fun LiveBroadcastSetupContent(
    localVideoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context?,
    micEnabled: Boolean,
    cameraEnabled: Boolean,
    isFrontCamera: Boolean,
    errorMessage: String?,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    onFlipCamera: () -> Unit,
    onGoLive: (String) -> Unit,
    onClose: () -> Unit,
    onRequestPermissions: () -> Unit,
    modifier: Modifier = Modifier
) {
    var titleDraft by remember { mutableStateOf("") }

    BackHandler { onClose() }

    Box(modifier = modifier.background(LiveScreenBg)) {
        // Real camera preview background
        LiveCameraSurface(
            videoTrack = if (cameraEnabled) localVideoTrack else null,
            eglBaseContext = eglBaseContext,
            mirror = isFrontCamera,
            modifier = Modifier.fillMaxSize()
        )

        // Top & bottom subtle gradient scrims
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
                .height(260.dp)
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
        )

        // Header bar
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

        // Camera permission / error prompt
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

        // Bottom Go Live controls
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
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

@Composable
private fun LiveActiveStageContent(
    uiState: LiveUiState,
    localVideoTrack: VideoTrack?,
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
    onModerateViewer: (Long, String) -> Unit,
    onSetChatSheet: (Boolean) -> Unit,
    onSetGiftSheet: (Boolean) -> Unit,
    onSetModerationSheet: (Boolean) -> Unit,
    onDismissError: () -> Unit,
    onEndOrLeave: () -> Unit,
    modifier: Modifier = Modifier
) {
    val session = uiState.session
    val isBroadcaster = session?.role == LiveRole.BROADCASTER
    val canModerate = session?.role == LiveRole.BROADCASTER || session?.role == LiveRole.MODERATOR

    var commentDraft by remember { mutableStateOf("") }
    var showReactionPicker by remember { mutableStateOf(false) }
    var showEndConfirmDialog by remember { mutableStateOf(false) }

    BackHandler {
        when {
            uiState.showChatSheet -> onSetChatSheet(false)
            uiState.showGiftSheet -> onSetGiftSheet(false)
            uiState.showModerationSheet -> onSetModerationSheet(false)
            isBroadcaster -> showEndConfirmDialog = true
            else -> onEndOrLeave()
        }
    }

    Box(
        modifier = modifier
            .background(LiveScreenBg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                if (showReactionPicker) showReactionPicker = false
            }
    ) {
        // 1. Video layer (isolated from overlay/comment recompositions)
        if (isBroadcaster || session == null) {
            LiveCameraSurface(
                videoTrack = if (uiState.cameraEnabled) localVideoTrack else null,
                eglBaseContext = eglBaseContext,
                mirror = uiState.isFrontCamera,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            LiveViewerPlayerSurface(
                playbackUrl = session.playbackUrl,
                modifier = Modifier.fillMaxSize()
            )
        }

        // 2. Subtle top & bottom gradient scrims for crisp readability
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
                .align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent)))
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp)
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9000000))))
        )

        // 3. Connecting loader indicator (when actively connecting)
        if (uiState.status == LiveStreamStatus.CONNECTING) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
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
                        text = "Connecting to live stream…",
                        color = Color.White,
                        fontFamily = InterFontFamily,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        // 4. Top overlay + honest backend/error notice + transient follower/gift banner
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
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
                    if (isBroadcaster) showEndConfirmDialog = true else onEndOrLeave()
                }
            )

            AnimatedVisibility(
                visible = !uiState.backendNotice.isNullOrBlank(),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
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

        // 5. Right-side broadcaster vertical control rail
        if (isBroadcaster) {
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
                    .padding(end = 10.dp, top = 40.dp)
            )
        }

        // 6. Floating animated hearts layer (isolated lower-right zone)
        LiveFloatingReactionsLayer(
            hearts = uiState.floatingHearts,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .width(120.dp)
                .height(320.dp)
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = 76.dp)
        )

        // 7. Bottom section: floating comments + reaction picker + translucent input toolbar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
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
                    onSelectReaction = { type ->
                        onReaction(type)
                    }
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
                    if (isBroadcaster) onSetModerationSheet(true) else onSetChatSheet(true)
                },
                walletEnabled = session?.walletEnabled == true,
                shareConfirmationVisible = uiState.shareConfirmationVisible
            )
        }
    }

    // Full chat modal sheet (does not interrupt video playback)
    if (uiState.showChatSheet) {
        LiveChatBottomSheet(
            comments = uiState.comments,
            commentDraft = commentDraft,
            isSending = uiState.isSendingComment,
            canModerate = canModerate,
            onCommentDraftChange = { commentDraft = it },
            onSendComment = {
                val toSend = commentDraft.trim()
                if (toSend.isNotEmpty()) {
                    onSendComment(toSend)
                    commentDraft = ""
                }
            },
            onDeleteComment = onDeleteComment,
            onBlockUser = { uid -> onModerateViewer(uid, "block") },
            onDismiss = { onSetChatSheet(false) }
        )
    }

    // Virtual gifting sheet (strictly disabled until server wallet exists)
    if (uiState.showGiftSheet) {
        LiveGiftBottomSheet(
            walletEnabled = session?.walletEnabled == true,
            disabledReason = session?.walletDisabledReason
                ?: "Virtual gifts and wallets are not enabled on this server yet.",
            onDismiss = { onSetGiftSheet(false) }
        )
    }

    // Broadcaster viewers / moderation sheet
    if (uiState.showModerationSheet) {
        LiveModerationBottomSheet(
            viewers = uiState.viewers,
            viewerCount = session?.viewerCount ?: 0,
            onRemoveViewer = { uid -> onModerateViewer(uid, "remove") },
            onBlockViewer = { uid -> onModerateViewer(uid, "block") },
            onDismiss = { onSetModerationSheet(false) }
        )
    }

    // Broadcaster end-broadcast confirmation dialog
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
                Text(
                    text = if (session?.r2RecordingEnabled == true) {
                        "Your stream will stop immediately and trigger the server recording workflow."
                    } else {
                        "Your live preview will close."
                    },
                    fontFamily = InterFontFamily,
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showEndConfirmDialog = false
                        onEndOrLeave()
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

    var activeRenderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }

    DisposableEffect(videoTrack, activeRenderer) {
        val renderer = activeRenderer
        if (renderer != null) {
            videoTrack.addSink(renderer)
        }
        onDispose {
            if (renderer != null) {
                try {
                    videoTrack.removeSink(renderer)
                } catch (_: Exception) {
                }
            }
        }
    }

    DisposableEffect(eglBaseContext) {
        onDispose {
            try {
                activeRenderer?.release()
            } catch (_: Exception) {
            }
            activeRenderer = null
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceViewRenderer(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                init(eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setEnableHardwareScaler(true)
                setMirror(mirror)
                activeRenderer = this
            }
        },
        update = { renderer ->
            renderer.setMirror(mirror)
        }
    )
}

@Composable
private fun LiveViewerPlayerSurface(
    playbackUrl: String?,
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
            Text(
                text = "Waiting for broadcaster video stream…",
                color = Color.White.copy(alpha = 0.7f),
                fontFamily = InterFontFamily,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp)
            )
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
