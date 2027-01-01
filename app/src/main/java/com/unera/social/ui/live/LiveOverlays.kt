package com.unera.social.ui.live

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.CardGiftcard
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.unera.social.data.live.LiveBannerNotice
import com.unera.social.data.live.LiveComment
import com.unera.social.data.live.LiveFloatingHeart
import com.unera.social.data.live.LiveReactionType
import com.unera.social.data.live.LiveRole
import com.unera.social.data.live.LiveStreamSession
import com.unera.social.data.live.LiveStreamStatus
import com.unera.social.ui.components.VerifiedBadge
import com.unera.social.ui.theme.InterFontFamily
import kotlin.math.PI
import kotlin.math.sin

private val LiveRed = Color(0xFFFE2C55)
private val LiveGlassDark = Color(0x66000000)
private val LiveGlassBorder = Color(0x2EFFFFFF)

@Composable
fun LiveTopOverlay(
    session: LiveStreamSession?,
    status: LiveStreamStatus,
    formattedViewerCount: String,
    formattedDuration: String,
    isFollowLoading: Boolean,
    onFollowClick: () -> Unit,
    onCloseClick: () -> Unit,
    onViewerCountClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val isLiveActive = status == LiveStreamStatus.LIVE
    val isBroadcaster = session?.role == LiveRole.BROADCASTER
    val showLivePulse = isLiveActive
    val pulseTransition = rememberInfiniteTransition(label = "live_badge_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.45f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "live_dot_alpha"
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Compact broadcaster pill (TikTok LIVE style)
            Row(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(RoundedCornerShape(50))
                    .background(LiveGlassDark)
                    .border(0.5.dp, LiveGlassBorder, RoundedCornerShape(50))
                    .padding(start = 4.dp, end = if (isBroadcaster) 12.dp else 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF2B2B30))
                        .border(1.5.dp, if (isLiveActive) LiveRed else Color.White.copy(alpha = 0.5f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (!session?.broadcasterAvatar.isNullOrBlank()) {
                        AsyncImage(
                            model = session?.broadcasterAvatar,
                            contentDescription = session?.broadcasterName ?: "Broadcaster",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text(
                            text = (session?.broadcasterName?.firstOrNull() ?: 'L').uppercase(),
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Column(
                    modifier = Modifier.widthIn(max = 150.dp),
                    verticalArrangement = Arrangement.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = session?.broadcasterName?.ifBlank { "Creator" } ?: "Connecting…",
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (session?.broadcasterVerified == true) {
                            VerifiedBadge(size = 13.dp)
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = when (status) {
                                LiveStreamStatus.LIVE -> if (isBroadcaster) "Live · $formattedDuration" else "Streaming now"
                                LiveStreamStatus.CONNECTING -> "Connecting…"
                                LiveStreamStatus.RECONNECTING -> "Reconnecting…"
                                LiveStreamStatus.BACKEND_UNAVAILABLE -> "Preview only"
                                LiveStreamStatus.ENDED -> "Ended"
                                LiveStreamStatus.ERROR -> "Unavailable"
                                else -> "Preparing…"
                            },
                            color = Color.White.copy(alpha = 0.8f),
                            fontFamily = InterFontFamily,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (!isBroadcaster && session != null && session.broadcasterId > 0L) {
                    Spacer(modifier = Modifier.width(6.dp))
                    val isFollowing = session.isFollowingBroadcaster
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (isFollowing) Color.White.copy(alpha = 0.2f) else LiveRed
                            )
                            .clickable(enabled = !isFollowLoading, onClick = onFollowClick)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("live_follow_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        AnimatedContent(
                            targetState = isFollowing,
                            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                            label = "follow_state_label"
                        ) { following ->
                            Text(
                                text = if (following) "Following" else "Follow",
                                color = Color.White,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // LIVE badge + Viewer count
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (isLiveActive) LiveRed else Color(0x99333338))
                        .padding(horizontal = 7.dp, vertical = 4.dp)
                        .testTag("live_status_badge"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .graphicsLayer {
                                alpha = if (showLivePulse) pulseAlpha else 0.9f
                            }
                            .clip(CircleShape)
                            .background(Color.White)
                    )
                    Text(
                        text = when (status) {
                            LiveStreamStatus.LIVE -> "LIVE"
                            LiveStreamStatus.BACKEND_UNAVAILABLE -> "PREVIEW"
                            LiveStreamStatus.ENDED -> "ENDED"
                            else -> "LIVE"
                        },
                        color = Color.White,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        letterSpacing = 0.6.sp
                    )
                }

                // Real-time viewer count chip (always exact backend count; tappable for host/mods)
                Box(
                    modifier = if (onViewerCountClick != null) {
                        Modifier
                            .minimumInteractiveComponentSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onViewerCountClick
                            )
                    } else {
                        Modifier
                    },
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(LiveGlassDark)
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                            .testTag("live_viewer_count"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Visibility,
                            contentDescription = "Viewers",
                            tint = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                        AnimatedContent(
                            targetState = formattedViewerCount,
                            transitionSpec = {
                                (fadeIn(tween(200)) + slideInVertically { it / 2 }) togetherWith
                                    (fadeOut(tween(150)) + slideOutVertically { -it / 2 })
                            },
                            label = "viewer_count_anim"
                        ) { countText ->
                            Text(
                                text = countText,
                                color = Color.White,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }

            IconButton(
                onClick = onCloseClick,
                modifier = Modifier
                    .background(LiveGlassDark, CircleShape)
                    .testTag("live_close_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = if (isBroadcaster) "End live stream" else "Leave live stream",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        // Optional stream title
        if (!session?.title.isNullOrBlank()) {
            Text(
                text = session?.title.orEmpty(),
                color = Color.White.copy(alpha = 0.94f),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x40000000))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
fun LiveBannerOverlay(
    banner: LiveBannerNotice?,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = banner != null,
        enter = fadeIn(tween(220)) + slideInVertically(tween(260)) { -it / 2 },
        exit = fadeOut(tween(220)) + slideOutVertically(tween(220)) { -it / 2 },
        modifier = modifier
    ) {
        if (banner != null) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(
                        Brush.horizontalGradient(
                            if (banner.isGift) {
                                listOf(Color(0xCCFF6D00), Color(0xCCFE2C55))
                            } else {
                                listOf(Color(0xB3000000), Color(0x991877F2))
                            }
                        )
                    )
                    .border(0.5.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!banner.avatarUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = banner.avatarUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                    )
                }
                Column {
                    Text(
                        text = banner.title,
                        color = Color.White,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (banner.subtitle.isNotBlank()) {
                        Text(
                            text = banner.subtitle,
                            color = Color.White.copy(alpha = 0.85f),
                            fontFamily = InterFontFamily,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun LiveFloatingCommentsOverlay(
    comments: List<LiveComment>,
    onTapComments: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth(0.76f)
            .heightIn(max = 220.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onTapComments
            )
            .semantics { contentDescription = "Live comments. Tap to open full chat." }
            .testTag("live_floating_comments"),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom)
    ) {
        comments.forEach { comment ->
            key(comment.id) {
                FloatingCommentRow(comment = comment)
            }
        }
    }
}

@Composable
private fun FloatingCommentRow(comment: LiveComment) {
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(comment.id) {
        entrance.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing)
        )
    }

    Row(
        modifier = Modifier
            .graphicsLayer {
                alpha = entrance.value
                translationY = (1f - entrance.value) * 20f
            }
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x52000000))
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 1.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(Color(0xFF3A3B3C)),
            contentAlignment = Alignment.Center
        ) {
            if (!comment.avatarUrl.isNullOrBlank()) {
                AsyncImage(
                    model = comment.avatarUrl,
                    contentDescription = comment.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    text = (comment.displayName.firstOrNull() ?: 'V').uppercase(),
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = comment.displayName,
                    color = when (comment.role) {
                        LiveRole.BROADCASTER -> Color(0xFFFFD166)
                        LiveRole.MODERATOR -> Color(0xFF64DFDF)
                        LiveRole.VIEWER -> Color.White.copy(alpha = 0.88f)
                    },
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (comment.isVerified) {
                    VerifiedBadge(size = 11.dp)
                }
                if (comment.role == LiveRole.BROADCASTER || comment.role == LiveRole.MODERATOR) {
                    Text(
                        text = if (comment.role == LiveRole.BROADCASTER) "HOST" else "MOD",
                        color = Color.Black,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 8.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(
                                if (comment.role == LiveRole.BROADCASTER) Color(0xFFFFD166) else Color(0xFF64DFDF)
                            )
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
            Text(
                text = comment.text,
                color = Color.White,
                fontFamily = InterFontFamily,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Isolated rising reaction particle layer.
 * Uses `graphicsLayer` transforms so heart storms never trigger parent layout/video recomposition.
 */
@Composable
fun LiveFloatingReactionsLayer(
    hearts: List<LiveFloatingHeart>,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier) {
        val maxHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val maxWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)

        hearts.forEach { heart ->
            key(heart.id) {
                RisingReactionParticle(
                    heart = heart,
                    containerWidthPx = maxWidthPx,
                    containerHeightPx = maxHeightPx
                )
            }
        }
    }
}

@Composable
private fun RisingReactionParticle(
    heart: LiveFloatingHeart,
    containerWidthPx: Float,
    containerHeightPx: Float
) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(heart.id) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = heart.durationMs.toInt(), easing = LinearEasing)
        )
    }

    val t = progress.value
    val baseStartX = containerWidthPx * (0.55f + heart.startOffsetFraction * 0.45f)
    val sway = sin(t * 2f * PI.toFloat()) * 26f * heart.horizontalDriftFraction
    val yOffset = (1f - t) * (containerHeightPx - 36f)
    val scale = when {
        t < 0.14f -> (t / 0.14f) * heart.sizeScale * 1.15f
        t < 0.25f -> heart.sizeScale * (1.15f - (t - 0.14f) * 1.36f)
        else -> heart.sizeScale * (1f - (t - 0.25f) * 0.25f)
    }.coerceAtLeast(0.01f)
    val alpha = when {
        t < 0.1f -> t / 0.1f
        t > 0.72f -> ((1f - t) / 0.28f).coerceIn(0f, 1f)
        else -> 1f
    }

    Text(
        text = heart.type.emoji,
        fontSize = 28.sp,
        modifier = Modifier.graphicsLayer {
            translationX = (baseStartX + sway).coerceIn(0f, containerWidthPx)
            translationY = yOffset
            scaleX = scale
            scaleY = scale
            this.alpha = alpha
        }
    )
}

@Composable
fun LiveReactionPickerBar(
    visible: Boolean,
    onSelectReaction: (LiveReactionType) -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(150)) + slideInVertically(tween(180)) { it / 2 },
        exit = fadeOut(tween(120)) + slideOutVertically(tween(150)) { it / 2 },
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xCC18191C))
                .border(0.5.dp, LiveGlassBorder, RoundedCornerShape(50))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LiveReactionType.entries.forEach { reaction ->
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable { onSelectReaction(reaction) }
                        .testTag("live_reaction_${reaction.wireKey}"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = reaction.emoji, fontSize = 22.sp)
                }
            }
        }
    }
}

@Composable
fun LiveBroadcasterControlsRail(
    micEnabled: Boolean,
    cameraEnabled: Boolean,
    totalReactionsText: String,
    onFlipCamera: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    onOpenModeration: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        RailControlIcon(
            icon = Icons.Rounded.Cameraswitch,
            label = "Flip",
            contentDescription = "Switch front and back camera",
            active = true,
            testTag = "live_flip_camera_btn",
            onClick = onFlipCamera
        )
        RailControlIcon(
            icon = if (micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
            label = if (micEnabled) "Mic" else "Muted",
            contentDescription = if (micEnabled) "Mute microphone" else "Unmute microphone",
            active = micEnabled,
            testTag = "live_mic_toggle_btn",
            onClick = onToggleMic
        )
        RailControlIcon(
            icon = if (cameraEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
            label = if (cameraEnabled) "Cam" else "Off",
            contentDescription = if (cameraEnabled) "Turn camera off" else "Turn camera on",
            active = cameraEnabled,
            testTag = "live_camera_toggle_btn",
            onClick = onToggleCamera
        )
        RailControlIcon(
            icon = Icons.Rounded.Group,
            label = "Mod",
            contentDescription = "Open viewer moderation",
            active = true,
            testTag = "live_moderation_btn",
            onClick = onOpenModeration
        )
        if (totalReactionsText.isNotBlank() && totalReactionsText != "0") {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Rounded.Favorite,
                    contentDescription = "Total reactions",
                    tint = LiveRed,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = totalReactionsText,
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun RailControlIcon(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    active: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(
            onClick = onClick,
            modifier = Modifier
                .background(if (active) LiveGlassDark else LiveRed.copy(alpha = 0.85f), CircleShape)
                .border(0.5.dp, LiveGlassBorder, CircleShape)
                .testTag(testTag)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = Color.White,
                modifier = Modifier.size(21.dp)
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.9f),
            fontFamily = InterFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
fun LiveBottomToolbar(
    commentDraft: String,
    onCommentDraftChange: (String) -> Unit,
    onSendComment: () -> Unit,
    isSending: Boolean,
    isBroadcaster: Boolean,
    showReactionPicker: Boolean,
    onToggleReactionPicker: () -> Unit,
    onQuickHeartTap: () -> Unit,
    onShareClick: () -> Unit,
    onGiftClick: () -> Unit,
    onOptionsClick: () -> Unit,
    walletEnabled: Boolean,
    shareConfirmationVisible: Boolean,
    onOpenChatSheet: () -> Unit = {},
    onEndBroadcastClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AnimatedVisibility(
            visible = shareConfirmationVisible,
            enter = fadeIn(tween(180)) + slideInVertically { it / 2 },
            exit = fadeOut(tween(180)) + slideOutVertically { it / 2 }
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xCC1E8E3E))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "Share sheet opened",
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Wide comment input pill matching web layout: inline Send when typing, Chat sheet icon when empty
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .background(LiveGlassDark)
                    .border(0.5.dp, LiveGlassBorder, RoundedCornerShape(50))
                    .padding(start = 14.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (commentDraft.isEmpty()) {
                        Text(
                            text = "Add comment…",
                            color = Color.White.copy(alpha = 0.65f),
                            fontFamily = InterFontFamily,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = commentDraft,
                        onValueChange = onCommentDraftChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontSize = 14.sp
                        ),
                        cursorBrush = SolidColor(Color.White),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSendComment() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_comment_input")
                    )
                }

                if (commentDraft.isNotBlank()) {
                    IconButton(
                        onClick = onSendComment,
                        enabled = !isSending,
                        modifier = Modifier.testTag("live_send_comment_btn")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = "Send comment",
                            tint = LiveRed,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else {
                    IconButton(
                        onClick = onOpenChatSheet,
                        modifier = Modifier.testTag("live_open_chat_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ChatBubbleOutline,
                            contentDescription = "Open full live chat",
                            tint = Color.White.copy(alpha = 0.8f),
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }

            // Gift button (viewers only — mirrors web LiveStreamModal)
            if (!isBroadcaster) {
                IconButton(
                    onClick = onGiftClick,
                    modifier = Modifier
                        .background(LiveGlassDark, CircleShape)
                        .border(0.5.dp, LiveGlassBorder, CircleShape)
                        .alpha(if (walletEnabled) 1f else 0.78f)
                        .testTag("live_gift_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CardGiftcard,
                        contentDescription = "Open gifts",
                        tint = if (walletEnabled) Color(0xFFFFD166) else Color(0xFFFFD166).copy(alpha = 0.85f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Share button
            IconButton(
                onClick = onShareClick,
                modifier = Modifier
                    .background(LiveGlassDark, CircleShape)
                    .border(0.5.dp, LiveGlassBorder, CircleShape)
                    .testTag("live_share_btn")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = "Share live stream",
                    tint = Color.White,
                    modifier = Modifier.size(19.dp)
                )
            }

            // Compact heart burst + reaction picker chevron toggle directly above (zero touch-target overlap)
            Box(contentAlignment = Alignment.Center) {
                IconButton(
                    onClick = onQuickHeartTap,
                    modifier = Modifier
                        .background(LiveRed.copy(alpha = 0.92f), CircleShape)
                        .testTag("live_heart_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = "Send heart reaction",
                        tint = Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .offset(y = (-48).dp)
                        .size(48.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onToggleReactionPicker
                        )
                        .testTag("live_reaction_picker_toggle"),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(
                        modifier = Modifier
                            .padding(bottom = 2.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(if (showReactionPicker) Color.White else Color(0xCC18191C))
                            .border(0.75.dp, LiveGlassBorder, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowUp,
                            contentDescription = "More reactions",
                            tint = if (showReactionPicker) Color.Black else Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            // Broadcaster End button (matches web)
            if (isBroadcaster && onEndBroadcastClick != null) {
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(50))
                        .background(LiveRed)
                        .clickable(onClick = onEndBroadcastClick)
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("live_end_toolbar_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "End",
                        color = Color.White,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
