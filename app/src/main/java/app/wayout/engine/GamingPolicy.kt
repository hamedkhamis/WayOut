// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import kotlin.math.abs
import kotlin.math.ceil

/**
 * Gaming mode policy, pure and testable.
 *
 * Founded mechanism, adapted and named: WhiteGame ranks a
 * road by sequential STUN Binding replies, loss first,
 * then median latency, then jitter, with the first reply
 * treated as warm-up for latency and jitter. WayOut keeps
 * that measurement shape and rejects the rest of that
 * app's road: no game catalog, no game identification, no
 * launcher offer, no app picker, no DNS scanner and no
 * publisher-host delay dressed as an in-game delay. The label
 * here is WARP UDP quality, because Cloudflare STUN over
 * WARP is what is actually measured.
 *
 * Adaptations are stricter where WhiteGame was weak. Two
 * rounds of eight sequential requests stand, never a
 * parallel burst on a bad Iranian connection. A road is
 * only called good with at least fourteen replies of
 * sixteen, fair with at least twelve; WhiteGame could
 * recommend a road on two replies of sixteen. A least-bad
 * road can still connect, because silence from one STUN
 * target condemns nobody by itself.
 */
object GamingPolicy {

    const val ROUNDS = 2
    const val REQUESTS_PER_ROUND = 8
    const val REQUESTS = ROUNDS * REQUESTS_PER_ROUND
    const val REQUEST_SPACING_MS = 40L
    const val REQUEST_DEADLINE_MS = 600
    const val GOOD_MIN_REPLIES = 14
    const val FAIR_MIN_REPLIES = 12
    const val SCORE_FRESH_MS = 7L * 24 * 60 * 60 * 1000
    const val MAX_NETWORKS = 32
    const val MAX_SCORES_PER_NETWORK = 24

    /** Carriers in automatic search order after standing/preferred. */
    val GAMING_CARRIERS = listOf("wg", "h3-stun", "h2")

    enum class QualityWord { GOOD, FAIR, POOR, UNKNOWN }

    /**
     * One measured road. Median, jitter and p95 are -1 when
     * no post-warm-up reply stands to judge them from.
     */
    data class Quality(
        val sent: Int,
        val replies: Int,
        val medianMs: Long,
        val jitterMs: Long,
        val p95Ms: Long,
    ) {
        val lossPercent: Int
            get() = if (sent <= 0) 100 else
                ((sent - replies).coerceAtLeast(0) * 100 + sent / 2) / sent

        val word: QualityWord
            get() = when {
                replies >= GOOD_MIN_REPLIES && medianMs in 0..180 &&
                    jitterMs in 0..40 -> QualityWord.GOOD
                replies >= FAIR_MIN_REPLIES && medianMs in 0..300 &&
                    jitterMs in 0..80 -> QualityWord.FAIR
                replies > 0 -> QualityWord.POOR
                else -> QualityWord.UNKNOWN
            }

        /** A road worth keeping without exploring an alternate. */
        val keepsRoad: Boolean
            get() = word == QualityWord.GOOD || word == QualityWord.FAIR
    }

