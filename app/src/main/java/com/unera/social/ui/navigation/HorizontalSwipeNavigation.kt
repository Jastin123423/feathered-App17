package com.unera.social.ui.navigation

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.unera.social.data.FeatheredMediaCache
import com.unera.social.model.Post
import com.unera.social.ui.theme.InterFontFamily
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Spatial 3-pane horizontal swipe navigation targets:
 *
 *   [ Videos (Left Pane) ]  <---  [ Main App (Center) ]  --->  [ Menu (Right Pane) ]
 *
 * - On Main App:
 *     Swipe Left-to-Right (deltaX > 0) -> pulls Videos in from left edge (OPEN_VIDEOS)
 *     Swipe Right-to-Left (deltaX < 0) -> pulls Menu in from right edge (OPEN_MENU)
 * - On Videos:
 *     Swipe Right-to-Left (deltaX < 0) -> slides Videos back to left edge (CLOSE_VIDEOS)
 * - On Menu:
 *     Swipe Left-to-Right (deltaX > 0) -> slides Menu back to right edge (CLOSE_MENU)
 */
enum class HorizontalSwipeTarget {
    NONE,
    OPEN_VIDEOS,
    OPEN_MENU,
    CLOSE_VIDEOS,
    CLOSE_MENU
}

/**
 * Pure, deterministic gesture decision policy for horizontal swipe navigation.
 */
object SwipeNavPolicy {
    const val COMMIT_DISTANCE_FRACTION = 0.27f
    const val HORIZONTAL_DIRECTIONAL_BIAS = 1.35f
    const val SLOP_MULTIPLIER = 1.15f
    const val FLING_VELOCITY_THRESHOLD_DP = 520f
    const val MIN_FLING_DISTANCE_DP = 24f

    fun resolveSwipeTarget(
        deltaX: Float,
        isOnVideos: Boolean,
        isMenuOpen: Boolean,
        canOpenVideos: Boolean,
        canOpenMenu: Boolean
    ): HorizontalSwipeTarget {
        if (deltaX == 0f) return HorizontalSwipeTarget.NONE
        if (isMenuOpen) {
            return if (deltaX > 0f) HorizontalSwipeTarget.CLOSE_MENU else HorizontalSwipeTarget.NONE
        }
        if (isOnVideos) {
            return if (deltaX < 0f) HorizontalSwipeTarget.CLOSE_VIDEOS else HorizontalSwipeTarget.NONE
        }
        return when {
            deltaX > 0f && canOpenVideos -> HorizontalSwipeTarget.OPEN_VIDEOS
            deltaX < 0f && canOpenMenu -> HorizontalSwipeTarget.OPEN_MENU
            else -> HorizontalSwipeTarget.NONE
        }
    }

    fun isHorizontalSwipeLocked(
        totalDx: Float,
        totalDy: Float,
        touchSlopPx: Float
    ): Boolean {
        val absX = abs(totalDx)
        val absY = abs(totalDy)
        return absX > touchSlopPx * SLOP_MULTIPLIER && absX > absY * HORIZONTAL_DIRECTIONAL_BIAS
    }

    fun isVerticalScrollLocked(
        totalDx: Float,
        totalDy: Float,
        touchSlopPx: Float
    ): Boolean {
        val absX = abs(totalDx)
        val absY = abs(totalDy)
        return absY > touchSlopPx && absY >= absX
    }

    fun shouldCommitSwipe(
        signedDragDistancePx: Float,
        signedVelocityPxPerSec: Float,
        containerWidthPx: Float,
        velocityThresholdPxPerSec: Float,
        minFlingDistancePx: Float,
        distanceFraction: Float = COMMIT_DISTANCE_FRACTION
    ): Boolean {
        if (containerWidthPx <= 0f || signedDragDistancePx <= 0f) return false

        // If the user explicitly flicks back against the target direction, cancel smoothly.
        if (signedVelocityPxPerSec <= -velocityThresholdPxPerSec * 0.85f) return false

        // Crisp velocity fling in target direction commits even for shorter drags.
        if (signedVelocityPxPerSec >= velocityThresholdPxPerSec && signedDragDistancePx >= minFlingDistancePx) {
            return true
        }

        // Standard positional threshold.
        return signedDragDistancePx >= containerWidthPx * distanceFraction
    }
}

