package com.unera.social

import com.unera.social.ui.navigation.HorizontalSwipeTarget
import com.unera.social.ui.navigation.SwipeNavPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HorizontalSwipeNavigationTest {

    @Test
    fun leftToRightSwipeOnFeedOpensVideos() {
        val target = SwipeNavPolicy.resolveSwipeTarget(
            deltaX = 80f,
            isOnVideos = false,
            isMenuOpen = false,
            canOpenVideos = true,
            canOpenMenu = true
        )
        assertEquals(HorizontalSwipeTarget.OPEN_VIDEOS, target)
    }

    @Test
    fun rightToLeftSwipeOnFeedOpensMenu() {
        val target = SwipeNavPolicy.resolveSwipeTarget(
            deltaX = -80f,
            isOnVideos = false,
            isMenuOpen = false,
            canOpenVideos = true,
            canOpenMenu = true
        )
        assertEquals(HorizontalSwipeTarget.OPEN_MENU, target)
    }

    @Test
    fun rightToLeftSwipeOnVideosClosesVideos() {
        val target = SwipeNavPolicy.resolveSwipeTarget(
            deltaX = -75f,
            isOnVideos = true,
            isMenuOpen = false,
            canOpenVideos = true,
            canOpenMenu = true
        )
        assertEquals(HorizontalSwipeTarget.CLOSE_VIDEOS, target)
    }

    @Test
    fun leftToRightSwipeOnVideosIsIgnored() {
        val target = SwipeNavPolicy.resolveSwipeTarget(
            deltaX = 90f,
            isOnVideos = true,
            isMenuOpen = false,
            canOpenVideos = true,
            canOpenMenu = true
        )
        assertEquals(HorizontalSwipeTarget.NONE, target)
    }

    @Test
    fun leftToRightSwipeOnOpenMenuClosesMenu() {
        val target = SwipeNavPolicy.resolveSwipeTarget(
            deltaX = 90f,
            isOnVideos = false,
            isMenuOpen = true,
            canOpenVideos = false,
            canOpenMenu = false
        )
        assertEquals(HorizontalSwipeTarget.CLOSE_MENU, target)
    }

    @Test
    fun rightToLeftSwipeOnOpenMenuIsIgnored() {
        val target = SwipeNavPolicy.resolveSwipeTarget(
            deltaX = -90f,
            isOnVideos = false,
            isMenuOpen = true,
            canOpenVideos = false,
            canOpenMenu = false
        )
        assertEquals(HorizontalSwipeTarget.NONE, target)
    }

    @Test
    fun swipeDisabledBlocksOpeningVideosAndMenu() {
        assertEquals(
            HorizontalSwipeTarget.NONE,
            SwipeNavPolicy.resolveSwipeTarget(
                deltaX = 120f,
                isOnVideos = false,
                isMenuOpen = false,
                canOpenVideos = false,
                canOpenMenu = false
            )
        )
        assertEquals(
            HorizontalSwipeTarget.NONE,
            SwipeNavPolicy.resolveSwipeTarget(
                deltaX = -120f,
                isOnVideos = false,
                isMenuOpen = false,
                canOpenVideos = false,
                canOpenMenu = false
            )
        )
    }

    @Test
    fun horizontalLockRequiresDirectionalBiasAndSlop() {
        assertTrue(SwipeNavPolicy.isHorizontalSwipeLocked(totalDx = 42f, totalDy = 10f, touchSlopPx = 24f))
        assertFalse(SwipeNavPolicy.isHorizontalSwipeLocked(totalDx = 20f, totalDy = 2f, touchSlopPx = 24f))
        assertFalse(SwipeNavPolicy.isHorizontalSwipeLocked(totalDx = 40f, totalDy = 36f, touchSlopPx = 24f))
        assertTrue(SwipeNavPolicy.isVerticalScrollLocked(totalDx = 12f, totalDy = 30f, touchSlopPx = 24f))
    }

    @Test
    fun commitSwipeRespectsDistanceThresholdVelocityFlingAndReverseCancel() {
        val width = 1080f
        val velThresh = 1400f
        val minFlingDist = 64f

        // Positional threshold (>= 27% of 1080 = 291.6px)
        assertTrue(
            SwipeNavPolicy.shouldCommitSwipe(
                signedDragDistancePx = 310f,
                signedVelocityPxPerSec = 50f,
                containerWidthPx = width,
                velocityThresholdPxPerSec = velThresh,
                minFlingDistancePx = minFlingDist
            )
        )

        // Below positional threshold & slow velocity -> cancels back smoothly
        assertFalse(
            SwipeNavPolicy.shouldCommitSwipe(
                signedDragDistancePx = 180f,
                signedVelocityPxPerSec = 200f,
                containerWidthPx = width,
                velocityThresholdPxPerSec = velThresh,
                minFlingDistancePx = minFlingDist
            )
        )

        // Fast forward fling commits even on shorter drag (>= minFlingDist)
        assertTrue(
            SwipeNavPolicy.shouldCommitSwipe(
                signedDragDistancePx = 95f,
                signedVelocityPxPerSec = 1800f,
                containerWidthPx = width,
                velocityThresholdPxPerSec = velThresh,
                minFlingDistancePx = minFlingDist
            )
        )

        // Reversed fling back cancels even if dragged past distance threshold
        assertFalse(
            SwipeNavPolicy.shouldCommitSwipe(
                signedDragDistancePx = 360f,
                signedVelocityPxPerSec = -1600f,
                containerWidthPx = width,
                velocityThresholdPxPerSec = velThresh,
                minFlingDistancePx = minFlingDist
            )
        )

        // Dragging backwards past origin never commits
        assertFalse(
            SwipeNavPolicy.shouldCommitSwipe(
                signedDragDistancePx = -350f,
                signedVelocityPxPerSec = -500f,
                containerWidthPx = width,
                velocityThresholdPxPerSec = velThresh,
                minFlingDistancePx = minFlingDist
            )
        )
    }
}