    /**
     * Summarize reply delays in request order. Null is a
     * lost request. The first reply is warm-up: it counts
     * as connectivity and against loss, never in median,
     * jitter or p95.
     */
    fun summarize(samplesMs: List<Long?>): Quality {
        val sent = samplesMs.size
        val replies = samplesMs.count { it != null }
        var warmUpSpent = false
        val judged = ArrayList<Long>()
        for (sample in samplesMs) {
            if (sample == null) continue
            if (!warmUpSpent) {
                warmUpSpent = true
            } else {
                judged.add(sample.coerceAtLeast(0L))
            }
        }
        if (judged.isEmpty()) {
            return Quality(sent, replies, -1L, -1L, -1L)
        }
        val sorted = judged.sorted()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
        }
        val jitter = if (judged.size < 2) {
            0L
        } else {
            var total = 0L
            for (i in 1 until judged.size) {
                total += abs(judged[i] - judged[i - 1])
            }
            total / (judged.size - 1)
        }
        val p95Index = (ceil(sorted.size * 0.95).toInt() - 1)
            .coerceIn(0, sorted.lastIndex)
        return Quality(sent, replies, median, jitter, sorted[p95Index])
    }

    /**
     * Loss first, then median, then jitter. An unjudged
     * median or jitter ranks last, never as zero.
     */
    val QUALITY_ORDER: Comparator<Quality> =
        compareBy<Quality> { it.sent - it.replies }
            .thenBy { if (it.medianMs < 0) Long.MAX_VALUE else it.medianMs }
            .thenBy { if (it.jitterMs < 0) Long.MAX_VALUE else it.jitterMs }
            .thenBy { if (it.p95Ms < 0) Long.MAX_VALUE else it.p95Ms }

    fun better(a: Quality, b: Quality): Boolean =
        QUALITY_ORDER.compare(a, b) < 0

    // ---------------------------------------------------------- STUN wire

    /** RFC 5389 magic cookie, the fixed middle of every message. */
    val STUN_COOKIE = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)

    /**
     * One STUN Binding request: type 0x0001, length 0,
     * cookie, and the caller's 12-byte transaction ID.
     */
    fun stunRequest(transactionId: ByteArray): ByteArray {
        require(transactionId.size == 12) { "transaction id is 12 bytes" }
        val out = ByteArray(20)
        out[0] = 0x00
        out[1] = 0x01
        out[2] = 0x00
        out[3] = 0x00
        STUN_COOKIE.copyInto(out, 4)
        transactionId.copyInto(out, 8)
        return out
    }

    /**
     * True only for a Binding success response (0x0101)
     * whose declared length fits the datagram, whose
     * cookie stands, and whose transaction ID is exactly
     * the one sent. A late reply to an earlier request, a
     * stranger's datagram, or a truncated packet never
     * counts as a reply.
     */
    fun stunReplyValid(
        packet: ByteArray,
        length: Int,
        transactionId: ByteArray,
    ): Boolean {
        if (transactionId.size != 12) return false
        if (length < 20 || length > packet.size) return false
        if (packet[0] != 0x01.toByte() || packet[1] != 0x01.toByte()) {
            return false
        }
        val declared = ((packet[2].toInt() and 0xff) shl 8) or
            (packet[3].toInt() and 0xff)
        if (declared % 4 != 0 || 20 + declared > length) return false
        for (i in STUN_COOKIE.indices) {
            if (packet[4 + i] != STUN_COOKIE[i]) return false
        }
        for (i in transactionId.indices) {
            if (packet[8 + i] != transactionId[i]) return false
        }
        return true
    }

    // ---------------------------------------------------------- SOCKS UDP

    /**
     * SOCKS5 UDP header for a domain target: reserved,
     * fragment 0, address type 3, name, port. The name is
     * resolved beyond the SOCKS road, through Xray and
     * Aether and WARP, never by the phone resolver.
     */
    fun socksUdpDomainHeader(host: String, port: Int): ByteArray {
        val name = host.toByteArray(Charsets.UTF_8)
        require(name.isNotEmpty() && name.size <= 255) { "bad host" }
        require(port in 1..65535) { "bad port" }
        val out = ByteArray(5 + name.size + 2)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = 3
        out[4] = name.size.toByte()
        name.copyInto(out, 5)
        out[5 + name.size] = (port shr 8).toByte()
        out[6 + name.size] = port.toByte()
        return out
    }

    /**
     * Offset of the payload inside a SOCKS5 UDP datagram,
     * or -1 when the header is not whole: fragment must be
     * 0, and the address type must be IPv4, domain or IPv6
     * with every byte present.
     */
    fun socksUdpPayloadOffset(packet: ByteArray, length: Int): Int {
        if (length < 4 || length > packet.size) return -1
        if (packet[0] != 0.toByte() || packet[1] != 0.toByte() ||
            packet[2] != 0.toByte()
        ) {
            return -1
        }
        val header = when (packet[3].toInt() and 0xff) {
            1 -> 4 + 4 + 2
            3 -> {
                if (length < 5) return -1
                4 + 1 + (packet[4].toInt() and 0xff) + 2
            }
            4 -> 4 + 16 + 2
            else -> return -1
        }
        return if (header <= length) header else -1
    }

    // ---------------------------------------------------------- road identity and scores

    /**
     * One WARP road's identity for learning, separated by
     * carrier, spawn family, gateway, and MASQUE SNI and
     * fingerprint where they apply. The gateway rides as a
     * hash prefix, so the score store never becomes a list
     * of endpoints beside the hashed network key.
     */
    data class Road(
        val carrier: String,
        val family: String,
        val gatewayHash: String,
        val sni: String,
        val fingerprint: String,
    ) {
        fun encode(): String =
            listOf(carrier, family, gatewayHash, sni, fingerprint)
                .joinToString("|")

        companion object {
            fun decode(text: String): Road? {
                val parts = text.split("|")
                if (parts.size != 5) return null
                if (parts[0] !in GAMING_CARRIERS) return null
                if (parts[1] !in setOf("both", "v4", "v6")) return null
                if (!parts[2].matches(Regex("[0-9a-f]{0,16}"))) return null
                if (!parts[3].matches(Regex("[a-z0-9.\\-]{0,64}"))) return null
                if (!parts[4].matches(Regex("[a-z0-9\\-]{0,32}"))) return null
                return Road(parts[0], parts[1], parts[2], parts[3], parts[4])
            }
        }
    }

    data class Score(
        val network: String,
        val road: Road,
        val quality: Quality,
        val measuredAtMs: Long,
    )

    private fun safeNetwork(network: String): Boolean =
        network.matches(Regex("[a-z]+(:[0-9a-f]{16})?"))

    /**
     * Score store as bounded tab-separated lines. A torn,
     * hand-edited or future line is skipped whole; one bad
     * line never wipes the store, and no line can grow it
     * past the network and per-network caps on decode.
     */
    fun encodeScores(scores: List<Score>): String =
        boundScores(scores).joinToString("\n") { score ->
            listOf(
                score.network,
                score.road.encode(),
                score.quality.sent.toString(),
                score.quality.replies.toString(),
                score.quality.medianMs.toString(),
                score.quality.jitterMs.toString(),
                score.quality.p95Ms.toString(),
                score.measuredAtMs.toString(),
            ).joinToString("\t")
        }

    fun decodeScores(text: String): List<Score> {
        val out = ArrayList<Score>()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split("\t")
            if (parts.size != 8) continue
            if (!safeNetwork(parts[0])) continue
            val road = Road.decode(parts[1]) ?: continue
            val sent = parts[2].toIntOrNull() ?: continue
            val replies = parts[3].toIntOrNull() ?: continue
            val median = parts[4].toLongOrNull() ?: continue
            val jitter = parts[5].toLongOrNull() ?: continue
            val p95 = parts[6].toLongOrNull() ?: continue
            val at = parts[7].toLongOrNull() ?: continue
            if (sent !in 1..REQUESTS || replies !in 0..sent) continue
            if (median !in -1..60_000 || jitter !in -1..60_000 ||
                p95 !in -1..60_000 || at < 0
            ) {
                continue
            }
            out.add(
                Score(
                    parts[0], road,
                    Quality(sent, replies, median, jitter, p95), at,
                ),
            )
        }
        return boundScores(out)
    }

    /**
     * Newest score per network and road stands; networks
     * bound at the newest [MAX_NETWORKS], roads per network
     * at the newest [MAX_SCORES_PER_NETWORK].
     */
    fun boundScores(scores: List<Score>): List<Score> {
        val newest = LinkedHashMap<Pair<String, Road>, Score>()
        for (score in scores.sortedBy { it.measuredAtMs }) {
            if (!safeNetwork(score.network)) continue
            newest[score.network to score.road] = score
        }
        val byNetwork = newest.values.groupBy { it.network }
        val keptNetworks = byNetwork.entries
            .sortedByDescending { entry ->
                entry.value.maxOf { it.measuredAtMs }
            }
            .take(MAX_NETWORKS)
        return keptNetworks.flatMap { entry ->
            entry.value.sortedByDescending { it.measuredAtMs }
                .take(MAX_SCORES_PER_NETWORK)
        }.sortedByDescending { it.measuredAtMs }
    }

    fun recordScore(scores: List<Score>, score: Score): List<Score> =
        boundScores(scores + score)

    private fun fresh(score: Score, nowMs: Long): Boolean =
        nowMs - score.measuredAtMs in 0..SCORE_FRESH_MS

    /** Best fresh measured carrier on this network, or null. */
    fun learnedWinnerCarrier(
        scores: List<Score>,
        network: String?,
        nowMs: Long,
    ): String? {
        if (network == null) return null
        return scores
            .filter { it.network == network && fresh(it, nowMs) }
            .minWithOrNull(
                compareBy<Score> { it.quality.sent - it.quality.replies }
                    .thenBy {
                        if (it.quality.medianMs < 0) Long.MAX_VALUE
                        else it.quality.medianMs
                    }
                    .thenBy {
                        if (it.quality.jitterMs < 0) Long.MAX_VALUE
                        else it.quality.jitterMs
                    },
            )
            ?.takeIf { it.quality.replies > 0 }
            ?.road?.carrier
    }

    /**
     * One alternate to explore on the next connect when the
     * freshest score on this network measured poorly: the
     * best other carrier with a fresh score, else the next
     * gaming carrier after the poor one. Null when the
     * standing evidence keeps its road.
     */
    fun exploreCarrier(
        scores: List<Score>,
        network: String?,
        nowMs: Long,
    ): String? {
        if (network == null) return null
        val mine = scores.filter { it.network == network && fresh(it, nowMs) }
        val freshest = mine.maxByOrNull { it.measuredAtMs } ?: return null
        if (freshest.quality.keepsRoad) return null
        val poorCarrier = freshest.road.carrier
        val otherBest = mine
            .filter { it.road.carrier != poorCarrier && it.quality.replies > 0 }
            .minWithOrNull(
                compareBy<Score> { it.quality.sent - it.quality.replies }
                    .thenBy {
                        if (it.quality.medianMs < 0) Long.MAX_VALUE
                        else it.quality.medianMs
                    },
            )
        if (otherBest != null) return otherBest.road.carrier
        val index = GAMING_CARRIERS.indexOf(poorCarrier)
        return GAMING_CARRIERS[(index + 1).mod(GAMING_CARRIERS.size)]
    }

    /**
     * Automatic search order: the standing road first,
     * then the preferred or learned road, then WireGuard,
     * MASQUE h3, MASQUE h2. Each carrier once. The search
     * itself runs only when the standing road measures
     * poor or unknown (user ruling 2026-12-28); a good or
     * fair road is kept with no tournament at all.
     */
    fun automaticOrder(
        standingCarrier: String?,
        preferredCarrier: String?,
        learnedCarrier: String?,
    ): List<String> {
        val order = ArrayList<String>()
        for (carrier in listOf(
            standingCarrier, preferredCarrier, learnedCarrier,
        ) + GAMING_CARRIERS) {
            if (carrier != null && carrier in GAMING_CARRIERS &&
                carrier !in order
            ) {
                order.add(carrier)
            }
        }
        return order
    }

    /** True only when the standing road earns an alternate search. */
    fun needsAlternate(quality: Quality): Boolean = !quality.keepsRoad

    /**
     * Early-stop winner over results in the order they
     * were tried: the first good or fair road stops the
     * search, so a keeping alternate is never followed by
     * more candidate starts beside live traffic. When no
     * road keeps, the least-bad road with replies stands.
     * Null when nothing replied at all.
     */
    fun automaticWinner(
        results: List<Pair<String, Quality>>,
    ): Pair<String, Quality>? =
        results.firstOrNull { it.second.keepsRoad }
            ?: results.filter { it.second.replies > 0 }
                .minWithOrNull { a, b ->
                    QUALITY_ORDER.compare(a.second, b.second)
                }

    /**
     * Automatic search never rewrites the user's preferred
     * protocol, explicit or automatic. The winner is
     * learned per network through the score store; an
     * explicit preference still leads the next connect and
     * the search only steps in again if it measures poor.
     */
    fun rewritesPreferredProtocol(): Boolean = false

    /**
     * Winner remeasure honesty. The automatic search
     * measures each alternate once, then remeasures the
     * winner before celebrating it. A remeasure that ranks
     * worse than the measurement that won is not dressed
     * as the same road: it earns one recheck. The recheck
     * stands only when it still keeps its road or still
     * beats the poor standing road the search started
     * from; a confirmed drop out of good/fair, or a road
     * no better than the standing one, restores the
     * standing road instead of reporting a winner.
     * Device log 2026-12-28: fair 16/16 replaced a road,
     * remeasured 12/16 at 25 percent loss and was still
     * reported winner with no comparison at all.
     */
    fun remeasureNeedsRecheck(
        measured: Quality,
        remeasure: Quality,
    ): Boolean = QUALITY_ORDER.compare(remeasure, measured) > 0

    fun remeasureAcceptable(
        initial: Quality,
        measured: Quality,
        remeasure: Quality,
    ): Boolean {
        if (remeasure.replies <= 0) return false
        if (measured.keepsRoad && !remeasure.keepsRoad) return false
        return better(remeasure, initial) || remeasure.keepsRoad
    }

    // ---------------------------------------------------------- selection and scope meanings

    /**
     * Gaming stands only while WARP-only is selected.
     * Selecting Automatic, a country, Saved, a subscription
     * or one config turns it off; selecting WARP-only keeps
     * the standing gaming choice whole.
     */
    fun gamingAfterSelection(selectedCode: String?, gaming: Boolean): Boolean =
        gaming && selectedCode == "WARP"

    /**
     * Background silence applies while a gaming WARP
     * session is connecting or connected. Off and failed
     * sessions owe their deferred work again.
     */
    fun backgroundPaused(
        gaming: Boolean,
        warpOnly: Boolean,
        phaseName: String,
    ): Boolean =
        gaming && warpOnly && phaseName != "OFF" && phaseName != "FAILED"
}

