// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.BridgeVerdictPolicy
import app.wayout.engine.EntryEndpointHistoryPolicy
import app.wayout.engine.GamingPolicy
import app.wayout.engine.GhostEntryGuard
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gaming mode invariants: STUN ranking and thresholds,
 * transaction validation, score learning and exploration,
 * selection meanings, saved split tunneling applying
 * exactly with no gaming override, background pause,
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
    fun automaticOrderIsStandingPreferredThenWgH3H2() {
        assertEquals(
            listOf("h2", "wg", "h3-stun"),
            GamingPolicy.automaticOrder("h2", null, null),
        )
        assertEquals(
            listOf("h3-stun", "wg", "h2"),
            GamingPolicy.automaticOrder(null, "h3-stun", "wg"),
        )
        assertEquals(
            listOf("wg", "h3-stun", "h2"),
            GamingPolicy.automaticOrder(null, null, null),
        )
    }

    @Test
    fun automaticSearchOnlyWhenPoorOrUnknown() {
        val good = GamingPolicy.Quality(16, 15, 90L, 4L, 130L)
        val fair = GamingPolicy.Quality(16, 12, 250L, 60L, 320L)
        val poor = GamingPolicy.Quality(16, 8, 120L, 20L, 200L)
        val unknown = GamingPolicy.Quality(16, 0, -1L, -1L, -1L)
        // Good and fair keep the standing road: no search,
        // no tournament delay beside live traffic.
        assertFalse(GamingPolicy.needsAlternate(good))
        assertFalse(GamingPolicy.needsAlternate(fair))
        assertTrue(GamingPolicy.needsAlternate(poor))
        assertTrue(GamingPolicy.needsAlternate(unknown))
    }

    @Test
    fun automaticWinnerStopsAtFirstKeepingAlternate() {
        val poor = GamingPolicy.Quality(16, 8, 120L, 20L, 200L)
        val fair = GamingPolicy.Quality(16, 12, 250L, 60L, 320L)
        val good = GamingPolicy.Quality(16, 16, 60L, 2L, 80L)
        // A later better road never beats the first keeping
        // alternate: the search stops there, least load.
        assertEquals(
            "wg",
            GamingPolicy.automaticWinner(
                listOf("h2" to poor, "wg" to fair, "h3-stun" to good),
            )?.first,
        )
        // Unknown standing road, keeping alternate wins.
        val unknown = GamingPolicy.Quality(16, 0, -1L, -1L, -1L)
        assertEquals(
            "h3-stun",
            GamingPolicy.automaticWinner(
                listOf("h2" to unknown, "h3-stun" to good),
            )?.first,
        )
    }

    @Test
    fun automaticWinnerLeastBadOrNull() {
        val poor = GamingPolicy.Quality(16, 8, 120L, 20L, 200L)
        val worse = GamingPolicy.Quality(16, 4, 90L, 10L, 150L)
        val unknown = GamingPolicy.Quality(16, 0, -1L, -1L, -1L)
        // All poor: least-bad measured road stands, which
        // may be the standing road itself, so the engine
        // restores it and says no better road was found.
        assertEquals(
            "h2",
            GamingPolicy.automaticWinner(
                listOf("h2" to poor, "wg" to worse),
            )?.first,
        )
        assertEquals(
            "wg",
            GamingPolicy.automaticWinner(
                listOf("h2" to worse, "wg" to poor),
            )?.first,
        )
        assertNull(
            GamingPolicy.automaticWinner(
                listOf("h2" to unknown, "wg" to unknown),
            ),
        )
        // Automatic search never rewrites the preferred
        // protocol; the winner is learned through scores.
        assertFalse(GamingPolicy.rewritesPreferredProtocol())
    }

    @Test
    fun selectionScopeAndBackgroundMeanings() {
        assertTrue(GamingPolicy.gamingAfterSelection("WARP", true))
        assertFalse(GamingPolicy.gamingAfterSelection(null, true))
        assertFalse(GamingPolicy.gamingAfterSelection("DE", true))
        assertFalse(GamingPolicy.gamingAfterSelection("SAVED", true))
        assertFalse(GamingPolicy.gamingAfterSelection("WARP", false))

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
        assertTrue(engine.contains("fun scheduleGamingMeasure("))
        assertTrue(engine.contains("startGamingAutomaticSearch("))
        assertTrue(engine.contains("GamingPolicy.needsAlternate("))
        assertTrue(engine.contains("Preferred protocol unchanged"))
        assertFalse(engine.contains("optimizeWarpRoad"))
        assertFalse(engine.contains("gamingOptimizePending"))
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
    fun gamingNeverOverridesSavedSplitTunneling() {
        // User correction 2026-12-28: no maintained game
        // list was the ruling, never a split override. The
        // TUN per-app shape reads the saved policy alone:
        // off, bypass selection, only-selected selection
        // and empty selection all stand exactly as in
        // normal WARP-only, own package always excluded.
        val service = source("WayOutVpnService.kt")
        val perApp = service
            .substringAfter("private fun configurePerAppProxy(")
            .substringBefore("private fun registerNetworkCallback(")
        assertFalse(perApp.contains("Engine.gaming"))
        assertTrue(perApp.contains("Engine.perAppSet(this)"))
        assertTrue(perApp.contains("!Engine.perAppEnabled(this)"))
        assertTrue(perApp.contains("Engine.perAppBypass(this)"))
        // Bypass with an empty selection is the off shape.
        assertTrue(perApp.contains("if (selected.isEmpty())"))
        // Only-selected with nothing allowed refuses the
        // TUN instead of silently tunneling every app.
        assertTrue(perApp.contains("if (allowed.isEmpty())"))
        assertTrue(perApp.contains("excludeOwnPackage(builder)"))
        assertFalse(service.contains("gamingWholePhone"))
        assertFalse(service.contains("gaming-whole-phone"))

        // Toggling gaming, and clearing it by selecting
        // Automatic or a country, never writes split prefs
        // and never narrates a TUN reshape.
        val engine = source("engine/Engine.kt")
        val toggle = engine
            .substringAfter("fun setGamingMode(")
            .substringBefore("private fun clearGamingForNonWarpSelection(")
        assertFalse(toggle.contains("KEY_PER_APP"))
        assertFalse(toggle.contains("perApp"))
        assertFalse(toggle.contains("tunSplitMode"))
        assertTrue(toggle.contains("narrate(\"Gaming mode on\""))
        assertTrue(toggle.contains("narrate(\"Gaming mode off\""))
        val clear = engine
            .substringAfter("private fun clearGamingForNonWarpSelection(")
            .substringBefore("Deferred display work resumes")
        assertFalse(clear.contains("KEY_PER_APP"))
        assertFalse(clear.contains("perApp"))
        assertFalse(engine.contains("gamingWholePhone"))
        assertFalse(engine.contains("whole phone applies"))
        assertFalse(engine.contains("split tunneling returns"))

        // GPS reads the true standing TUN mode, falling
        // back to the saved policy before a raise; gaming
        // stands in neither leg.
        val gps = source("engine/GpsSpoof.kt")
        val proxyOrSplit = gps
            .substringAfter("private fun proxyOrSplit(")
            .substringBefore("fun reconcile(")
        assertFalse(proxyOrSplit.contains("Engine.gaming"))
        assertTrue(proxyOrSplit.contains("Engine.tunSplitMode"))
        assertTrue(proxyOrSplit.contains("\"bypass\", \"general\" -> true"))
        assertTrue(proxyOrSplit.contains("\"off\" -> false"))
        assertTrue(proxyOrSplit.contains("Engine.perAppEnabled(context)"))

        // No stale whole-phone gaming wording in any
        // language table, and no split tunneling sentence
        // in the explanation in any language: preserving
        // saved split settings is default behavior
        // (Arman, 2026-12-29).
        val l10n = source("L10n.kt")
        assertFalse(l10n.contains("Whole phone traffic goes through WARP"))
        assertFalse(l10n.contains("whole phone applies on next connection"))
        assertFalse(
            l10n.contains("split tunneling returns on next connection"),
        )
        val explanation = "Traffic goes through WARP alone. " +
            "Background refreshes wait. The road is measured " +
            "with UDP, and a better protocol is tried " +
            "automatically only when it measures poor."
        assertTrue(l10n.split(explanation).size - 1 >= 3)
        assertFalse(l10n.contains("Your split tunneling settings"))
        for (key in listOf("Gaming mode on", "Gaming mode off")) {
            assertTrue(key, l10n.split("\"$key\"").size - 1 >= 3)
        }
    }

    @Test
    fun gamingUiStandsInsideWarpExpansion() {
        val main = source("MainActivity.kt")
        val entry = main.substringAfter("private fun warpOnlyEntry(")
            .substringBefore("private fun savedExitsEntry(")
        assertTrue(entry.contains("switchRow(\"Gaming mode\""))
        assertFalse(entry.contains("Optimize WARP road"))
        assertFalse(entry.contains("Cancel Optimize"))
        assertTrue(
            entry.contains(
                "automatically only when it measures poor",
            ),
        )
        assertTrue(entry.contains("WARP UDP quality"))
        // No split tunneling sentence in the explanation:
        // preserving saved split settings is default
        // behavior, and a removed override takes its
        // explanation with it (Arman, 2026-12-29). No
        // whole-phone gaming claim stands either.
        assertFalse(entry.contains("tunneling settings apply exactly as saved"))
        assertFalse(entry.contains("Whole phone traffic"))
        // Founded selector road only; no new check slot and
        // no hand-rolled Latin label in the gaming block.
        assertFalse(entry.contains("INVISIBLE"))
        val l10n = source("L10n.kt")
        for (key in listOf(
            "Gaming mode",
            "WARP road measures poor, trying a better road",
            "No better WARP road found, staying on WARP",
            "Automatic WARP search failed, staying on WARP",
            "WARP UDP quality not measured yet",
        )) {
            assertTrue(key, l10n.split("\"$key\"").size - 1 >= 3)
        }
        assertFalse(l10n.contains("Optimize WARP road"))
        assertFalse(l10n.contains("Cancel Optimize"))
        assertFalse(l10n.contains("Optimize will run"))
        // Dynamic quality sentences ride patterns in all
        // three languages, never English fallthrough.
        assertTrue(
            l10n.split("WARP UDP quality (good|fair|poor|unknown)")
                .size - 1 >= 6,
        )
    }

    @Test
    fun endpointRectangleOnlyOnEstablishedEntryAndAppends() {
        // Connecting start, attempts and failed candidates
        // publish nothing: history starts empty and only a
        // proven standing entry appends.
        var history = emptyList<EntryEndpointHistoryPolicy.Record>()
        assertTrue(history.isEmpty())
        val first = EntryEndpointHistoryPolicy.Record(
            1, "MASQUE h3 \u00b7 162.159.1.1:443", 1000L,
        )
        history = EntryEndpointHistoryPolicy.append(history, first, 120)
        assertEquals(listOf(first), history)
        // Same entry re-proven: no duplicate.
        history = EntryEndpointHistoryPolicy.append(
            history, first.copy(atMs = 2000L), 120,
        )
        assertEquals(1, history.size)
        // Established entry change appends; first remains.
        val second = EntryEndpointHistoryPolicy.Record(
            2, "WireGuard \u00b7 162.159.1.2:4500", 3000L,
        )
        history = EntryEndpointHistoryPolicy.append(history, second, 120)
        assertEquals(listOf(first, second), history)
        // Genuinely new entry connection to the same
        // endpoint is a new generation and appends again.
        val third = second.copy(entryGeneration = 3, atMs = 4000L)
        history = EntryEndpointHistoryPolicy.append(history, third, 120)
        assertEquals(3, history.size)
        // Blank never publishes; cap bounds memory.
        assertEquals(
            history,
            EntryEndpointHistoryPolicy.append(
                history,
                EntryEndpointHistoryPolicy.Record(4, " ", 5000L),
                120,
            ),
        )
        var capped = emptyList<EntryEndpointHistoryPolicy.Record>()
        for (gen in 1..130) {
            capped = EntryEndpointHistoryPolicy.append(
                capped,
                EntryEndpointHistoryPolicy.Record(gen, "MASQUE h2 \u00b7 1.1.1.1:443", gen.toLong()),
                120,
            )
        }
        assertEquals(120, capped.size)
        assertEquals(11, capped.first().entryGeneration)
        // Source seams: publish is proof-point only, gaming
        // candidates suppressed, winner and restore forced,
        // cleared with session history at prepare.
        val engine = source("engine/Engine.kt")
        assertTrue(engine.contains("private fun publishEstablishedEntry(gen: Int, force: Boolean = false)"))
        assertTrue(engine.contains("if (gamingSearching && !force) return"))
        assertTrue(engine.contains("phase != Phase.CONNECTED"))
        assertTrue(engine.contains("publishEstablishedEntry(gen, force = true)"))
        assertTrue(engine.contains("endpointHistory.clear()"))
        val main = source("MainActivity.kt")
        assertTrue(main.contains("Engine.entryEndpointHistory"))
        assertTrue(main.contains("renderHistoryEntryLines()"))
        assertFalse(main.contains("Engine.entryStatusText()"))
    }

    @Test
    fun bridgeWeakExpectedNeverCondemnsZeptun() {
        // Latest23 log shape one, 2026-12-28 23:03 Tehran:
        // activeFlows 7, both directions quiet, weak only,
        // probe answers. No switch, no narration.
        assertFalse(
            BridgeVerdictPolicy.frozenSuspect(
                frozenFlowFresh = true,
                upstreamMoved = false,
                totalsMoved = false,
                activeFlows = 7L,
                probeOk = true,
            ),
        )
        // Shape two, 23:12 Tehran: activeFlows 10, one
        // direction recent, weak only, probe answers.
        assertFalse(
            BridgeVerdictPolicy.frozenSuspect(
                frozenFlowFresh = true,
                upstreamMoved = false,
                totalsMoved = false,
                activeFlows = 10L,
                probeOk = true,
            ),
        )
        // Gaming quiet lobby: same silence, no failover.
        assertFalse(
            BridgeVerdictPolicy.frozenSuspect(
                frozenFlowFresh = true,
                upstreamMoved = false,
                totalsMoved = false,
                activeFlows = 3L,
                probeOk = true,
            ),
        )
        // Strong legs still signal, each alone, only with
        // fresh flow and an answering probe.
        assertTrue(
            BridgeVerdictPolicy.frozenSuspect(true, true, false, 0L, true),
        )
        assertTrue(
            BridgeVerdictPolicy.frozenSuspect(true, false, true, 0L, true),
        )
        assertFalse(
            BridgeVerdictPolicy.frozenSuspect(false, true, true, 9L, true),
        )
        assertFalse(
            BridgeVerdictPolicy.frozenSuspect(true, true, true, 9L, false),
        )
        // Honest Hev wording, translated in all tables.
        assertEquals(
            "Bridge stalled, switching bridge",
            BridgeVerdictPolicy.narration(bridgeIsHev = false),
        )
        assertEquals(
            "Bridge stalled",
            BridgeVerdictPolicy.narration(bridgeIsHev = true),
        )
        val l10n = source("L10n.kt")
        assertTrue(l10n.split("\"Bridge stalled\"").size - 1 >= 3)
        // Source seam: weak leg gone whole, death road and
        // first-signal latch stand.
        val engine = source("engine/Engine.kt")
        assertFalse(engine.contains("weakExpected = !bridgeIsHev"))
        assertFalse(engine.contains("upstreamMoved || totalsMoved || weakExpected"))
        assertTrue(engine.contains("BridgeVerdictPolicy.frozenSuspect("))
        assertTrue(engine.contains("bridge dead, signalling service"))
        assertTrue(engine.contains("val firstSignal = !bridgeFailureSignalled"))
    }

    @Test
    fun logAuditRecoveryEscalationTruthTable() {
        // 2026-12-28 log: whole Saved pool tested 4 proved 0,
        // core download frozen, trickle only. Escalate once.
        assertTrue(
            GhostEntryGuard.shouldEscalateEntryRestart(
                traceFailures = 1, incidentVerdictLimit = 3,
                wholePoolExhausted = true, coreDownloadDeltaBytes = 0L,
                bulkReceivedThresholdBytes = GhostEntryGuard.RX_PROOF_BYTES,
                alreadyEscalated = false,
            ),
        )
        // Repeated trace failure at the incident length.
        assertTrue(
            GhostEntryGuard.shouldEscalateEntryRestart(
                3, 3, false, 0L, GhostEntryGuard.RX_PROOF_BYTES, false,
            ),
        )
        // One trace failure never restarts the entry.
        assertFalse(
            GhostEntryGuard.shouldEscalateEntryRestart(
                1, 3, false, 0L, GhostEntryGuard.RX_PROOF_BYTES, false,
            ),
        )
        // Healthy bulk download blocks escalation.
        assertFalse(
            GhostEntryGuard.shouldEscalateEntryRestart(
                3, 3, true, GhostEntryGuard.RX_PROOF_BYTES,
                GhostEntryGuard.RX_PROOF_BYTES, false,
            ),
        )
        assertFalse(
            GhostEntryGuard.shouldEscalateEntryRestart(
                3, 3, true, 0L, GhostEntryGuard.RX_PROOF_BYTES,
                false, bulkReceivedFresh = true,
            ),
        )
        // Bounded: already escalated never again this incident.
        assertFalse(
            GhostEntryGuard.shouldEscalateEntryRestart(
                3, 3, true, 0L, GhostEntryGuard.RX_PROOF_BYTES, true,
            ),
        )
        // Stale fill counts, gate-busy and outside refund.
        assertFalse(GhostEntryGuard.deferRefundsIncidentVerdict("stale-fill-evidence"))
        assertTrue(GhostEntryGuard.deferRefundsIncidentVerdict("gate-busy"))
        assertTrue(GhostEntryGuard.deferRefundsIncidentVerdict("outside-unknown"))
        assertTrue(GhostEntryGuard.wholePoolExhaustedShape(4, 0, 4))
        assertFalse(GhostEntryGuard.wholePoolExhaustedShape(3, 0, 4))
    }

    @Test
    fun gamingRemeasureWorseRechecksAndRestores() {
        val initial = GamingPolicy.summarize(
            List(8) { 400L } + List(8) { null },
        )
        val measured = GamingPolicy.summarize(List(16) { 279L })
        val remeasure = GamingPolicy.summarize(
            List(12) { 292L } + List(4) { null },
        )
        assertTrue(GamingPolicy.remeasureNeedsRecheck(measured, remeasure))
        // Still fair and better than poor standing: stands.
        assertTrue(
            GamingPolicy.remeasureAcceptable(initial, measured, remeasure),
        )
        val dropped = GamingPolicy.summarize(
            List(8) { 292L } + List(8) { null },
        )
        assertFalse(
            GamingPolicy.remeasureAcceptable(initial, measured, dropped),
        )
        val engine = source("engine/Engine.kt")
        assertTrue(engine.contains("setPhase(Phase.PROVING, \"Trying a better WARP road\")"))
        assertTrue(engine.contains("proof within 87 seconds"))
        assertTrue(engine.contains("remeasureNeedsRecheck"))
        assertTrue(engine.contains("remeasureAcceptable"))
    }

    @Test
    fun bridgeProofLocalRepliesOnlyDoNotCarry() {
        val baseline = BridgeVerdictPolicy.ZeptunCounters(0, 0, 0, 0, 0, 0)
        // Log shape 23:11:28: toApps 73, opened 29 failed 29,
        // upstream zero. Local resets prove nothing.
        assertFalse(
            BridgeVerdictPolicy.zeptunCarryingSince(
                baseline,
                BridgeVerdictPolicy.ZeptunCounters(80, 73, 29, 29, 0, 0),
            ),
        )
        assertTrue(
            BridgeVerdictPolicy.zeptunCarryingSince(
                baseline,
                BridgeVerdictPolicy.ZeptunCounters(80, 73, 29, 29, 100, 50),
            ),
        )
        assertTrue(
            BridgeVerdictPolicy.zeptunCarryingSince(
                baseline,
                BridgeVerdictPolicy.ZeptunCounters(80, 73, 30, 29, 0, 0),
            ),
        )
        // Idle in window is not death.
        assertTrue(
            BridgeVerdictPolicy.zeptunCarryingSince(baseline, baseline),
        )
        // Totals leg bound to same bridge.
        assertFalse(BridgeVerdictPolicy.totalsMovedLeg(false, true, 999_999L, 131_072L))
        assertTrue(BridgeVerdictPolicy.totalsMovedLeg(true, true, 999_999L, 131_072L))
        assertFalse(BridgeVerdictPolicy.totalsMovedLeg(null, true, 999_999L, 131_072L))
        val engine = source("engine/Engine.kt")
        assertTrue(engine.contains("captureZeptunProofBaseline"))
        assertTrue(engine.contains("frozenTotalsBridgeHev = null"))
        assertFalse(engine.contains("if (toApps > 0) return true"))
    }
}
