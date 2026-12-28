// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.GamingPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gaming mode invariants: STUN ranking and thresholds,
 * transaction validation, score learning and exploration,
 * selection meanings, whole-phone scope, background pause,
 * and the source seams that carry them. The measured
 * label is WARP UDP quality, never a game ping, and no
 * game identification, catalog, launcher offer or app
 * picker stands anywhere in the batch.
 */
class GamingModeTest {

    private fun source(path: String): String {
        val candidates = listOf(
            File("app/src/main/java/app/wayout/$path"),
            File("src/main/java/app/wayout/$path"),
            File("../app/src/main/java/app/wayout/$path"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("source not found: $path")
    }

    @Test
    fun stunRankingIsLossThenMedianThenJitter() {
        val clean = GamingPolicy.summarize(
            listOf(300L) + List(15) { 100L },
        )
        assertEquals(16, clean.replies)
        // First reply is warm-up, never in the median.
        assertEquals(100L, clean.medianMs)
        assertEquals(0L, clean.jitterMs)
        assertEquals(GamingPolicy.QualityWord.GOOD, clean.word)

        val lossyFast = GamingPolicy.summarize(
            listOf(50L, 50L, 50L, null, null) + List(11) { null },
        )
        val slowWhole = GamingPolicy.summarize(
            listOf(900L) + List(15) { 800L },
        )
        assertTrue(GamingPolicy.better(slowWhole, lossyFast))

        val jittery = GamingPolicy.summarize(
            listOf(100L) + List(15) { listOf(60L, 140L, 100L)[it % 3] },
        )
        assertTrue(GamingPolicy.better(clean, jittery))
    }

    @Test
    fun goodThresholdIsStrongerThanTwoOfSixteen() {
        val two = GamingPolicy.summarize(
            listOf(80L, 80L) + List(14) { null },
        )
        assertEquals(GamingPolicy.QualityWord.POOR, two.word)
        assertFalse(two.keepsRoad)

        val eleven = GamingPolicy.summarize(
            List(11) { 80L } + List(5) { null },
        )
        assertEquals(GamingPolicy.QualityWord.POOR, eleven.word)

        val twelve = GamingPolicy.summarize(
            List(12) { 80L } + List(4) { null },
        )
        assertEquals(GamingPolicy.QualityWord.FAIR, twelve.word)
        assertTrue(twelve.keepsRoad)

        val silent = GamingPolicy.summarize(List(16) { null })
        assertEquals(GamingPolicy.QualityWord.UNKNOWN, silent.word)
        assertEquals(-1L, silent.medianMs)
    }

    @Test
    fun stunReplyNeedsExactTransaction() {
        val id = ByteArray(12) { it.toByte() }
        val request = GamingPolicy.stunRequest(id)
        assertEquals(20, request.size)
        val reply = request.copyOf()
        reply[0] = 0x01
        reply[1] = 0x01
        assertTrue(GamingPolicy.stunReplyValid(reply, reply.size, id))

        val wrongId = reply.copyOf()
        wrongId[19] = 99
        assertFalse(GamingPolicy.stunReplyValid(wrongId, wrongId.size, id))

        val wrongCookie = reply.copyOf()
        wrongCookie[4] = 0
        assertFalse(
            GamingPolicy.stunReplyValid(wrongCookie, wrongCookie.size, id),
        )
        assertFalse(GamingPolicy.stunReplyValid(reply, 19, id))

        val lyingLength = reply.copyOf()
        lyingLength[3] = 8
        assertFalse(
            GamingPolicy.stunReplyValid(lyingLength, lyingLength.size, id),
        )
    }

    @Test
    fun socksUdpHeaderCarriesDomainAndParsesReplies() {
        val header = GamingPolicy.socksUdpDomainHeader(
            "stun.cloudflare.com", 3478,
        )
        assertEquals(3, header[3].toInt())
        assertEquals("stun.cloudflare.com".length, header[4].toInt())
        val packet = header + byteArrayOf(1, 1, 0, 0)
        assertEquals(
            header.size,
            GamingPolicy.socksUdpPayloadOffset(packet, packet.size),
        )
        val fragmented = packet.copyOf()
        fragmented[2] = 1
        assertEquals(
            -1,
            GamingPolicy.socksUdpPayloadOffset(fragmented, fragmented.size),
        )
        assertEquals(-1, GamingPolicy.socksUdpPayloadOffset(packet, 5))
    }

    @Test
    fun scoresLearnWinnerAndExploreAfterPoorRoad() {
        val now = 1_000_000_000L
        fun score(carrier: String, replies: Int, median: Long, at: Long) =
            GamingPolicy.Score(
                network = "wifi:0123456789abcdef",
                road = GamingPolicy.Road(
                    carrier, "both", "0123456789abcdef", "", "",
                ),
                quality = GamingPolicy.Quality(
                    16, replies, median, 5L, median + 20,
                ),
                measuredAtMs = at,
            )
        val scores = listOf(
            score("h2", 16, 220L, now - 2000),
            score("wg", 16, 90L, now - 1000),
        )
        assertEquals(
            "wg",
            GamingPolicy.learnedWinnerCarrier(
                scores, "wifi:0123456789abcdef", now,
            ),
        )
        assertNull(
            GamingPolicy.exploreCarrier(
                scores, "wifi:0123456789abcdef", now,
            ),
        )

        val poorLatest = scores + score("wg", 4, 400L, now)
        assertEquals(
            "h2",
            GamingPolicy.exploreCarrier(
                poorLatest, "wifi:0123456789abcdef", now,
            ),
        )

        val stale = listOf(
            score("wg", 16, 80L, now - GamingPolicy.SCORE_FRESH_MS - 1),
        )
        assertNull(
            GamingPolicy.learnedWinnerCarrier(
                stale, "wifi:0123456789abcdef", now,
            ),
        )
    }

    @Test
    fun scoreStoreRoundTripsAndSkipsTornLines() {
        val score = GamingPolicy.Score(
            network = "cell:0123456789abcdef",
            road = GamingPolicy.Road(
                "h3-stun", "v6", "0123456789abcdef",
                "www.chess.com", "firefox",
            ),
            quality = GamingPolicy.Quality(16, 15, 90L, 4L, 130L),
            measuredAtMs = 123456L,
        )
        val encoded = GamingPolicy.encodeScores(listOf(score))
        assertEquals(listOf(score), GamingPolicy.decodeScores(encoded))
        val torn = "junk line\n" + encoded + "\ncell:bad\tnope"
        assertEquals(listOf(score), GamingPolicy.decodeScores(torn))
        assertTrue(GamingPolicy.decodeScores("").isEmpty())
    }

    @Test
    fun optimizeOrderIsStandingPreferredThenWgH3H2() {
        assertEquals(
            listOf("h2", "wg", "h3-stun"),
            GamingPolicy.optimizeOrder("h2", null, null),
        )
        assertEquals(
            listOf("h3-stun", "wg", "h2"),
            GamingPolicy.optimizeOrder(null, "h3-stun", "wg"),
        )
        assertEquals(
            listOf("wg", "h3-stun", "h2"),
            GamingPolicy.optimizeOrder(null, null, null),
        )
    }

    @Test
    fun selectionScopeAndBackgroundMeanings() {
        assertTrue(GamingPolicy.gamingAfterSelection("WARP", true))
        assertFalse(GamingPolicy.gamingAfterSelection(null, true))
        assertFalse(GamingPolicy.gamingAfterSelection("DE", true))
        assertFalse(GamingPolicy.gamingAfterSelection("SAVED", true))
        assertFalse(GamingPolicy.gamingAfterSelection("WARP", false))

        assertTrue(GamingPolicy.wholePhone(gaming = true, warpOnly = true))
        assertFalse(GamingPolicy.wholePhone(gaming = true, warpOnly = false))
        assertFalse(GamingPolicy.wholePhone(gaming = false, warpOnly = true))

        assertTrue(
            GamingPolicy.backgroundPaused(true, true, "CONNECTED"),
        )
        assertTrue(GamingPolicy.backgroundPaused(true, true, "ENTRY"))
        assertFalse(GamingPolicy.backgroundPaused(true, true, "OFF"))
        assertFalse(GamingPolicy.backgroundPaused(true, true, "FAILED"))
        assertFalse(
            GamingPolicy.backgroundPaused(true, false, "CONNECTED"),
        )
    }

    @Test
    fun engineCarriesGamingSeams() {
        val engine = source("engine/Engine.kt")
        assertTrue(engine.contains("KEY_GAMING_MODE"))
        assertTrue(engine.contains("fun setGamingMode("))
        assertTrue(engine.contains("fun gamingMode("))
        assertTrue(engine.contains("fun optimizeWarpRoad("))
        assertTrue(engine.contains("stun.cloudflare.com"))
        assertTrue(engine.contains("GamingPolicy.stunReplyValid("))
        assertTrue(engine.contains("WARP UDP quality"))
        assertFalse(engine.contains("game ping", ignoreCase = true))
        // Selection roads clear gaming outside WARP-only.
        assertTrue(engine.contains("clearGamingForNonWarpSelection("))
        // Background roads consult the pause.
        assertTrue(engine.contains("gamingBackgroundPaused()"))
    }

    @Test
    fun splitOverrideAndGpsReadEffectivePolicy() {
        val service = source("WayOutVpnService.kt")
        val gps = source("engine/GpsSpoof.kt")
        assertTrue(service.contains("gamingWholePhone"))
        assertTrue(service.contains("excludeOwnPackage(builder)"))
        assertTrue(gps.contains("gamingWholePhone"))
    }

    @Test
    fun gamingUiStandsInsideWarpExpansion() {
        val main = source("MainActivity.kt")
        val entry = main.substringAfter("private fun warpOnlyEntry(")
            .substringBefore("private fun savedExitsEntry(")
        assertTrue(entry.contains("switchRow(\"Gaming mode\""))
        assertTrue(entry.contains("Optimize WARP road"))
        assertTrue(entry.contains("WARP UDP quality"))
        // Founded selector road only; no new check slot and
        // no hand-rolled Latin label in the gaming block.
        assertFalse(entry.contains("INVISIBLE"))
        val l10n = source("L10n.kt")
        for (key in listOf(
            "Gaming mode",
            "Optimize WARP road",
            "WARP UDP quality not measured yet",
        )) {
            assertTrue(key, l10n.split("\"$key\"").size - 1 >= 3)
        }
        // Dynamic quality sentences ride patterns in all
        // three languages, never English fallthrough.
        assertTrue(
            l10n.split("WARP UDP quality (good|fair|poor|unknown)")
                .size - 1 >= 6,
        )
    }
}