/**
 * Established entry endpoint history, pure and testable.
 * A rectangle is published only when an entry connection
 * is actually made and proven standing, never at
 * connecting start, during attempts or for a failed
 * candidate. Identity is entry generation plus the
 * protocol, IP and port text: re-proving the same entry
 * does not duplicate, a genuinely new entry connection
 * appends a new rectangle even to the same endpoint,
 * and earlier rectangles remain in chronological order.
 * Memory only, bounded by the session history cap.
 */
object EntryEndpointHistoryPolicy {
    data class Record(
        val entryGeneration: Int,
        val text: String,
        val atMs: Long,
    )

    fun append(
        history: List<Record>,
        record: Record,
        cap: Int,
    ): List<Record> {
        if (record.text.isBlank() || cap <= 0) return history
        val last = history.lastOrNull()
        if (last != null &&
            last.entryGeneration == record.entryGeneration &&
            last.text == record.text
        ) {
            return history
        }
        return (history + record).takeLast(cap)
    }
}

/**
 * Frozen-counter bridge verdict, pure and testable.
 * Root of the recurring false switch (device logs
 * 2026-12-16, 2026-12-19 and latest23 2026-12-28
 * 23:03 and 23:12 Tehran): active flows alone condemned
 * Zeptun. Open TCP and UDP flows stay open while idle,
 * frozen counters are ordinary quiet, and the core probe
 * bypasses the TUN, so that combination fires after
 * ordinary traffic then silence in every session.
 * Active flows are therefore never a leg. Only strong
 * expected-traffic movement, upstream bytes or published
 * core totals rising past the standing busy threshold
 * while bridge counters stand frozen, with fresh flow
 * before the freeze and the core probe answering, may
 * signal. Unreadable counters and Hev not running remain
 * the separate bridge-death road in Engine.
 */