/**
 * Full-screen interactive horizontal swipe navigation host wrapping the main app Scaffold.
 *
 * Key engineering guarantees:
 * - Two-phase pointer handling (Main -> Initial): child horizontal scrollables (Stories LazyRow,
 *   PYMK LazyRow, multi-photo HorizontalPager, video seek Slider) always receive first priority in
 *   Main pass. Once an unconsumed horizontal swipe is locked, parent consumes in Initial pass so
 *   vertical LazyColumn never jiggles and child tap handlers never misfire.
 * - Real-time 1:1 finger tracking driven entirely via GPU graphicsLayer (zero layout thrash).
 * - Strict 0 KB video guarantee: the live Video peek drawer renders only cached image poster
 *   artwork until the user commits the swipe and transitions seamlessly to ReelsScreen.
 */
@Composable
fun HorizontalSwipeNavHost(
    isOnVideos: Boolean,
    isMenuOpen: Boolean,
    isSwipeEnabled: Boolean,
    previewVideoPost: Post?,
    reducedMotion: Boolean,
    onOpenVideos: () -> Unit,
    onCloseVideos: () -> Unit,
    onOpenMenu: () -> Unit,
    onCloseMenu: () -> Unit,
    menuContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val view = LocalView.current

    val currentIsOnVideos by rememberUpdatedState(isOnVideos)
    val currentIsMenuOpen by rememberUpdatedState(isMenuOpen)
    val currentIsSwipeEnabled by rememberUpdatedState(isSwipeEnabled)
    val currentReducedMotion by rememberUpdatedState(reducedMotion)
    val currentOnOpenVideos by rememberUpdatedState(onOpenVideos)
    val currentOnCloseVideos by rememberUpdatedState(onCloseVideos)
    val currentOnOpenMenu by rememberUpdatedState(onOpenMenu)
    val currentOnCloseMenu by rememberUpdatedState(onCloseMenu)

    // 0f = menu hidden off-screen right, 1f = menu fully visible
    val menuProgress = remember { Animatable(if (isMenuOpen) 1f else 0f) }
    // 0f = idle, 1f = video open preview full OR video dismissed completely to left
    val videoSwipeProgress = remember { Animatable(0f) }
    // Post-commit smooth fade veil for zero-flicker handoff to ReelsScreen
    val videoHandoffVeilAlpha = remember { Animatable(0f) }

    var activeTarget by remember { mutableStateOf(HorizontalSwipeTarget.NONE) }
    var isDraggingMenu by remember { mutableStateOf(false) }

    // Synchronize programmatic menu open/close (TopBar/BottomNav Menu button, Close button, Back key)
    LaunchedEffect(isMenuOpen, isDraggingMenu, reducedMotion) {
        if (isDraggingMenu) return@LaunchedEffect
        val targetVal = if (isMenuOpen) 1f else 0f
        if (abs(menuProgress.value - targetVal) > 0.001f) {
            if (reducedMotion) {
                menuProgress.snapTo(targetVal)
            } else if (isMenuOpen) {
                menuProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )
            } else {
                menuProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 230, easing = FastOutSlowInEasing)
                )
            }
        }
    }

    // Fade out the seamless Video handoff veil as soon as Screen.REELS is mounted
    LaunchedEffect(isOnVideos) {
        if (isOnVideos && videoHandoffVeilAlpha.value > 0.01f) {
            delay(36L)
            if (currentReducedMotion) {
                videoHandoffVeilAlpha.snapTo(0f)
            } else {
                videoHandoffVeilAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing)
                )
            }
        } else if (!isOnVideos && activeTarget == HorizontalSwipeTarget.CLOSE_VIDEOS) {
            videoSwipeProgress.snapTo(0f)
            activeTarget = HorizontalSwipeTarget.NONE
        }
    }

    // Safety reset if a blocking modal/dialog opens while a swipe was active
    LaunchedEffect(isSwipeEnabled, isMenuOpen) {
        if (!isSwipeEnabled && !isMenuOpen && activeTarget != HorizontalSwipeTarget.NONE) {
            activeTarget = HorizontalSwipeTarget.NONE
            isDraggingMenu = false
            videoSwipeProgress.snapTo(0f)
            menuProgress.snapTo(0f)
        }
    }

    val velocityThresholdPx = with(density) { SwipeNavPolicy.FLING_VELOCITY_THRESHOLD_DP.dp.toPx() }
    val minFlingDistancePx = with(density) { SwipeNavPolicy.MIN_FLING_DISTANCE_DP.dp.toPx() }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(velocityThresholdPx, minFlingDistancePx) {
                val touchSlop = viewConfiguration.touchSlop

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                    if (!currentIsSwipeEnabled && !currentIsMenuOpen) return@awaitEachGesture

                    val pointerId = down.id
                    val downPos = down.position
                    val widthPx = size.width.toFloat().coerceAtLeast(1f)

                    var lockedTarget = HorizontalSwipeTarget.NONE
                    var startDragX = downPos.x
                    var crossedThresholdHaptic = false
                    val velocityTracker = VelocityTracker()
                    velocityTracker.addPosition(down.uptimeMillis, down.position)

                    // Phase 1: Wait in Main pass so child LazyRow / HorizontalPager / Slider / LazyColumn
                    // always get first opportunity to claim their own scrolls and taps.
                    while (lockedTarget == HorizontalSwipeTarget.NONE) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        if (event.type == PointerEventType.Exit || event.changes.size > 1) {
                            return@awaitEachGesture
                        }
                        val change = event.changes.firstOrNull { it.id == pointerId }
                            ?: return@awaitEachGesture

                        if (change.changedToUpIgnoreConsumed() || !change.pressed) {
                            return@awaitEachGesture
                        }
                        if (change.isConsumed) {
                            // A child scrollable (Stories LazyRow, photo HorizontalPager, Slider, or LazyColumn)
                            // already claimed this gesture — yield cleanly.
                            return@awaitEachGesture
                        }

                        val totalDx = change.position.x - downPos.x
                        val totalDy = change.position.y - downPos.y

                        if (SwipeNavPolicy.isVerticalScrollLocked(totalDx, totalDy, touchSlop)) {
                            return@awaitEachGesture
                        }

                        if (SwipeNavPolicy.isHorizontalSwipeLocked(totalDx, totalDy, touchSlop)) {
                            val resolved = SwipeNavPolicy.resolveSwipeTarget(
                                deltaX = totalDx,
                                isOnVideos = currentIsOnVideos,
                                isMenuOpen = currentIsMenuOpen,
                                canOpenVideos = currentIsSwipeEnabled,
                                canOpenMenu = currentIsSwipeEnabled
                            )
                            if (resolved == HorizontalSwipeTarget.NONE) {
                                return@awaitEachGesture
                            }

                            lockedTarget = resolved
                            startDragX = change.position.x
                            activeTarget = resolved
                            if (resolved == HorizontalSwipeTarget.OPEN_MENU || resolved == HorizontalSwipeTarget.CLOSE_MENU) {
                                isDraggingMenu = true
                            }
                            change.consume()
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                        }
                    }

                    // Phase 2: Horizontal swipe is locked! Consume in Initial pass until release so
                    // vertical LazyColumn cannot hijack mid-swipe and child clickables never misfire.
                    var lastDragDeltaPx = 0f
                    var cancelled = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == pointerId }
                            if (change == null || event.type == PointerEventType.Exit) {
                                cancelled = true
                                break
                            }

                            velocityTracker.addPosition(change.uptimeMillis, change.position)

                            if (change.changedToUpIgnoreConsumed() || !change.pressed) {
                                change.consume()
                                break
                            }

                            change.consume()
                            val dragDx = change.position.x - startDragX
                            lastDragDeltaPx = dragDx

                            val progress = when (lockedTarget) {
                                HorizontalSwipeTarget.OPEN_VIDEOS -> (dragDx / widthPx).coerceIn(0f, 1f)
                                HorizontalSwipeTarget.OPEN_MENU -> (-dragDx / widthPx).coerceIn(0f, 1f)
                                HorizontalSwipeTarget.CLOSE_VIDEOS -> (-dragDx / widthPx).coerceIn(0f, 1f)
                                HorizontalSwipeTarget.CLOSE_MENU -> (1f - (dragDx / widthPx)).coerceIn(0f, 1f)
                                HorizontalSwipeTarget.NONE -> 0f
                            }

                            // Subtle tactile click when crossing the commit threshold once per drag
                            val effectiveCommitProgress = when (lockedTarget) {
                                HorizontalSwipeTarget.CLOSE_MENU -> 1f - progress
                                else -> progress
                            }
                            if (!crossedThresholdHaptic && effectiveCommitProgress >= SwipeNavPolicy.COMMIT_DISTANCE_FRACTION) {
                                crossedThresholdHaptic = true
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            } else if (crossedThresholdHaptic && effectiveCommitProgress < SwipeNavPolicy.COMMIT_DISTANCE_FRACTION * 0.7f) {
                                crossedThresholdHaptic = false
                            }

                            when (lockedTarget) {
                                HorizontalSwipeTarget.OPEN_VIDEOS,
                                HorizontalSwipeTarget.CLOSE_VIDEOS -> {
                                    coroutineScope.launch { videoSwipeProgress.snapTo(progress) }
                                }
                                HorizontalSwipeTarget.OPEN_MENU,
                                HorizontalSwipeTarget.CLOSE_MENU -> {
                                    coroutineScope.launch { menuProgress.snapTo(progress) }
                                }
                                HorizontalSwipeTarget.NONE -> Unit
                            }
                        }
                    } finally {
                        val releaseVelocityX = try {
                            velocityTracker.calculateVelocity().x
                        } catch (_: Exception) {
                            0f
                        }

                        val isPositiveForward =
                            lockedTarget == HorizontalSwipeTarget.OPEN_VIDEOS ||
                                lockedTarget == HorizontalSwipeTarget.CLOSE_MENU
                        val signedDragPx = if (isPositiveForward) lastDragDeltaPx else -lastDragDeltaPx
                        val signedVelocityPx = if (isPositiveForward) releaseVelocityX else -releaseVelocityX

                        val shouldCommit = !cancelled && SwipeNavPolicy.shouldCommitSwipe(
                            signedDragDistancePx = signedDragPx,
                            signedVelocityPxPerSec = signedVelocityPx,
                            containerWidthPx = widthPx,
                            velocityThresholdPxPerSec = velocityThresholdPx,
                            minFlingDistancePx = minFlingDistancePx
                        )

                        val finalTarget = lockedTarget
                        coroutineScope.launch {
                            val settleSpec = spring<Float>(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMedium
                            )
                            when (finalTarget) {
                                HorizontalSwipeTarget.OPEN_VIDEOS -> {
                                    if (shouldCommit) {
                                        if (currentReducedMotion) {
                                            videoSwipeProgress.snapTo(1f)
                                        } else {
                                            videoSwipeProgress.animateTo(1f, animationSpec = settleSpec)
                                        }
                                        videoHandoffVeilAlpha.snapTo(1f)
                                        currentOnOpenVideos()
                                        videoSwipeProgress.snapTo(0f)
                                        activeTarget = HorizontalSwipeTarget.NONE
                                    } else {
                                        if (currentReducedMotion) {
                                            videoSwipeProgress.snapTo(0f)
                                        } else {
                                            videoSwipeProgress.animateTo(0f, animationSpec = settleSpec)
                                        }
                                        activeTarget = HorizontalSwipeTarget.NONE
                                    }
                                }

                                HorizontalSwipeTarget.CLOSE_VIDEOS -> {
                                    if (shouldCommit) {
                                        if (currentReducedMotion) {
                                            videoSwipeProgress.snapTo(1f)
                                        } else {
                                            videoSwipeProgress.animateTo(1f, animationSpec = settleSpec)
                                        }
                                        currentOnCloseVideos()
                                        videoSwipeProgress.snapTo(0f)
                                        activeTarget = HorizontalSwipeTarget.NONE
                                    } else {
                                        if (currentReducedMotion) {
                                            videoSwipeProgress.snapTo(0f)
                                        } else {
                                            videoSwipeProgress.animateTo(0f, animationSpec = settleSpec)
                                        }
                                        activeTarget = HorizontalSwipeTarget.NONE
                                    }
                                }

                                HorizontalSwipeTarget.OPEN_MENU -> {
                                    if (shouldCommit) {
                                        currentOnOpenMenu()
                                        if (currentReducedMotion) {
                                            menuProgress.snapTo(1f)
                                        } else {
                                            menuProgress.animateTo(1f, animationSpec = settleSpec)
                                        }
                                    } else {
                                        if (currentReducedMotion) {
                                            menuProgress.snapTo(0f)
                                        } else {
                                            menuProgress.animateTo(0f, animationSpec = settleSpec)
                                        }
                                    }
                                    isDraggingMenu = false
                                    activeTarget = HorizontalSwipeTarget.NONE
                                }

                                HorizontalSwipeTarget.CLOSE_MENU -> {
                                    if (shouldCommit) {
                                        if (currentReducedMotion) {
                                            menuProgress.snapTo(0f)
                                        } else {
                                            menuProgress.animateTo(0f, animationSpec = settleSpec)
                                        }
                                        currentOnCloseMenu()
                                    } else {
                                        if (currentReducedMotion) {
                                            menuProgress.snapTo(1f)
                                        } else {
                                            menuProgress.animateTo(1f, animationSpec = settleSpec)
                                        }
                                    }
                                    isDraggingMenu = false
                                    activeTarget = HorizontalSwipeTarget.NONE
                                }

                                HorizontalSwipeTarget.NONE -> {
                                    isDraggingMenu = false
                                    activeTarget = HorizontalSwipeTarget.NONE
                                }
                            }
                        }
                    }
                }
            }
            .testTag("horizontal_swipe_nav_host")
    ) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val menuP = menuProgress.value.coerceIn(0f, 1f)
        val videoP = videoSwipeProgress.value.coerceIn(0f, 1f)
        val veilAlpha = videoHandoffVeilAlpha.value.coerceIn(0f, 1f)

        val isOpeningVideos = !isOnVideos && activeTarget == HorizontalSwipeTarget.OPEN_VIDEOS && videoP > 0.001f
        val isClosingVideos = isOnVideos && activeTarget == HorizontalSwipeTarget.CLOSE_VIDEOS && videoP > 0.001f

        // Layer 0 (only visible while dragging Video back to Feed): Sleek Return-to-Feed backdrop
        if (isClosingVideos) {
            VideoReturnBackdrop(
                progress = videoP,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Layer 1: Primary App Scaffold (Feed / Reels / Marketplace / Profile / etc.)
        val mainCornerRadiusDp = if (isClosingVideos) (videoP * 22f).dp else 0.dp
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    when {
                        isClosingVideos -> {
                            translationX = -videoP * widthPx
                            val s = 1f - 0.03f * videoP
                            scaleX = s
                            scaleY = s
                        }
                        isOpeningVideos -> {
                            translationX = videoP * widthPx * 0.28f
                            val s = 1f - 0.035f * videoP
                            scaleX = s
                            scaleY = s
                        }
                        menuP > 0.001f -> {
                            translationX = -menuP * widthPx * 0.24f
                            val s = 1f - 0.035f * menuP
                            scaleX = s
                            scaleY = s
                        }
                    }
                }
                .then(
                    if (mainCornerRadiusDp > 0.5.dp) Modifier.clip(RoundedCornerShape(mainCornerRadiusDp))
                    else Modifier
                )
        ) {
            content()

            // Subtle depth dimming scrim over underlying content during left/right drawer reveals
            val scrimAlpha = when {
                isOpeningVideos -> videoP * 0.48f
                menuP > 0.001f -> menuP * 0.54f
                else -> 0f
            }
            if (scrimAlpha > 0.005f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = scrimAlpha))
                )
            }
        }

        // Layer 2 (Left-to-Right): Interactive Videos Peek Panel + zero-flicker post-commit veil
        if (isOpeningVideos || veilAlpha > 0.005f) {
            val panelProgress = if (veilAlpha > 0.005f && !isOpeningVideos) 1f else videoP
            val panelAlpha = if (veilAlpha > 0.005f && !isOpeningVideos) veilAlpha else 1f
            InteractiveVideoSwipePreviewPanel(
                progress = panelProgress,
                previewPost = previewVideoPost,
                isHandoffVeil = veilAlpha > 0.005f && !isOpeningVideos,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = -(1f - panelProgress) * widthPx
                        alpha = panelAlpha
                    }
            )
        }

        // Layer 3 (Right-to-Left): Live Interactive "Your Space" Menu Drawer
        if (menuP > 0.002f || isMenuOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = (1f - menuP) * widthPx
                    }
                    // Prevent background clicks on empty Menu spaces from bleeding into Feed underneath
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .testTag("swipe_menu_drawer_layer")
            ) {
                menuContent()

                // Refined leading-edge illumination seam while sliding in/out
                if (menuP in 0.01f..0.99f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        Color(0xFF3B82F6).copy(alpha = 0.55f * menuP),
                                        Color(0xFF1877F2).copy(alpha = 0.35f * menuP),
                                        Color.Transparent
                                    )
                                )
                            )
                    )
                }
            }
        }
    }
}

