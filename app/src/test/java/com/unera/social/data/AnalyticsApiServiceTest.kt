package com.unera.social.data

import com.unera.social.model.AnalyticsTimePeriod
import com.unera.social.model.CountryAnalytics
import com.unera.social.model.DailyViewsPoint
import com.unera.social.model.EngagementItem
import com.unera.social.model.GenderAnalytics
import com.unera.social.model.GlobalAnalytics
import com.unera.social.ui.screens.computeNiceYAxisMax
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalyticsApiServiceTest {

    @Test
    fun eligibilityThresholdsMatchRequirements() {
        assertEquals(2_000L, GlobalAnalytics.ELIGIBILITY_REQUIRED_VIEWS)
        assertEquals(1_000, GlobalAnalytics.ELIGIBILITY_REQUIRED_FOLLOWERS)
    }

    @Test
    fun defaultGlobalAnalytics_containsNoFabricatedViewsEarningsEngagementOrAudienceData() {
        val analytics = GlobalAnalytics()

        // Views & Earnings default cleanly to live zeroes/false
        assertEquals(0L, analytics.totalViews)
        assertFalse(analytics.hasPreviousPeriodViewsComparison)
        assertFalse(analytics.hasFormatBreakdown)
        assertEquals(0L, analytics.videoViews)
        assertEquals(0L, analytics.photoViews)
        assertEquals(0L, analytics.storyViews)
        assertEquals(0L, analytics.musicViews)
        assertEquals(0, analytics.liveFollowersCount)
        assertEquals(0.0, analytics.estimatedEarningsUsd, 0.0001)

        // Engagement must NOT default to fake counts, growth, follower split, or breakdowns
        assertEquals(0L, analytics.totalEngagements)
        assertEquals(0L, analytics.previousPeriodEngagements)
        assertEquals(0f, analytics.engagementGrowthPercentage, 0.0001f)
        assertFalse(analytics.hasPreviousPeriodEngagementComparison)
        assertEquals(0f, analytics.engagementRate, 0.0001f)
        assertEquals(0L, analytics.totalPlays)
        assertEquals(0L, analytics.totalCompletions)
        assertEquals(0f, analytics.completionRate, 0.0001f)
        assertEquals(0.0, analytics.avgWatchSeconds, 0.0001)
        assertEquals(0L, analytics.totalImageOpens)
        assertEquals(0L, analytics.totalClicks)
        assertEquals(0L, analytics.totalReactions)
        assertEquals(0L, analytics.totalComments)
        assertEquals(0L, analytics.totalShares)
        assertTrue(analytics.dailyEngagements.isEmpty())
        assertTrue(analytics.mediaTypeBreakdown.isEmpty())
        assertTrue(analytics.interactionTypeBreakdown.isEmpty())
        assertTrue(analytics.followingTypeBreakdown.isEmpty())
        assertFalse(analytics.hasEngagementFollowerSplit)
        assertNull(analytics.engagementFollowersPercentage)
        assertNull(analytics.engagementNonFollowersPercentage)

        // Audience must NOT default to fake follower/non-follower split, countries, gender, or age
        assertFalse(analytics.hasAudienceFollowerSplit)
        assertNull(analytics.audienceFollowersPercentage)
        assertNull(analytics.audienceNonFollowersPercentage)
        assertTrue(analytics.topCountries.isEmpty())
        assertTrue(analytics.genderBreakdown.isEmpty())
        assertTrue(analytics.ageBreakdown.isEmpty())
    }

    @Test
    fun mergeEngagementSummary_enrichesLiveSignalsAndPreservesAudienceData() {
        val base = GlobalAnalytics(
            totalViews = 500L,
            videoViews = 200L,
            photoViews = 250L,
            storyViews = 50L,
            hasFormatBreakdown = true,
            liveFollowersCount = 1240,
            topCountries = listOf(CountryAnalytics("NG", "Nigeria", "🇳🇬", 210L, 42.0f)),
            genderBreakdown = listOf(GenderAnalytics("Male", 290L, 58.0f))
        )

        val liveSummary = AnalyticsApiService.CreatorEngagementSummary(
            totalViews = 620L,
            uniqueViewers = 410L,
            totalEngagements = 148L,
            previousPeriodEngagements = 100L,
            engagementGrowthPercentage = 48.0f,
            hasPreviousPeriodEngagementComparison = true,
            engagementRate = 23.87f,
            totalPlays = 310L,
            totalCompletions = 186L,
            completionRate = 60.0f,
            avgWatchSeconds = 18.4,
            totalWatchSeconds = 5704.0,
            totalImageOpens = 64L,
            totalClicks = 22L,
            totalReactions = 85L,
            totalComments = 29L,
            totalShares = 12L,
            musicViews = 120L,
            dailyEngagements = listOf(
                DailyViewsPoint("2026-10-01", "Oct 1", 48L),
                DailyViewsPoint("2026-10-02", "Oct 2", 100L)
            ),
            mediaTypeBreakdown = listOf(
                EngagementItem("Videos", 54.0f, count = 80L),
                EngagementItem("Photos", 32.4f, count = 48L),
                EngagementItem("Music", 13.6f, count = 20L)
            ),
            interactionTypeBreakdown = listOf(
                EngagementItem("Reactions", 57.4f, count = 85L),
                EngagementItem("Comments", 19.6f, count = 29L),
                EngagementItem("Image Opens", 14.9f, count = 22L),
                EngagementItem("Shares", 8.1f, count = 12L)
            ),
            hasEngagementFollowerSplit = false,
            engagementFollowersPercentage = null,
            engagementNonFollowersPercentage = null
        )

        val merged = AnalyticsApiService.mergeEngagementSummary(
            base = base,
            summary = liveSummary,
            period = AnalyticsTimePeriod.LAST_7_DAYS
        )

        assertEquals(620L, merged.totalViews)
        assertEquals(410L, merged.uniqueViewers)
        assertEquals(148L, merged.totalEngagements)
        assertTrue(merged.hasPreviousPeriodEngagementComparison)
        assertEquals(48.0f, merged.engagementGrowthPercentage, 0.01f)
        assertEquals(23.87f, merged.engagementRate, 0.01f)
        assertEquals(310L, merged.totalPlays)
        assertEquals(186L, merged.totalCompletions)
        assertEquals(60.0f, merged.completionRate, 0.01f)
        assertEquals(18.4, merged.avgWatchSeconds, 0.01)
        assertEquals(64L, merged.totalImageOpens)
        assertEquals(22L, merged.totalClicks)
        assertEquals(85L, merged.totalReactions)
        assertEquals(29L, merged.totalComments)
        assertEquals(12L, merged.totalShares)
        assertEquals(120L, merged.musicViews)
        assertEquals(2, merged.dailyEngagements.size)
        assertEquals(3, merged.mediaTypeBreakdown.size)
        assertEquals(4, merged.interactionTypeBreakdown.size)
        assertFalse(merged.hasEngagementFollowerSplit)
        assertNull(merged.engagementFollowersPercentage)
        assertNull(merged.engagementNonFollowersPercentage)
        // Base audience & followers preserved
        assertEquals(1240, merged.liveFollowersCount)
        assertEquals(1, merged.topCountries.size)
        assertEquals("NG", merged.topCountries.first().code)
        assertEquals(1, merged.genderBreakdown.size)
    }

    @Test
    fun mergeEngagementSummary_emptySummaryKeepsZeroWithoutFabrication() {
        val base = GlobalAnalytics(periodLabel = "Oct 1 – Oct 7")
        val emptySummary = AnalyticsApiService.CreatorEngagementSummary()

        val merged = AnalyticsApiService.mergeEngagementSummary(
            base = base,
            summary = emptySummary,
            period = AnalyticsTimePeriod.LAST_7_DAYS
        )

        assertEquals(0L, merged.totalEngagements)
        assertEquals(0f, merged.engagementRate, 0.0001f)
        assertFalse(merged.hasPreviousPeriodEngagementComparison)
        assertFalse(merged.hasEngagementFollowerSplit)
        assertNull(merged.engagementFollowersPercentage)
        assertNull(merged.engagementNonFollowersPercentage)
        assertTrue(merged.mediaTypeBreakdown.isEmpty())
        assertTrue(merged.interactionTypeBreakdown.isEmpty())
        assertTrue(merged.followingTypeBreakdown.isEmpty())
        assertTrue(merged.dailyEngagements.all { it.views == 0L })
    }

    @Test
    fun computeNiceYAxisMax_scalesCleanlyAcrossViewRanges() {
        assertEquals(10L, computeNiceYAxisMax(0L, 10L))
        assertEquals(10L, computeNiceYAxisMax(7L, 10L))
        assertEquals(20L, computeNiceYAxisMax(15L, 10L))
        assertEquals(200L, computeNiceYAxisMax(180L, 10L))
        assertEquals(2000L, computeNiceYAxisMax(1850L, 10L))
        assertEquals(3000L, computeNiceYAxisMax(2450L, 10L))
        assertEquals(20000L, computeNiceYAxisMax(12500L, 10L))
    }
}