object BridgeVerdictPolicy {
    fun frozenSuspect(
        frozenFlowFresh: Boolean,
        upstreamMoved: Boolean,
        totalsMoved: Boolean,
        activeFlows: Long,
        probeOk: Boolean,
    ): Boolean {
        // Deliberately unused: open flows prove nothing
        // about expected traffic. Named in the signature
        // so tests pin both device-log shapes.
        @Suppress("UNUSED_VARIABLE") val ignored = activeFlows
        return frozenFlowFresh && probeOk &&
            (upstreamMoved || totalsMoved)
    }

    /** Honest action wording: Hev has no bridge to switch to. */
    fun narration(bridgeIsHev: Boolean): String =
        if (bridgeIsHev) {
            "Bridge stalled"
        } else {
            "Bridge stalled, switching bridge"
        }

    /**
     * Zeptun carrying proof from counter deltas since a
     * serving-ready baseline, never cumulative counters.
     * Device log 2026-12-28 23:11 Tehran: packets to apps
     * 73, TCP opened 29, closed 29, reset 29, failed 29,
     * upstream bytes zero, and the verdict read carrying
     * because any packet back to apps counted. Those were
     * local replies and resets from the kill-switch TUN
     * window before serving stood. Local packets to apps
     * therefore prove nothing here: carrying needs
     * upstream bytes moving toward the core, or a TCP open
     * that did not fail, inside the proof window. Idle,
     * no packets from apps in the window, is not death.
     * Unreadable counters judge nothing and read carrying,
     * the standing safe road.
     */
    data class ZeptunCounters(
        val fromAppsPackets: Long,
        val toAppsPackets: Long,
        val tcpOpened: Long,
        val tcpFailed: Long,
        val upstreamRxBytes: Long,
        val upstreamTxBytes: Long,
    )