/**
 * Hardware-accelerated cinema preview panel that slides in 1:1 from the left edge
 * when the user swipes Left-to-Right toward the Video page.
 * Uses only cached poster imagery (strict 0 KB video download guarantee).
 */
@Composable
private fun InteractiveVideoSwipePreviewPanel(
    progress: Float,
    previewPost: Post?,
    isHandoffVeil: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val posterUrl = remember(previewPost?.id, previewPost?.mediaUrl, previewPost?.mediaMeta) {
        previewPost?.getImageOnlyPosterUrl().orEmpty()
    }
    val thresholdReached = progress >= SwipeNavPolicy.COMMIT_DISTANCE_FRACTION

    Box(
        modifier = modifier
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF070C18),
                        Color(0xFF03050B),
                        Color(0xFF000000)
                    )
                )
            )
            .testTag("swipe_video_preview_panel")
    ) {
        // Optional cached poster backdrop from the top video (0 KB video bytes)
        if (posterUrl.isNotBlank()) {
            val imageRequest = remember(posterUrl) {
                FeatheredMediaCache.buildFeedRequest(context = context, feedUrl = posterUrl)
            }
            AsyncImage(
                model = imageRequest,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 0.42f * progress.coerceIn(0.35f, 1f) }
            )
        }

        // Cinematic dark vignette + subtle Feathered electric-blue glow
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xCC050914),
                            Color(0x66050914),
                            Color(0xE6000000)
                        )
                    )
                )
                .drawBehind {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF1877F2).copy(alpha = 0.24f * progress),
                                Color.Transparent
                            ),
                            center = Offset(size.width * 0.5f, size.height * 0.46f),
                            radius = size.width * 0.65f
                        ),
                        radius = size.width * 0.65f,
                        center = Offset(size.width * 0.5f, size.height * 0.46f)
                    )
                }
        )

        if (!isHandoffVeil) {
            // Top bar matching Videos identity
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF2B86FF), Color(0xFF1877F2))
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Text(
                    text = "Videos",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp
                )
            }

            // Center focal badge that scales smoothly and glows blue once commit threshold is crossed
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp)
                    .graphicsLayer {
                        val badgeScale = 0.84f + 0.16f * progress.coerceIn(0f, 1f)
                        scaleX = badgeScale
                        scaleY = badgeScale
                        alpha = (progress * 2.2f).coerceIn(0f, 1f)
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(
                            if (thresholdReached) {
                                Brush.linearGradient(
                                    listOf(Color(0xFF2B86FF), Color(0xFF1877F2))
                                )
                            } else {
                                Brush.linearGradient(
                                    listOf(
                                        Color(0xFF1E293B).copy(alpha = 0.88f),
                                        Color(0xFF0F172A).copy(alpha = 0.88f)
                                    )
                                )
                            }
                        )
                        .border(
                            width = 1.5.dp,
                            color = if (thresholdReached) {
                                Color(0xFF93C5FD).copy(alpha = 0.75f)
                            } else {
                                Color.White.copy(alpha = 0.18f)
                            },
                            shape = CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Videos",
                        tint = Color.White,
                        modifier = Modifier.size(38.dp)
                    )
                }

                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (thresholdReached) {
                        Color(0xFF1877F2).copy(alpha = 0.24f)
                    } else {
                        Color.White.copy(alpha = 0.08f)
                    },
                    border = BorderStroke(
                        1.dp,
                        if (thresholdReached) Color(0xFF3B82F6).copy(alpha = 0.55f)
                        else Color.White.copy(alpha = 0.14f)
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayCircle,
                            contentDescription = null,
                            tint = if (thresholdReached) Color(0xFF60A5FA) else Color(0xFFCBD5E1),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (thresholdReached) "Release for Videos" else "Swipe to Videos",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Bottom video title teaser if available
            val teaserCaption = previewPost?.content?.trim().orEmpty()
            val teaserAuthor = previewPost?.author?.name?.trim().orEmpty()
            if (teaserAuthor.isNotBlank() || teaserCaption.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 28.dp)
                        .graphicsLayer { alpha = (progress * 1.4f).coerceIn(0f, 1f) },
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (teaserAuthor.isNotBlank()) {
                        Text(
                            text = teaserAuthor,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (teaserCaption.isNotBlank()) {
                        Text(
                            text = teaserCaption,
                            color = Color(0xFFCBD5E1),
                            fontSize = 13.sp,
                            fontFamily = InterFontFamily,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Crisp electric-blue trailing edge highlight on the right seam while sliding in
        if (progress in 0.01f..0.99f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color(0xFF3B82F6).copy(alpha = 0.60f * progress),
                                Color(0xFF1877F2).copy(alpha = 0.35f * progress),
                                Color.Transparent
                            )
                        )
                    )
            )
        }
    }
}

/**
 * Clean dark-navy backdrop revealed behind Videos when the user swipes Right-to-Left
 * to return back to the Feed.
 */
@Composable
private fun VideoReturnBackdrop(
    progress: Float,
    modifier: Modifier = Modifier
) {
    val thresholdReached = progress >= SwipeNavPolicy.COMMIT_DISTANCE_FRACTION
    Box(
        modifier = modifier
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF070C18),
                        Color(0xFF0A1224),
                        Color(0xFF060B16)
                    )
                )
            )
            .testTag("swipe_video_return_backdrop")
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = if (thresholdReached) {
                Color(0xFF1877F2).copy(alpha = 0.28f)
            } else {
                Color.White.copy(alpha = 0.10f)
            },
            border = BorderStroke(
                1.dp,
                if (thresholdReached) Color(0xFF60A5FA).copy(alpha = 0.65f)
                else Color.White.copy(alpha = 0.16f)
            ),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 24.dp)
                .graphicsLayer {
                    alpha = (progress * 2.5f).coerceIn(0f, 1f)
                    val s = 0.88f + 0.12f * progress.coerceIn(0f, 1f)
                    scaleX = s
                    scaleY = s
                }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back to Feed",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (thresholdReached) "Release for Feed" else "Back to Feed",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}