    fun zeptunCarryingSince(
        baseline: ZeptunCounters,
        now: ZeptunCounters,
    ): Boolean {
        if (baseline.fromAppsPackets < 0L || now.fromAppsPackets < 0L) {
            return true
        }
        val fromApps = now.fromAppsPackets - baseline.fromAppsPackets
        if (fromApps <= 0L) return true
        val upstream = (now.upstreamRxBytes - baseline.upstreamRxBytes) +
            (now.upstreamTxBytes - baseline.upstreamTxBytes)
        if (upstream > 0L) return true
        val opened = now.tcpOpened - baseline.tcpOpened
        val failed = now.tcpFailed - baseline.tcpFailed
        return opened > failed
    }

    /**
     * Totals leg bound to one bridge and one freeze
     * window: published core totals rising past the busy
     * threshold count only when the baseline was taken on
     * the bridge standing now. A baseline from the other
     * bridge is stale evidence from a different window
     * and must never narrate or signal against this one.
     */
    fun totalsMovedLeg(
        baselineBridgeIsHev: Boolean?,
        bridgeIsHev: Boolean,
        totalsDeltaBytes: Long,
        busyThresholdBytes: Long,
    ): Boolean =
        baselineBridgeIsHev == bridgeIsHev &&
            totalsDeltaBytes > busyThresholdBytes
}
