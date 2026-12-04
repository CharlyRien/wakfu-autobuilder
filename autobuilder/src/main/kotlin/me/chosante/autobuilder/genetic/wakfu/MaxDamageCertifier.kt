package me.chosante.autobuilder.genetic.wakfu

import com.google.ortools.sat.IntVar
import me.chosante.autobuilder.domain.DamageScenario
import me.chosante.autobuilder.domain.TargetStat
import me.chosante.autobuilder.domain.requiredItemIds
import me.chosante.autobuilder.domain.ringPairingKeys
import me.chosante.common.Characteristic
import me.chosante.common.Equipment
import me.chosante.common.ExclusiveGroup
import me.chosante.common.ItemType
import me.chosante.common.Rarity
import me.chosante.common.SECONDARY_MASTERY_CHARACTERISTICS
import me.chosante.common.Sublimation
import me.chosante.common.SublimationConditionType
import me.chosante.common.SublimationEffect
import me.chosante.common.SublimationKind
import me.chosante.common.SublimationRarity
import me.chosante.common.skills.SkillCharacteristic
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.min

// MaxDamageCertifier — the two-tier max-damage optimality certifier extracted from StatBuilder (B1 of
// docs/code-review-followups.md). The methods are StatBuilder extension functions (they read its model /
// tracker / term maps by bare name via the receiver); the Frontier / DenseDp / CertWorld DP structures are
// certifier-only. Behaviour is unchanged — this is a move, not a redesign.

/**
 * A Pareto frontier of non-dominated (DI, graw, mp) triples — all maximized. mp is the selection's ITEM movement
 * points, carried so MP-sourced DI ramps (Featherweight) can be valued PER POINT: an item set maxing mastery is
 * not the item set maxing MP, and only the frontier sees both axes at once. mp defaults to 0 so 2-D callers
 * (ring/skill cells, debug prototypes) behave exactly as before.
 *
 * B3 storage: the points are packed into ONE geometrically-grown stride-3 `LongArray` (di, graw, mp per point)
 * instead of an `ArrayList<LongArray>` of 3-long arrays — ~24 bytes/point of payload with no per-point object
 * header/reference (~56–72 bytes before), so the live DP frontier shrinks ~2.5–3× (~1 GB → ~350–400 MB at lvl
 * 245). BYTE-IDENTICAL: [add] keeps the exact previous semantics — reject if dominated, drop points the newcomer
 * dominates (order-preserving compaction), append at the end — so the point SEQUENCE every reader sees, and the
 * per-stage point counts, are unchanged (locked by the oracle + fuzz + CERT_STATS tests).
 */
internal class Frontier {
    // Packed [di0, graw0, mp0, di1, graw1, mp1, ...]; only the first [size] points are live.
    private var data = EMPTY
    var size = 0
        private set

    fun di(i: Int): Long = data[i * 3]

    fun graw(i: Int): Long = data[i * 3 + 1]

    fun mp(i: Int): Long = data[i * 3 + 2]

    /** Iterate live points as (di, graw, mp) — inline so the hot convolution loops allocate nothing. */
    inline fun forEachPoint(action: (Long, Long, Long) -> Unit) {
        for (i in 0 until size) action(di(i), graw(i), mp(i))
    }

    fun add(
        di: Long,
        graw: Long,
        mp: Long = 0L,
    ) {
        // Perf instrumentation only (WAKFU_MAX_DAMAGE_CERT_STATS): count total add() calls, the ACTUAL
        // points visited by the dominance/compaction loops (the frontier investigation's work metric — the
        // rejection loop early-exits, so entry-size would overcount), rejected adds, and the largest live
        // frontier. The flag defaults false, so an unset env var leaves these never-taken branches — no
        // behavior change and no result change.
        if (statsEnabled) {
            statsAddCalls++
            if (size > statsMaxFrontier) statsMaxFrontier = size
        }
        // dominated by an existing point? (identical to the old `for (p in pts) if (p ≥ new) return`)
        // Frontier-investigation verdict (2026-07-09, SOLVER_PERFORMANCE §7): the rejection scan averages
        // ~21 of ~96 live points; newest-first and self-organizing-transpose orders moved the scan count
        // ±2–4% and the WALL TIME NOT AT ALL — the scan is cache-friendly sequential work that is not the
        // binding cost at this size. Keep the plain forward scan.
        for (i in 0 until size) {
            if (data[i * 3] >= di && data[i * 3 + 1] >= graw && data[i * 3 + 2] >= mp) {
                if (statsEnabled) {
                    statsPointsScanned += i + 1
                    statsRejected++
                }
                return
            }
        }
        if (statsEnabled) statsPointsScanned += 2L * size // full rejection scan + the compaction scan below
        // drop every point the newcomer dominates, compacting in place — preserves the survivors' order exactly
        // as the old `pts.removeAll { new ≥ it }` did.
        var w = 0
        for (r in 0 until size) {
            val a = data[r * 3]
            val b = data[r * 3 + 1]
            val c = data[r * 3 + 2]
            if (a <= di && b <= graw && c <= mp) continue
            if (w != r) {
                data[w * 3] = a
                data[w * 3 + 1] = b
                data[w * 3 + 2] = c
            }
            w++
        }
        size = w
        // append at the end (grow geometrically)
        if ((size + 1) * 3 > data.size) data = data.copyOf(maxOf(6, data.size * 2))
        data[size * 3] = di
        data[size * 3 + 1] = graw
        data[size * 3 + 2] = mp
        size++
    }

    fun copy(): Frontier {
        if (statsEnabled) {
            statsCopies++
            statsCopiedPoints += size
        }
        val f = Frontier()
        f.data = data.copyOf()
        f.size = size
        return f
    }

    /** Materialize live points as `[di, graw, mp]` arrays — diagnostics/explain only (allocates; never on the hot path). */
    fun toArrays(): List<LongArray> = List(size) { longArrayOf(di(it), graw(it), mp(it)) }

    companion object {
        private val EMPTY = LongArray(0)

        // Perf instrumentation only. [statsEnabled] is flipped on by the exact pass when
        // WAKFU_MAX_DAMAGE_CERT_STATS=1 and stays false otherwise; [statsAddCalls] is reset per pass.
        @JvmStatic var statsEnabled = false

        @JvmStatic var statsAddCalls = 0L

        // ACTUAL points visited by the dominance/compaction loops (fast-tier investigation work metric).
        @JvmStatic var statsPointsScanned = 0L

        // add() calls rejected by the dominance scan (the newcomer was dominated).
        @JvmStatic var statsRejected = 0L

        @JvmStatic var statsMaxFrontier = 0

        // copy() calls + total points copied (the per-stage carry-forward cost — the other fast-tier suspect).
        @JvmStatic var statsCopies = 0L

        @JvmStatic var statsCopiedPoints = 0L
    }
}

/**
 * Certifier tuning seams (test-only toggles + instrumentation counters). Production never touches these;
 * tests flip [cLoopPruneEnabled] in a try/finally to A/B the exact pass's crit-step pruning against the
 * plain ascending loop (the two must be value- AND provenance-identical), and read [cPruneSkippedForTest]
 * to assert the pruning actually FIRES.
 */
internal object CertifierTuning {
    /** Exact-pass c-loop pruning (see [certifyMaxPerHitAtApPass]). On in production; tests may disable. */
    @Volatile
    var cLoopPruneEnabled = true

    /** Total crit-steps skipped by the pruning across all exact passes (thread-safe; tests reset + assert > 0). */
    val cPruneSkippedForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Cross-world exact prune ([worldPruneOrder] + `cPruneFloor`). On in production; tests / A/B harnesses may disable. */
    @Volatile
    var crossWorldPruneEnabled = true

    /** Cascade exact-first probe (see the cascade in [certifyLedger]). On in production; tests / A/B harnesses may disable. */
    @Volatile
    var exactFirstProbeEnabled = true

    /** Cells the exact-first probe confirmed WITHOUT a tier-1.5 pass (thread-safe; tests read the delta). */
    val exactFirstProbeSkippedTier15ForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Crit-steps skipped by the CROSS-WORLD floor (`cPruneFloor` of [certifyMaxPerHitAtApPass]; tests assert > 0). */
    val cPruneCrossWorldSkippedForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Tier-1.5 segment skip below the incumbent (see [certifyCellsTier15]). On in production; tests may disable. */
    @Volatile
    var tier15SegmentSkipEnabled = true

    /**
     * CERTIFIER_VERSION 48 aux schedule ([certifierAuxPlan]): bound the secondary-capped aux worlds by ONE relaxed world
     * and run their exact split only when that bound could move a cell. On in production; the equality lock disables
     * it to compare every certified value against the always-split v44 schedule.
     */
    @Volatile
    var auxRelaxedCappedEnabled = true

    /**
     * CERTIFIER_VERSION 49 MP clamp (see `mpSaturationClamp` in [certifyMaxPerHitAtApPass]): after the skill stages, MP
     * above the MP→DI ramps' saturation is collapsed. Value-exact by construction; on in production; the equality lock
     * disables it to compare every certified value (and the provenance) against the unclamped DP.
     */
    @Volatile
    var mpSaturationClampEnabled = true

    /** Frontiers the MP clamp actually rewrote (thread-safe; tests read the delta). */
    val mpClampRewritesForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /** How many times an [AuxFloor] had to run its capped split (thread-safe; tests read the delta). */
    val auxSplitComputedForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Total step-1 segments skipped by tier-1.5 across all passes (thread-safe; tests reset + assert > 0). */
    val tier15SegmentsSkippedForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /**
     * The FAST-pass harvest coordinate index — the PRODUCTION default since campaign 2 C-0
     * (plan §8.6): measured byte-identical to the reference `all cells × all crit steps` scan on the
     * real lvl-245 ledger (§7.6), fast tier −16%, total ledger −9% serial. The reference scan stays
     * reachable as an OFF seam (`WAKFU_MAX_DAMAGE_CERT_INDEXED_HARVEST=0`) for A/Bs and the
     * byte-identity lock. Flipping this default was a certifier change → CERTIFIER_VERSION 15 → 16.
     */
    @Volatile
    var indexedFastHarvestEnabled = System.getenv("WAKFU_MAX_DAMAGE_CERT_INDEXED_HARVEST") != "0"

    /**
     * §8.7 C-A screen seam: override the TIER-1 fast pass's c-grid segment step (production default
     * [FAST_C_SEGMENT_STEP] = 8). A coarser segment folds graw at a higher crit endpoint — still a
     * sound upper bound per crit step, so every downstream consumer (tier-1.5 segment-skip rows,
     * incumbent elimination) stays sound; it may merely leave more survivors. The screen decides on
     * TOTAL ledger time across incumbent regimes; flipping the default would bump CERTIFIER_VERSION.
     */
    @Volatile
    var fastCSegmentStepOverride: Int? = System.getenv("WAKFU_MAX_DAMAGE_CERT_CSTEP")?.toIntOrNull()

    /** Number of indexed `(state, AP-cell, crit-step)` coordinates actually handed to the harvest. */
    val indexedFastHarvestCoordinatesForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /**
     * CERTIFIER_VERSION 52 — the TARGET-AWARE AP-cell certificate: a ledger computed for a HARD-LEG result
     * ([StatBuilder.certifierTargetAware], set by `MaxDamageSearch.proveOptimality` / the search warm-up) also enforces
     * the request's required AP / MP / CC / RANGE rows in every pass, so it bounds the TARGETS-MET builds only — the
     * set a hard-leg badge is compared against (see the row block in [certifyMaxPerHitAtApPass]). On in production;
     * `WAKFU_MD_TARGET_AWARE=0` is the A/B kill switch (every ledger is then the target-blind one, bit for bit).
     */
    @Volatile
    var targetAwareEnabled: Boolean = System.getenv("WAKFU_MD_TARGET_AWARE") != "0"

    /** Sub-seam of [targetAwareEnabled]: the RANGE row's saturating key dimension (on unless `WAKFU_MD_TARGET_AWARE_RANGE=0`). */
    @Volatile
    var targetAwareRangeEnabled: Boolean = System.getenv("WAKFU_MD_TARGET_AWARE_RANGE") != "0"

    /** Instrument: DP states the RANGE row's suffix-reachability prune dropped (flushed once per pass; tests read the delta). */
    val targetAwareRangePrunedForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Instrument: the last pass's `rangeRowFree` / `rangeNeed` (−1 = no RANGE row enforced). Harness logging only. */
    val targetAwareRangeFreeForTest =
        java.util.concurrent.atomic
            .AtomicLong(-1)
    val targetAwareRangeNeedForTest =
        java.util.concurrent.atomic
            .AtomicLong(-1)

    /**
     * DEAD-LABEL filter (see the block of that name in [certifyMaxPerHitAtApPass]): a DP state whose AP / crit can no
     * longer reach the band the harvest reads — whatever the stages still to run add — is never created nor carried.
     * Value-, row- and provenance-identical by construction (a dead state has only dead successors and the harvest
     * skips every dead state), so it changes no certified value: only the work. `WAKFU_MD_DEAD_LABELS=0` is the A/B
     * kill switch (read once); tests / harnesses flip the seam to compare both arms in one JVM.
     */
    @Volatile
    var deadLabelFilterEnabled: Boolean = System.getenv("WAKFU_MD_DEAD_LABELS") != "0"

    /** Instrument: DP states the dead-label filter refused to create or carry (flushed once per pass; tests read the delta). */
    val deadLabelsRefusedForTest =
        java.util.concurrent.atomic
            .AtomicLong()

    /**
     * Test seam of the dead-label identity lock (null in production). Exact pass only: called once per crit step it runs,
     * with `(apTarget, c, that step's harvested maximum)` — the per-crit-step row the two arms must agree on.
     */
    @Volatile
    var exactPerCObserverForTest: ((Int, Int, Long) -> Unit)? = null

    /**
     * Test seam of the dead-label identity lock (null in production): when set, replaces the [certifyLedger] call of the
     * `certifyLedgerForTest` seam, handing the certificate's own [StatBuilder] to a test that drives the passes itself.
     */
    @Volatile
    var ledgerHookForTest: (StatBuilder.(DamageScenario, LongArray, Long) -> CertLedger)? = null
}

/**
 * The widest `target − free` RANGE gap the target-aware certificate tracks as a key dimension ([CertifierTuning
 * .targetAwareRangeEnabled]). A wider need leaves the RANGE row un-enforced — sound: the bound is then target-blind on
 * range, as before v52.
 */
internal const val TARGET_AWARE_RANGE_MAX_NEED = 6

/** The required-target rows the target-aware certificate enforces (v52). Every other row stays unmodeled (HP, resistances…). */
internal val TARGET_AWARE_ROW_STATS: Set<Characteristic> =
    setOf(Characteristic.ACTION_POINT, Characteristic.MOVEMENT_POINT, Characteristic.CRITICAL_HIT, Characteristic.RANGE)

/**
 * Whether a HARD-LEG result of a request with these [targetStats] is certified by the TARGET-AWARE ledger (v52): the seam
 * is on and the request carries at least one positive row of [TARGET_AWARE_ROW_STATS]. False ⇒ the target-blind ledger
 * AND its cache key — so a request without such a row (the free request included) gets exactly the target-blind ledger. The single
 * predicate behind `MaxDamageSearch.proveOptimality`'s flag and the search warm-up's, so the two always share a cache entry.
 */
internal fun targetAwareLedgerApplies(targetStats: Collection<TargetStat>): Boolean =
    CertifierTuning.targetAwareEnabled && targetStats.any { it.target > 0 && it.characteristic in TARGET_AWARE_ROW_STATS }

/**
 * Direct AP-cell index for one FAST-pass DP state's pre-sub AP coordinate.
 *
 * Returned pairs are packed as `[cell0, minimumGapSubs0, cell1, minimumGapSubs1, ...]`, in the same
 * ascending-cell order as the reference scan. Cells outside the exact arithmetic band, or whose AP
 * gap cannot be covered by the available pure-AP budget, are omitted. This helper is internal so a
 * focused exhaustive test can lock the indexed enumeration byte-for-byte against the reference loop.
 */
internal fun indexedFastHarvestApCoordinates(
    stateAp: Int,
    cellCount: Int,
    apConst: Long,
    minSubAp: Int,
    maxSubAp: Int,
    apPlusSorted: List<Long>,
    apMinusSorted: List<Long>,
): IntArray {
    if (cellCount <= 0) return IntArray(0)
    val first = maxOf(0L, apConst + stateAp + minSubAp).coerceAtMost(cellCount.toLong())
    val last = minOf(cellCount.toLong() - 1L, apConst + stateAp + maxSubAp)
    if (first > last) return IntArray(0)

    val packed = IntArray(((last - first + 1L) * 2L).toInt())
    var size = 0
    for (cellLong in first..last) {
        val gap = cellLong - apConst - stateAp
        val cover =
            if (gap >= 0L) {
                minimumBudgetUnitsToCover(gap, apPlusSorted)
            } else {
                minimumBudgetUnitsToCover(-gap, apMinusSorted)
            }
        if (cover == Int.MAX_VALUE) continue
        packed[size++] = cellLong.toInt()
        packed[size++] = cover
    }
    return if (size == packed.size) packed else packed.copyOf(size)
}

/**
 * Direct crit-step index for one FAST-pass DP state's pre-sub crit coordinate within one c segment.
 * The packed output is `[c0, minimumGapSubs0, ...]` in the reference loop's ascending-c order.
 * `c == 0` deliberately keeps its special clamp band and zero gap charge.
 */
internal fun indexedFastHarvestCritCoordinates(
    stateCrit: Int,
    cLow: Int,
    cHigh: Int,
    critConst: Long,
    critOff: Int,
    maxSubCrit: Long,
    csWorldCrit: Long,
    forcedStartCritTotal: Long,
    critBudgetSortedForCharge: List<Long>,
): IntArray {
    if (cLow > cHigh) return IntArray(0)
    val zeroIncluded =
        cLow <= 0 &&
            cHigh >= 0 &&
            stateCrit >= -critOff &&
            stateCrit <= -critConst
    val firstPositive = maxOf(cLow.toLong(), 1L, stateCrit + critConst)
    val lastPositive = minOf(cHigh.toLong(), stateCrit + critConst + maxSubCrit)
    val positiveCount = if (firstPositive <= lastPositive) (lastPositive - firstPositive + 1L).toInt() else 0
    val packed = IntArray(2 * (positiveCount + if (zeroIncluded) 1 else 0))
    var size = 0
    if (zeroIncluded) {
        packed[size++] = 0
        packed[size++] = 0
    }
    if (positiveCount > 0) {
        for (cLong in firstPositive..lastPositive) {
            val gap = cLong - critConst - stateCrit - csWorldCrit - forcedStartCritTotal
            val cover = minimumBudgetUnitsToCover(gap, critBudgetSortedForCharge)
            if (cover == Int.MAX_VALUE) continue
            packed[size++] = cLong.toInt()
            packed[size++] = cover
        }
    }
    return if (size == packed.size) packed else packed.copyOf(size)
}

private fun minimumBudgetUnitsToCover(
    gap: Long,
    sortedDesc: List<Long>,
): Int {
    if (gap <= 0L) return 0
    var covered = 0L
    for ((index, value) in sortedDesc.withIndex()) {
        covered += value
        if (covered >= gap) return index + 1
    }
    return Int.MAX_VALUE
}

/**
 * Dense DP state store for the exact certifier: the packed state key (see `key(...)`) is already a
 * mixed-radix index into the box `apDim × critDim × 2 × 2 × (subCap+1)`, so it addresses a flat
 * `Frontier?` array directly — no hashing, no `Long` boxing. Occupied slots are tracked in a
 * geometrically-grown `liveKeys` list so iteration and `clear()` touch only live entries (the box is
 * mostly empty). Two instances are double-buffered per pass (allocated once, sized for the largest
 * crit step) and swapped each DP stage, so no per-stage allocation happens at all.
 */
internal class DenseDp(
    cap: Int,
) {
    @JvmField val slots = arrayOfNulls<Frontier>(cap)

    @JvmField var liveKeys = IntArray(64)

    @JvmField var liveCount = 0

    /** Empty the store, touching only the slots that were actually written. */
    fun clear() {
        for (i in 0 until liveCount) slots[liveKeys[i]] = null
        liveCount = 0
    }

    fun get(k: Int): Frontier? = slots[k]

    fun getOrPut(k: Int): Frontier {
        val existing = slots[k]
        if (existing != null) return existing
        val f = Frontier()
        slots[k] = f
        if (liveCount == liveKeys.size) liveKeys = liveKeys.copyOf(liveKeys.size * 2)
        liveKeys[liveCount++] = k
        return f
    }

    /** Assign a frontier to a slot (the carry-forward "skip this stage" option). Registers first touch. */
    fun put(
        k: Int,
        f: Frontier,
    ) {
        if (slots[k] == null) {
            if (liveCount == liveKeys.size) liveKeys = liveKeys.copyOf(liveKeys.size * 2)
            liveKeys[liveCount++] = k
        }
        slots[k] = f
    }
}

/**
 * [fr] with every point's mp rewritten as `min(mp, clamp)` — the v49 MP saturation clamp (`mpSaturationClamp` in
 * [certifyMaxPerHitAtApPass]). Returns [fr] itself when no point exceeds [clamp] (already a Pareto set, and no stage
 * mutates the frontiers it reads), else a fresh frontier re-adding the clamped points, so the points that only
 * differed in MP beyond the clamp now dominate each other.
 */
internal fun clampFrontierMp(
    fr: Frontier,
    clamp: Long,
): Frontier {
    var over = false
    fr.forEachPoint { _, _, mp -> if (mp > clamp) over = true }
    if (!over) return fr
    CertifierTuning.mpClampRewritesForTest.incrementAndGet()
    val out = Frontier()
    fr.forEachPoint { di, graw, mp -> out.add(di, graw, minOf(mp, clamp)) }
    return out
}

/**
 * EXACT certifier (stage 1: subs + crit step-1 + (DI,graw) frontier; weapons as separate slots ⇒ SOUND
 * upper bound, slightly loose pending the weapon/rarity tightening). Returns the exact-or-over max perHit
 * = max D·Graw over builds with total AP == [apTarget]. Long.MAX_VALUE ⇒ cannot certify this scenario
 * (percent skills present) — caller falls back to CP-SAT. Single-element only.
 */
internal fun StatBuilder.certifyMaxPerHitAtAp(
    scenario: DamageScenario,
    apTarget: Int,
    // E8 item A (perf): when non-null (size ≥ 2), receives `[worldIndex, winningC]` of the argmax world — the
    // provenance the E8 fast-path later replays as a single explain pass. Untouched on a bail (MAX_VALUE return);
    // no effect on the returned value. Ties resolve to the FIRST (lowest-index) argmax world (deterministic).
    provOut: IntArray? = null,
    // Two-tier speed: tier-1.5's per-(world-index) per-crit-step harvest rows for THIS cell (indices align
    // with [certifierWorlds]; null row / null array ⇒ that world's exact c-loop runs unpruned).
    ubByWorld: Array<LongArray?>? = null,
    // False ⇒ the NORMAL worlds only: the caller ([certifyLedger], v48) applies the aux floor itself, at the end.
    applyAux: Boolean = true,
    // World index → `[value, winningC]` of an exact pass ALREADY run in full for this cell (the cascade's exact-first
    // probe): reused instead of re-run. It must be that world's unpruned-equivalent result (no cross-world floor).
    presolved: Map<Int, LongArray>? = null,
): Long {
    // The world split (conversion / Critical-Secret / weapon-axis) lives in [certifierWorlds] — the
    // single source of truth shared with the fast pass, the parallel exact tier and the provenance
    // path. Exact `max` over worlds; ANY world bail bails the cell (the bail conditions are
    // per-scenario shapes, not per-cell).
    val worlds = certifierWorlds(scenario) ?: return Long.MAX_VALUE
    var best = 0L
    var bestWorld = -1
    var bestC = -1
    // Cross-world prune: with tier-1.5 rows, run the worlds by DESCENDING bound so the likely winner sets [best] first;
    // every later world then skips the crit steps its row puts below [best] ([cPruneFloor]). Value and provenance are
    // order-independent: ties still resolve to the lowest-index argmax world (the update below), and a world that can
    // reach the cell max is never pruned below it. Without rows the order is the plain ascending one.
    val worldTimingEnabled = System.getenv("WAKFU_MAX_DAMAGE_CERT_TIMING") == "1"
    // Presolved worlds first: their values seed the cross-world floor for free.
    val order = presolved.orEmpty().keys.sorted() + worldPruneOrder(worlds.size, ubByWorld).filter { presolved?.containsKey(it) != true }
    for (wi in order) {
        val w = worlds[wi]
        val tw = if (worldTimingEnabled) System.nanoTime() else 0L
        val cOut = if (provOut != null) IntArray(1) { -1 } else null
        val ub = ubByWorld?.getOrNull(wi)
        val known = presolved?.get(wi)
        if (known != null) cOut?.set(0, known[1].toInt())
        val v =
            known?.get(0) ?: certifyMaxPerHitAtApPass(
                scenario,
                apTarget,
                convTaken = w.conv,
                critSecret = w.cs,
                critSecretExcluded = w.csExcluded,
                weaponsRestricted = w.wr,
                requirementBundle = w.bundle,
                winningCOut = cOut,
                cPruneUbIn = ub,
                cPruneFloor = if (ub != null && bestWorld != -1 && CertifierTuning.crossWorldPruneEnabled) ({ best }) else null
            )
        if (worldTimingEnabled) {
            System.err.println("CERT_EXACT_WORLD_TIMING cell=$apTarget world=$wi/${worlds.size} value=$v ms=${(System.nanoTime() - tw) / 1_000_000}")
        }
        if (v == Long.MAX_VALUE) return Long.MAX_VALUE
        if (bestWorld == -1 || v > best || (v == best && wi < bestWorld)) {
            best = v
            bestWorld = wi
            bestC = cOut?.get(0) ?: -1
        }
    }
    // v44: the builds the normal worlds drop are bounded by the aux worlds' fast tier ([certifierAuxFloor]).
    val floored = if (applyAux) floorAux(best, certifierAuxFloor(scenario, apTarget + 1), apTarget, threads = 1) else best
    if (floored == Long.MAX_VALUE) return Long.MAX_VALUE
    provOut?.let {
        it[0] = bestWorld
        it[1] = bestC
    }
    return floored
}

/**
 * The order the exact tier runs one cell's worlds in: worlds WITHOUT a tier-1.5 row first (nothing can prune them, and
 * their value seeds the cross-world floor), then by descending row maximum (the likeliest winner first), index order on
 * ties. Without rows: plain ascending index order.
 */
internal fun worldPruneOrder(
    worldCount: Int,
    ubByWorld: Array<LongArray?>?,
): List<Int> {
    if (ubByWorld == null || !CertifierTuning.cLoopPruneEnabled || !CertifierTuning.crossWorldPruneEnabled) return (0 until worldCount).toList()

    fun rowMax(wi: Int): Long = ubByWorld.getOrNull(wi)?.maxOrNull() ?: Long.MAX_VALUE
    return (0 until worldCount).sortedWith(compareByDescending<Int> { rowMax(it) }.thenBy { it })
}

/**
 * The cascade's exact-first probe (see [certifyLedger]): the full exact pass of [cell]'s most promising world — first in
 * [worldPruneOrder] over [rows] — pruned by its own row only. Returns `worldIndex to [value, winningC]`, or null on a bail
 * (unsupported shape or cancellation: the caller then takes the plain path, which bails or cancels the same way).
 */
internal fun StatBuilder.probeTopWorld(
    scenario: DamageScenario,
    cell: Int,
    rows: Array<LongArray?>,
): Pair<Int, LongArray>? {
    val worlds = certifierWorlds(scenario) ?: return null
    val wi = worldPruneOrder(worlds.size, rows).firstOrNull() ?: return null
    val w = worlds[wi]
    val cOut = IntArray(1) { -1 }
    val tw = System.nanoTime()
    val v =
        certifyMaxPerHitAtApPass(
            scenario,
            cell,
            convTaken = w.conv,
            critSecret = w.cs,
            critSecretExcluded = w.csExcluded,
            weaponsRestricted = w.wr,
            requirementBundle = w.bundle,
            winningCOut = cOut,
            cPruneUbIn = rows.getOrNull(wi)
        )
    if (System.getenv("WAKFU_MAX_DAMAGE_CERT_TIMING") == "1") {
        System.err.println("CERT_PROBE cell=$cell world=$wi/${worlds.size} value=$v c=${cOut[0]} ms=${(System.nanoTime() - tw) / 1_000_000}")
    }
    if (v == Long.MAX_VALUE) return null
    return wi to longArrayOf(v, cOut[0].toLong())
}

/**
 * One certifier "world": a force-taken CONVERSION / CRITICAL_SECRET split and a weapon-axis
 * restriction. See [certifyMaxPerHitAtAp] for what each split covers. [secondaryCapped] / [assumed]
 * only ever appear on the AUX worlds of [certifierAuxWorlds] (CERTIFIER_VERSION 44); [weaponsRelaxed] /
 * [freeCredit] only on the RELAXED capped aux world of [certifierAuxPlan] (CERTIFIER_VERSION 48).
 */
internal class CertWorld(
    val conv: Sublimation?,
    val cs: Sublimation?,
    val csExcluded: Sublimation?,
    val wr: Boolean,
    val secondaryCapped: Boolean = false,
    val assumed: Sublimation? = null,
    val weaponsRelaxed: Boolean = false,
    val freeCredit: List<Sublimation> = emptyList(),
    // v57 REQUIRES split ([requirementBundleSplit]): null = no split (a requiring item rides its own slot fused with what
    // it needs — an over-count of the slot the required item takes); false = the builds wearing NO requiring item (those
    // items removed); true = the builds wearing one: the one-handed requiring item and its ring are ONE ring-stage entry
    // (so the ring slot it takes is counted exactly), the weapon slot keeps off-hands only (no other one- or two-hander).
    val bundle: Boolean? = null,
) {
    fun withBundle(bundle: Boolean) = CertWorld(conv, cs, csExcluded, wr, secondaryCapped, assumed, weaponsRelaxed, freeCredit, bundle)
}

/**
 * v57: whether the certifier worlds split on the item REQUIRES conditions ([CertWorld.bundle]) — every requiring item of
 * the pool is a one-handed weapon needing exactly one ring of the pool (the four nation swords and their EPIC rings, the
 * only REQUIRES in the data). Any other shape keeps the unsplit fused options (sound, one slot looser).
 */
internal fun StatBuilder.requirementBundleSplit(): Boolean {
    val requiring = allEquips.filter { it.requiredItemIds.isNotEmpty() }
    if (requiring.isEmpty()) return false
    val byId = allEquips.associateBy { it.equipmentId }
    return requiring.all { item ->
        item.itemType == ItemType.ONE_HANDED_WEAPONS && item.requiredItemIds.size == 1 && byId[item.requiredItemIds.single()]?.itemType == ItemType.RING
    }
}

/** [this] worlds, each split into its no-requiring-item and its bundle half when [split] (see [CertWorld.bundle]). */
private fun List<CertWorld>.splitOnRequirements(split: Boolean): List<CertWorld> = if (!split) this else flatMap { listOf(it.withBundle(false), it.withBundle(true)) }

/**
 * A choosable sub the normal certifier worlds DROP because its condition — `each secondary mastery ≤ 0` (the
 * Neutralité family: Neutrality III, Ambition III, Inflexibility II, …) — caps the very masteries the scenario sums
 * into M. Dropping it is only sound because the secondary-capped AUX world ([certifierAuxWorlds]) covers every build
 * on which it is active (CERTIFIER_VERSION 44 — before that the drop was unguarded and under-counted a build whose
 * optimum carries it). Shared by the pass's `structurallyDropped` and the aux-world enumeration so they cannot drift.
 */
internal fun isSecondaryCapDroppedSub(
    sub: Sublimation,
    scenario: DamageScenario,
): Boolean {
    val cond = sub.condition ?: return false
    return cond.type == SublimationConditionType.SECONDARY_MASTERIES_AT_MOST &&
        (cond.value ?: 0) <= 0 &&
        scenarioMasteryStats(scenario).any { it in SECONDARY_MASTERY_CHARACTERISTICS }
}

/**
 * A choosable EPIC/RELIC `BLOCK_AT_LEAST` sub (Mesure: +10 DI +10 crit if block ≥ 40). Block is not a certifier axis,
 * and Mesure mixes DI with crit — a shape the optional sub stages cannot carry — so the normal worlds DROP it and an
 * AUX world force-takes it with the condition assumed satisfiable ([certifierAuxWorlds], CERTIFIER_VERSION 44; before,
 * the drop was unguarded — an under-count whenever the optimum carries it). NORMAL block subs stay in the pools,
 * credited unconditionally (sound over-count).
 */
internal fun isBlockWorldSub(sub: Sublimation): Boolean = sub.condition?.type == SublimationConditionType.BLOCK_AT_LEAST && sub.rarity != SublimationRarity.NORMAL

/**
 * The certifier world enumeration — the SINGLE source of truth consumed by [certifyMaxPerHitAtAp]
 * (serial exact), [certifyAllCellsFast] (fast tier), [exactForCells] (parallel exact tier) and
 * [certifyExplainAtAp] (provenance). Returns `null` when the sub shape is unsupported, so every
 * caller bails to CP-SAT identically. The splits:
 *
 * - CONVERSION (Unraveling): a TWO-WORLD max — NOT taken (its `moved` terms dropped; also covers
 *   taken-but-moved-0 builds, whose stats equal their not-taken twin's with strictly less sub
 *   capacity) vs FORCE-taken (conversion applied analytically to every PRE-SUB critical-mastery
 *   source — base + items + runes + skills, matching [preSubStat]). Only the single known shape is
 *   supported (one conversion sub, MASTERY_CRITICAL → a mastery folding into the scenario element,
 *   percent ≤ 100); anything else bails.
 * - CRITICAL_MASTERY_AT_MOST ≤ 0 (Critical Secret, +30% crit iff the sheet has NO crit mastery):
 *   crediting its crit in the shared budget would let a state bank the +30 crit AND thousands of
 *   critM in graw — contradictory. World C force-takes it: every PRE-COMBAT critM source zeroed,
 *   its crit joins the budget, and (EPIC) it consumes the epic-sub slot; the other worlds exclude
 *   it from the budget ([CertWorld.csExcluded]) — sound because world C covers its takers. Only the
 *   single-EPIC-sub shape is split; other shapes keep it in the budget (sound, just looser).
 * - NO_OFFHAND_OR_TWO_HANDED (Light Weapons Expert II): splits the WEAPON axis. World W
 *   ([CertWorld.wr]) force-allows those subs but limits the weapon slot to {empty, one-handed};
 *   the normal worlds exclude the subs but keep weapons free. Orthogonal to the epic splits, so it
 *   doubles each world.
 */
internal fun StatBuilder.certifierWorlds(scenario: DamageScenario): List<CertWorld>? {
    val f = certifierWorldFacts(scenario) ?: return null
    val worlds = mutableListOf<CertWorld>()
    for (wr in f.weaponWorlds) {
        worlds += CertWorld(null, null, f.csExcluded, wr)
        // A special's ACTIVE world is impossible when the OTHER special is forced (both-EPIC — the
        // forced one holds the shared epic slot) or a forced plain sub holds its rarity slot.
        if (f.convSub != null && f.forcedCs == null && f.specialAllowed(f.convSub)) worlds += CertWorld(f.convSub, null, f.csExcluded, wr)
        if (f.critSecretSub != null && f.forcedConv == null && f.specialAllowed(f.critSecretSub)) worlds += CertWorld(null, f.critSecretSub, null, wr)
    }
    return worlds.splitOnRequirements(requirementBundleSplit())
}

/**
 * CERTIFIER_VERSION 44 — the AUX worlds: the builds the normal [certifierWorlds] deliberately DROP from their pools
 * (the pass's `structurallyDropped`), each covered by a world of its own so the drop stays sound:
 *
 * - SECONDARY-CAPPED (N): every build on which a Neutralité-family sub ([isSecondaryCapDroppedSub]) is ACTIVE has EACH
 *   of its first-turn secondary masteries ≤ 0, hence their SUM ≤ 0. World N keeps those subs and re-values every
 *   mastery source under that sum budget (see `secondaryCapped` in [certifyMaxPerHitAtApPass]) — a sound relaxation of
 *   the per-stat rule whatever the items' signed secondary lines. A taken CONVERSION has its own variant, N×U (v63): the moved
 *   critical mastery leaves the first-turn read, so the budget no longer holds it. Critical Secret does too (its EPIC slot) ⇒ N, N×U and N×C.
 * - BLOCK-ASSUMED (M): the EPIC block sub ([isBlockWorldSub], Mesure) force-taken with its untracked block
 *   condition assumed satisfiable. It holds the single epic sub slot, so no conversion / Critical-Secret special
 *   coexists (both EPIC); combined with N as N×M.
 *
 * Every variant keeps the weapon split. Aux worlds run at the FAST tier only ([certifierAuxFloor]): their bound floors
 * every tier's per-cell value, so they never pay the tier-1.5 / exact passes (sound — fast ≥ exact per world). Empty
 * when the shape has neither family; null (bail, sound) for a shape the split cannot honor (more than one EPIC/RELIC
 * block sub, a RELIC one, a block sub next to a non-EPIC conversion special, or an unsupported normal-world shape).
 */
internal fun StatBuilder.certifierAuxWorlds(scenario: DamageScenario): List<CertWorld>? {
    val f = certifierWorldFacts(scenario) ?: return null
    val secondaryCapSubs = subModel.subVars.keys.filter { it !in subModel.forced && isSecondaryCapDroppedSub(it, scenario) }
    val blockSubs = subModel.subVars.keys.filter { it !in subModel.forced && isBlockWorldSub(it) }
    if (secondaryCapSubs.isEmpty() && blockSubs.isEmpty()) return emptyList()
    // Only ONE block sub, and an EPIC one (Mesure): it then shares the single epic slot with the conversion / Critical
    // Secret specials, so no M world needs a special variant. A RELIC (or a second) block sub would — bail instead.
    if (blockSubs.size > 1 || blockSubs.any { it.rarity != SublimationRarity.EPIC }) return null
    if (blockSubs.isNotEmpty() && listOfNotNull(f.convSub, f.critSecretSub).any { it.rarity != SublimationRarity.EPIC }) return null
    // A block sub whose rarity slot is pinned by a FORCED special / plain sub can never be socketed — no world needed.
    val assumable =
        blockSubs.filter { m ->
            f.specialAllowed(m) && f.forcedConv?.rarity != m.rarity && f.forcedCs?.rarity != m.rarity
        }
    val worlds = mutableListOf<CertWorld>()
    for (wr in f.weaponWorlds) {
        for (m in listOf<Sublimation?>(null) + assumable) {
            if (m != null) worlds += CertWorld(null, null, f.critSecretSub, wr, secondaryCapped = false, assumed = m)
            if (secondaryCapSubs.isNotEmpty()) {
                worlds += CertWorld(null, null, f.critSecretSub, wr, secondaryCapped = true, assumed = m)
                if (m == null && f.critSecretSub != null && f.forcedConv == null && f.specialAllowed(f.critSecretSub)) {
                    worlds += CertWorld(null, f.critSecretSub, null, wr, secondaryCapped = true)
                }
                if (m == null && f.convSub != null && f.forcedCs == null && f.specialAllowed(f.convSub) && f.convSub.conversionFeedsFirstTurn(subModel.characterLevel)) {
                    worlds += CertWorld(f.convSub, null, f.critSecretSub, wr, secondaryCapped = true)
                }
            }
        }
    }
    // The relaxed capped world of [certifierAuxPlan] stays unsplit: it only decides whether this split runs.
    return worlds.splitOnRequirements(requirementBundleSplit())
}

/**
 * CERTIFIER_VERSION 48 — the aux-world SCHEDULE. The exact aux worlds ([certifierAuxWorlds]) run as extra fast passes,
 * serially while a search runs. The SECONDARY-CAPPED ones without a conversion (N, N×C, N×M × the weapon split — 6 of the 8 such worlds on the default
 * catalog) sit far below the normal worlds on real shapes (~30 % at levels 110 / 245), so ONE relaxed world
 * ([relaxedCapped]) bounds them all: the secondary-capped valuation, the weapon split relaxed (the NO_OFFHAND subs
 * allowed AND a free weapon slot), the specials those worlds force (Critical Secret, the block sub) credited as free
 * constants with no slot, Critical Secret kept out of the budget exactly as in N. Every DP path of every capped world
 * exists in it with a ≥ value, so `capped split ≤ relaxed` per cell, and [AuxFloor.floor] only runs the split
 * ([cappedSplit]) when the relaxed bound could raise a value. [eager] keeps the block-assumed M worlds exact: they sit
 * within a few % of the normal worlds, where a relaxation would bind.
 */
internal class AuxPlan(
    val eager: List<CertWorld>,
    val relaxedCapped: CertWorld?,
    val cappedSplit: List<CertWorld>,
)

internal fun StatBuilder.certifierAuxPlan(scenario: DamageScenario): AuxPlan? {
    val exact = certifierAuxWorlds(scenario) ?: return null
    // N×U stays eager: the relaxed world's budget charges critical mastery and the off-scenario secondaries, which N×U's does not,
    // so it does not bound N×U.
    val capped = exact.filter { it.secondaryCapped && it.conv == null }
    if (capped.isEmpty() || !CertifierTuning.auxRelaxedCappedEnabled) return AuxPlan(exact, null, emptyList())
    val f = certifierWorldFacts(scenario) ?: return null
    // The specials the capped worlds force-take: Critical Secret (N×C) and the block sub (N×M).
    val freeCredit = (capped.mapNotNull { it.cs } + capped.mapNotNull { it.assumed }).distinct()
    // A FORCED special is already credited (or inert) through the forced machinery — keep the exact split there.
    if (freeCredit.any { it in subModel.forced }) return AuxPlan(exact, null, emptyList())
    val relaxed =
        CertWorld(
            null,
            null,
            f.critSecretSub,
            wr = false,
            secondaryCapped = true,
            weaponsRelaxed = f.weaponWorlds.size > 1,
            freeCredit = freeCredit
        )
    return AuxPlan(exact.filterNot { it.secondaryCapped && it.conv == null }, relaxed, capped)
}

/**
 * The aux worlds' FAST-tier per-cell floor (raw maxPerHit units), built once per (scenario, cell count) by
 * [certifierAuxFloor] and cached on the StatBuilder. [floor] returns EXACTLY the CERTIFIER_VERSION 44 floor —
 * `max(value, every exact aux world)` — but runs the capped split only when the relaxed bound exceeds the value it
 * would floor: below it, `split ≤ relaxed ≤ value` leaves the value unchanged. `Long.MAX_VALUE` stays a bail on every
 * side (a bailed relaxed world simply defers every cell to the split).
 */
internal class AuxFloor(
    private val eager: LongArray?,
    private val relaxed: LongArray?,
    private val computeSplit: ((Int) -> LongArray)?,
) {
    private var splitValues: LongArray? = null

    fun floor(
        value: Long,
        cell: Int,
        threads: Int,
    ): Long {
        if (value == Long.MAX_VALUE) return value
        var v = value
        if (eager != null) {
            val e = eager.getOrElse(cell) { Long.MAX_VALUE }
            if (e == Long.MAX_VALUE) return Long.MAX_VALUE
            v = maxOf(v, e)
        }
        if (relaxed != null && relaxed.getOrElse(cell) { Long.MAX_VALUE } > v) {
            val s = split(threads).getOrElse(cell) { Long.MAX_VALUE }
            if (s == Long.MAX_VALUE) return Long.MAX_VALUE
            v = maxOf(v, s)
        }
        return v
    }

    /** The capped split's per-cell max — computed at most once, on first need (thread-safe). */
    private fun split(threads: Int): LongArray =
        synchronized(this) {
            splitValues ?: checkNotNull(computeSplit)(threads).also {
                splitValues = it
                CertifierTuning.auxSplitComputedForTest.incrementAndGet()
            }
        }

    /** Test / diagnostics: the exact aux floor alone (eager worlds + the capped split), forcing the split. */
    internal fun exactForTest(threads: Int): LongArray {
        val s = if (relaxed != null) split(threads) else null
        val size = maxOf(eager?.size ?: 0, s?.size ?: 0)
        return LongArray(size) { a ->
            val e = eager?.getOrElse(a) { Long.MAX_VALUE } ?: 0L
            val sv = s?.getOrElse(a) { Long.MAX_VALUE } ?: 0L
            if (e == Long.MAX_VALUE || sv == Long.MAX_VALUE) Long.MAX_VALUE else maxOf(e, sv)
        }
    }

    /** Test: the relaxed capped world's values and the capped split's (forcing it); null without a relaxed world. */
    internal fun relaxedVsSplitForTest(threads: Int): Pair<LongArray, LongArray>? = relaxed?.let { it to split(threads) }
}

/**
 * Runs [worlds] through [run] (one world's fast pass, null ⇒ it bailed): the first alone when [warmFirst] (it may populate
 * lazy caches the others read), then — re-reading [threads] before every world, so a warm-up whose search ends midway
 * fans out at once — serially or as one parallel batch. A bail short-circuits the serial path (the caller bails).
 */
private fun runAuxWorlds(
    worlds: List<CertWorld>,
    threads: () -> Int,
    warmFirst: Boolean,
    run: (CertWorld) -> LongArray?,
): List<LongArray?> {
    val outs = ArrayList<LongArray?>(worlds.size)
    var next = 0
    if (warmFirst && worlds.isNotEmpty()) {
        outs += run(worlds[0])
        next = 1
    }
    while (next < worlds.size && outs.none { it == null }) {
        val t = threads()
        if (t <= 1) {
            outs += run(worlds[next])
            next++
        } else {
            val remaining = worlds.subList(next, worlds.size)
            val pool = Executors.newFixedThreadPool(min(t, remaining.size))
            try {
                outs += pool.invokeAll(remaining.map { w -> Callable { run(w) } }).map { it.get() }
            } finally {
                pool.shutdown()
            }
            next = worlds.size
        }
    }
    while (outs.size < worlds.size) outs += null
    return outs
}

/**
 * The aux floor ([AuxFloor]) of this shape — computed ONCE per (scenario, cell count) and cached on this StatBuilder.
 * Every certificate tier floors its per-cell value at it (fast: max with the normal worlds; tier-1.5 / exact: max with
 * their own normal-world value), so a build the normal worlds drop is always covered, while the aux worlds never pay
 * the tier-1.5 / exact passes. Null ⇒ the shape has no aux world. An unsupported aux shape ⇒ a floor that bails every
 * cell (the whole shape bails, like any world). [threads] is re-read before every world (see [runAuxWorlds]). The cell
 * count is canonicalized to the rotation-AP table size so every tier shares one compute.
 */
internal fun StatBuilder.certifierAuxFloor(
    scenario: DamageScenario,
    cellCount: Int,
    threads: () -> Int = { 1 },
): AuxFloor? {
    val cells = maxOf(cellCount, MAX_ROTATION_AP.toInt() + 1)
    val key = scenario to cells
    synchronized(certifierAuxFloorCache) {
        if (key in certifierAuxFloorCache) return certifierAuxFloorCache[key]
        val plan = certifierAuxPlan(scenario)
        val floor: AuxFloor? =
            when {
                plan == null -> AuxFloor(LongArray(cells) { Long.MAX_VALUE }, null, null)
                plan.eager.isEmpty() && plan.relaxedCapped == null -> null
                else -> {
                    // Warm the category cache single-threaded before any parallel world reads it.
                    if (plan.relaxedCapped != null || plan.eager.any { it.secondaryCapped }) damageMasteryCategories(scenario)

                    fun runAux(w: CertWorld): LongArray? {
                        val out = LongArray(cells) { 0L }
                        val r =
                            certifyMaxPerHitAtApPass(
                                scenario,
                                cells - 1,
                                convTaken = w.conv,
                                critSecret = w.cs,
                                critSecretExcluded = w.csExcluded,
                                weaponsRestricted = w.wr,
                                requirementBundle = w.bundle,
                                secondaryCapped = w.secondaryCapped,
                                assumedSub = w.assumed,
                                weaponsRelaxed = w.weaponsRelaxed,
                                freeCreditSubs = w.freeCredit,
                                fastAllCellsOut = out,
                                fastCellCount = cells,
                                fastCSegmentStep = CertifierTuning.fastCSegmentStepOverride ?: FAST_C_SEGMENT_STEP
                            )
                        return if (r == Long.MAX_VALUE) null else out
                    }

                    fun maxOrBail(outs: List<LongArray?>): LongArray =
                        if (outs.any { it == null }) LongArray(cells) { Long.MAX_VALUE } else LongArray(cells) { a -> outs.maxOf { it!![a] } }
                    val eagerWorlds = plan.eager + listOfNotNull(plan.relaxedCapped)
                    val outs = runAuxWorlds(eagerWorlds, threads, warmFirst = true, run = ::runAux)
                    val eagerFloor = if (plan.eager.isEmpty()) null else maxOrBail(outs.take(plan.eager.size))
                    if (plan.relaxedCapped == null) {
                        AuxFloor(eagerFloor, null, null)
                    } else {
                        // A bailed relaxed world defers every cell to the exact split (all-MAX ⇒ always "could matter").
                        val relaxedFloor = outs.last() ?: LongArray(cells) { Long.MAX_VALUE }
                        AuxFloor(eagerFloor, relaxedFloor) { t -> maxOrBail(runAuxWorlds(plan.cappedSplit, { t }, warmFirst = false, run = ::runAux)) }
                    }
                }
            }
        certifierAuxFloorCache[key] = floor
        return floor
    }
}

/** Floors a per-cell raw value at the aux bound ([AuxFloor.floor]; `Long.MAX_VALUE` stays a bail on either side). */
internal fun floorAux(
    value: Long,
    floor: AuxFloor?,
    cell: Int,
    threads: Int,
): Long = floor?.floor(value, cell, threads) ?: value

/** The shape facts shared by [certifierWorlds] and [certifierAuxWorlds]; null ⇒ the shape-level bail. */
private class CertWorldFacts(
    val convSub: Sublimation?,
    val critSecretSub: Sublimation?,
    val csExcluded: Sublimation?,
    val weaponWorlds: List<Boolean>,
    val forcedConv: Sublimation?,
    val forcedCs: Sublimation?,
    val forcedPlain: List<Sublimation>,
) {
    fun specialAllowed(special: Sublimation): Boolean =
        special.rarity == SublimationRarity.NORMAL ||
            forcedPlain.none { it.rarity == special.rarity }
}

private fun StatBuilder.certifierWorldFacts(scenario: DamageScenario): CertWorldFacts? {
    val conversionSubs = subModel.subVars.keys.filter { it.kind == SublimationKind.CONVERSION }
    if (conversionSubs.size > 1) return null
    val convSub = conversionSubs.singleOrNull()
    if (convSub != null) {
        val conv = convSub.conversion
        if (conv == null ||
            conv.from != Characteristic.MASTERY_CRITICAL ||
            (conv.to != Characteristic.MASTERY_ELEMENTARY && conv.to != scenario.element.masteryCharacteristic) ||
            conv.percent !in 1..100 ||
            convSub.zeroesElementalMastery
        ) {
            return null
        }
    }
    val critSecretLike =
        subModel.subVars.keys.filter {
            it.condition?.type == SublimationConditionType.CRITICAL_MASTERY_AT_MOST && (it.condition?.value ?: 0) <= 0
        }
    val critSecretSub = critSecretLike.singleOrNull()?.takeIf { it.rarity == SublimationRarity.EPIC }
    val csExcluded = critSecretSub
    val hasNoWeaponSubs = subModel.subVars.keys.any { it.condition?.type == SublimationConditionType.NO_OFFHAND_OR_TWO_HANDED }
    val weaponWorlds = if (hasNoWeaponSubs) listOf(false, true) else listOf(false)

    // ---- P5.3 Inc 3: FORCED conversion / Critical-Secret / epic-relic world filtering ------------
    // A forced world-special stays EQUIPPED in every real build. Worlds where it is NOT taken model
    // it INERT — its slot is charged by the plain-forced machinery of the pass (it lands in
    // `forcedPlainSubs` there) with ZERO credit, which is exact for condition-broken / moved-0
    // builds; its own world models it ACTIVE. Coverage bails:
    // - a forced CS-like sub that is not THE single-EPIC [critSecretSub] has no world to honor it;
    // - both specials forced (both pinned on ONE epic slot ⇒ CP-SAT infeasible), or one forced with
    //   the other present in a NON-both-EPIC pairing (a both-ACTIVE build would be covered by no
    //   world; both-EPIC pairs can never both be equipped — Σ epicSub ≤ 1 — so there the split is
    //   exact and the other special's ACTIVE world is dropped);
    // - a forced special whose ≤1 epic/relic slot is already held by a forced plain sub of the same
    //   rarity (both pinned ⇒ CP-SAT infeasible).
    val forcedCsLike = critSecretLike.filter { it in subModel.forced }
    if (forcedCsLike.isNotEmpty() && (forcedCsLike.size > 1 || forcedCsLike.single() != critSecretSub)) return null
    val forcedConv = convSub?.takeIf { it in subModel.forced }
    val forcedCs = critSecretSub?.takeIf { it in subModel.forced }
    if (forcedConv != null && forcedCs != null) return null
    val bothEpic =
        convSub?.rarity == SublimationRarity.EPIC && critSecretSub?.rarity == SublimationRarity.EPIC
    if ((forcedConv != null || forcedCs != null) && convSub != null && critSecretSub != null && !bothEpic) return null
    // Forced PLAIN (non-special) epic/relic subs occupy THE ≤1 epic/relic sub slot for their rarity.
    val forcedPlain = subModel.forced.filter { it != convSub && it != critSecretSub }
    if (forcedPlain.count { it.rarity == SublimationRarity.EPIC } > 1) return null
    if (forcedPlain.count { it.rarity == SublimationRarity.RELIC } > 1) return null

    val facts = CertWorldFacts(convSub, critSecretSub, csExcluded, weaponWorlds, forcedConv, forcedCs, forcedPlain)
    if (forcedConv != null && !facts.specialAllowed(forcedConv)) return null
    if (forcedCs != null && !facts.specialAllowed(forcedCs)) return null
    return facts
}

/**
 * FAST tier-1 pass (P2): a per-cell SOUND UPPER BOUND on maxPerHit for every AP cell `0 until
 * [cellCount]`, `Long.MAX_VALUE` where the shape is unsupported (same bail set as the exact pass).
 * The production goal is one shared 4-D-frontier DP that harvests every cell at once (see
 * `docs/CERTIFICATE_PROD_PLAN.md` §P2); until that lands this delegates to the exact per-cell pass, so
 * it is trivially sound (`fast == exact`) and the `fast ≥ exact` lock is wired and green. Replacing the
 * body must keep every returned value ≥ the exact pass — an under-count here voids the production proof.
 */
internal fun StatBuilder.certifyAllCellsFast(
    scenario: DamageScenario,
    cellCount: Int,
    threads: Int = 1,
    // Floor speed: when non-null (sized `certifierWorlds(scenario).size`), receives each world's
    // per-(cell, crit-step) step-8 harvest ([fastPerCellCOutHolder]) — the tier-1.5 segment-skip bounds.
    // Indices align with `certifierWorlds`; a slot stays null on a bail (the ledger bails anyway).
    perCellCByWorldOut: Array<Array<LongArray>?>? = null,
    // Re-read BEFORE EACH WORLD when set (overrides [threads]): the warm-up runs this pass at 1 thread
    // while the search owns the cores, but a short search ends mid-pass — without re-reading, the
    // remaining worlds stayed serial and the proof trailed the search by the whole single-threaded pass.
    threadsProvider: (() -> Int)? = null,
    // False ⇒ the NORMAL worlds only: the caller ([certifyLedger], v48) applies the aux floor itself, at the end.
    applyAux: Boolean = true,
    // Called once world[0] has run alone (the shared lazy caches are warm, every later pass only reads them) — the
    // ledger (v48) starts its aux pass there, beside the remaining normal worlds.
    afterWarm: (() -> Unit)? = null,
): LongArray {
    if (cellCount <= 0) return LongArray(0)
    val bailed = LongArray(cellCount) { Long.MAX_VALUE }
    // Same world determination as [certifyMaxPerHitAtAp] — the fast pass runs each world once (all cells)
    // and takes the per-cell max. A shape-level bail (null worlds) bails the whole ledger (as the exact
    // per-cell pass does), since the bail conditions are per-scenario, not per-cell.
    val worlds = certifierWorlds(scenario) ?: return bailed
    val maxCell = cellCount - 1

    // One task = one world's fast pass over ALL cells. PURE: reads the shared (warm) StatBuilder caches
    // and allocates its own DP, so once the caches are warm the tasks parallelize safely (P3.1).
    // Per-world timing (WAKFU_MAX_DAMAGE_CERT_TIMING=1): the world-prefix-factoring question — do
    // multiple worlds delay the badge beyond the search? — needs the per-world cost distribution,
    // which the aggregate CERT_TIMING fastMs line cannot show. One stderr line per world.
    val worldTimingEnabled = System.getenv("WAKFU_MAX_DAMAGE_CERT_TIMING") == "1"

    fun runWorld(
        wi: Int,
        w: CertWorld,
    ): LongArray? {
        val tw = if (worldTimingEnabled) System.nanoTime() else 0L
        val out = LongArray(cellCount) { 0L }
        val perCellCHolder = if (perCellCByWorldOut != null) arrayOfNulls<Array<LongArray>>(1) else null
        val r =
            certifyMaxPerHitAtApPass(
                scenario,
                maxCell,
                convTaken = w.conv,
                critSecret = w.cs,
                critSecretExcluded = w.csExcluded,
                weaponsRestricted = w.wr,
                requirementBundle = w.bundle,
                fastAllCellsOut = out,
                fastCellCount = cellCount,
                fastCSegmentStep = CertifierTuning.fastCSegmentStepOverride ?: FAST_C_SEGMENT_STEP,
                fastPerCellCOutHolder = perCellCHolder
            )
        if (worldTimingEnabled) {
            System.err.println(
                "CERT_WORLD_TIMING world=$wi/${worlds.size} conv=${w.conv?.name?.fr} cs=${w.cs?.name?.fr} " +
                    "wr=${w.wr} bailed=${r == Long.MAX_VALUE} ms=${(System.nanoTime() - tw) / 1_000_000}"
            )
        }
        if (r == Long.MAX_VALUE) return null // shape-level bail
        if (perCellCByWorldOut != null && perCellCHolder != null && wi < perCellCByWorldOut.size) {
            perCellCByWorldOut[wi] = perCellCHolder[0]
        }
        return out
    }

    fun currentThreads(): Int = threadsProvider?.invoke() ?: threads

    // Warm-once (P3.1): world[0] ALWAYS runs serially so every lazy cache key the other worlds READ is
    // populated single-threaded (CpModel var creation is not thread-safe). All worlds touch the same,
    // apTarget-independent cache keys, so the rest are then pure reads and can run in parallel. The
    // thread count is re-read before each remaining world: the moment it rises above 1 (the search
    // ended), ALL remaining worlds fan out at that count — values are an order-independent max, so the
    // switch changes nothing but wall clock.
    val worldOuts = ArrayList<LongArray?>(worlds.size)
    worldOuts += (runWorld(0, worlds[0]) ?: return bailed)
    afterWarm?.invoke()
    var nextWorld = 1
    while (nextWorld < worlds.size) {
        val t = currentThreads()
        if (t <= 1) {
            // Serial: short-circuit the moment any world bails (the whole ledger bails anyway).
            worldOuts += (runWorld(nextWorld, worlds[nextWorld]) ?: return bailed)
            nextWorld++
        } else {
            val remaining = (nextWorld until worlds.size).toList()
            val pool = Executors.newFixedThreadPool(min(t, remaining.size))
            try {
                worldOuts +=
                    pool
                        .invokeAll(remaining.map { wi -> Callable { runWorld(wi, worlds[wi]) } })
                        .map { it.get() }
            } finally {
                pool.shutdown()
            }
            nextWorld = worlds.size
        }
    }
    if (worldOuts.any { it == null }) return bailed
    val result = LongArray(cellCount) { 0L }
    for (out in worldOuts) {
        for (a in 0 until cellCount) result[a] = maxOf(result[a], out!![a])
    }
    if (!applyAux) return result
    // v44: fold in the aux worlds (the builds the normal worlds drop) — computed here once, after world[0]
    // warmed the shared caches, and reused by every later tier as its per-cell floor.
    val auxFloor = certifierAuxFloor(scenario, cellCount) { currentThreads() }
    for (a in 0 until cellCount) {
        result[a] = floorAux(result[a], auxFloor, a, currentThreads())
        if (result[a] == Long.MAX_VALUE) return bailed
    }
    return result
}

/**
 * The EXACT tier-2 max-per-hit for each of [cells] (raw units, `Long.MAX_VALUE` = the exact pass bailed
 * on that cell). Serial when [threads] ≤ 1; otherwise a parallel (cell × world) work queue over the
 * warm caches. Each per-cell result is the `max` over worlds, or `Long.MAX_VALUE` if ANY world bails —
 * identical to [certifyMaxPerHitAtAp], just fanned out. The caches are already warm (the fast pass ran
 * every world), so each task is a pure read + a locally allocated DP ⇒ thread-safe and deterministic
 * (the merge is an order-independent max).
 */
internal fun StatBuilder.exactForCells(
    scenario: DamageScenario,
    cells: List<Int>,
    threads: Int,
    // E8 item A (perf): when non-null, receives the winning (world, crit-step) of each NON-BAILED cell — the
    // argmax over worlds, so the E8 fast-path can replay that one (world, c) instead of re-scanning them all.
    // Bailed cells are omitted (no sound provenance). No effect on the returned bounds.
    provOut: MutableMap<Int, CellProvenance>? = null,
    // Two-tier speed: tier-1.5's FREE per-(cell, world-index) per-crit-step rows ([Tier15Result.perCByCell])
    // — each world's exact c-loop prunes against its own row. Missing cell/world ⇒ that loop runs unpruned.
    ubByWorldCell: Map<Int, Array<LongArray?>>? = null,
    // False ⇒ the NORMAL worlds only: the caller ([certifyLedger], v48) applies the aux floor itself, at the end.
    applyAux: Boolean = true,
    // Per cell, the worlds whose exact pass already ran in full (`[value, winningC]`, see [certifyMaxPerHitAtAp]).
    presolvedByCell: Map<Int, Map<Int, LongArray>>? = null,
): Map<Int, Long> {
    if (cells.isEmpty()) return emptyMap()
    val worlds = if (threads <= 1) null else certifierWorlds(scenario)
    if (worlds == null) {
        // Serial (or unsupported shape — which should not occur once the fast pass has succeeded).
        val out = LinkedHashMap<Int, Long>()
        for (a in cells) {
            val pv = if (provOut != null) IntArray(2) { -1 } else null
            val v = certifyMaxPerHitAtAp(scenario, a, provOut = pv, ubByWorld = ubByWorldCell?.get(a), applyAux = applyAux, presolved = presolvedByCell?.get(a))
            out[a] = v
            if (provOut != null && pv != null && v != Long.MAX_VALUE && pv[0] >= 0) provOut[a] = CellProvenance(pv[0], pv[1])
        }
        return out
    }

    data class Task(
        val cell: Int,
        val worldIndex: Int,
        val world: CertWorld,
    )

    data class TaskResult(
        val cell: Int,
        val worldIndex: Int,
        val value: Long,
        val winningC: Int,
    )
    // Cross-world prune ([worldPruneOrder], [certifyMaxPerHitAtApPass]'s `cPruneFloor`): each cell's worlds are queued by
    // descending tier-1.5 bound, and every finished world raises the cell's floor, which the still-running and later
    // worlds of that cell skip crit steps below. Scheduling-independent results: the floor is always a value some world
    // of the cell reached (≤ the cell max), so the max and its lowest-index argmax world/crit step never move.
    val floors =
        cells.associateWith {
            java.util.concurrent.atomic
                .AtomicLong(Long.MIN_VALUE)
        }
    // Presolved worlds are results already: they seed their cell's floor before any task starts.
    val presolvedResults =
        cells.flatMap { a ->
            presolvedByCell?.get(a).orEmpty().map { (wi, r) ->
                floors.getValue(a).accumulateAndGet(r[0], ::maxOf)
                TaskResult(a, wi, r[0], r[1].toInt())
            }
        }
    val tasks =
        cells.flatMap { a ->
            worldPruneOrder(worlds.size, ubByWorldCell?.get(a))
                .filter { presolvedByCell?.get(a)?.containsKey(it) != true }
                .map { wi -> Task(a, wi, worlds[wi]) }
        }
    val pool = Executors.newFixedThreadPool(maxOf(1, min(threads, tasks.size)))
    val results: List<TaskResult> =
        presolvedResults +
            try {
                pool
                    .invokeAll(
                        tasks.map { t ->
                            Callable {
                                val cOut = if (provOut != null) IntArray(1) { -1 } else null
                                val ub = ubByWorldCell?.get(t.cell)?.getOrNull(t.worldIndex)
                                val floor = floors.getValue(t.cell)
                                val v =
                                    certifyMaxPerHitAtApPass(
                                        scenario,
                                        t.cell,
                                        convTaken = t.world.conv,
                                        critSecret = t.world.cs,
                                        critSecretExcluded = t.world.csExcluded,
                                        weaponsRestricted = t.world.wr,
                                        requirementBundle = t.world.bundle,
                                        winningCOut = cOut,
                                        cPruneUbIn = ub,
                                        cPruneFloor = if (ub != null && CertifierTuning.crossWorldPruneEnabled) ({ floor.get() }) else null
                                    )
                                if (v != Long.MAX_VALUE) floor.accumulateAndGet(v, ::maxOf)
                                TaskResult(t.cell, t.worldIndex, v, cOut?.get(0) ?: -1)
                            }
                        }
                    ).map { it.get() }
            } finally {
                pool.shutdown()
            }
    val out = LinkedHashMap<Int, Long>()
    for (a in cells) out[a] = 0L
    val bailedCells = HashSet<Int>()
    for (r in results) {
        if (r.value == Long.MAX_VALUE) bailedCells += r.cell
    }
    val nonBailed = results.filter { it.cell !in bailedCells }
    for (r in nonBailed) out[r.cell] = maxOf(out.getValue(r.cell), r.value)
    if (provOut != null) {
        // Per cell, the (world, c) of the argmax over worlds. Sorted by world index (the queue runs them by bound), so
        // maxByOrNull resolves ties to the FIRST (lowest-index) argmax world — deterministic, matching the serial path.
        for ((cell, group) in nonBailed.groupBy { it.cell }) {
            val argmax = group.sortedBy { it.worldIndex }.maxByOrNull { it.value } ?: continue
            if (argmax.worldIndex >= 0) provOut[cell] = CellProvenance(argmax.worldIndex, argmax.winningC)
        }
    }
    for (a in bailedCells) out[a] = Long.MAX_VALUE
    if (!applyAux) return out
    // v44: the aux worlds' fast bound floors every cell (the serial path's certifyMaxPerHitAtAp does the same).
    val auxFloor = certifierAuxFloor(scenario, (cells.maxOrNull() ?: 0) + 1) { threads }
    for (a in cells) out[a] = floorAux(out.getValue(a), auxFloor, a, threads)
    return out
}

/**
 * B7 — the TIER-1.5 sharpened fast bound for each of [cells] (raw units; `Long.MAX_VALUE` = bailed). Same
 * machinery as the tier-1 fast pass ([certifyAllCellsFast]) but run per cell with the c-grid step pinned to 1
 * (so the graw fold is EXACT per crit level instead of folded at a coarse segment top) and the AP ceiling
 * pinned to that single cell (`apTarget == fastCellCount - 1 == cell`, so the DP explores only that cell's AP
 * band). Every remaining simplification (rings as two independent slots, per-axis skill maxima) stays a SOUND
 * OVER-COUNT, so per cell `fast ≥ tier1.5 ≥ exact` (the fuzz lock). It sits between elimination and the
 * ~minutes-per-cell exact tier: a survivor whose (still sound, tighter) tier-1.5 bound already falls
 * `≤ incumbent` is DONE without paying the exact DP. Serial when [threads] ≤ 1; otherwise a parallel
 * (cell × world) queue over the warm caches — the max over worlds, or `Long.MAX_VALUE` if ANY world bails
 * (same all-or-nothing as the exact/fast passes). The caches are already warm (the tier-1 fast pass ran every
 * world before elimination), so each task is a pure read + a locally allocated DP ⇒ thread-safe, deterministic.
 */
internal fun StatBuilder.certifyCellsTier15(
    scenario: DamageScenario,
    cells: List<Int>,
    threads: Int,
    // Floor speed: tier-1's per-world per-(cell, crit-step) step-8 harvest (indices align with
    // `certifierWorlds`) + the per-cell RAW threshold at-or-below which a value cannot exceed the
    // incumbent once scaled. A (cell, world) step-1 pass then SKIPS every segment whose step-8 bounds
    // sit `≤` the threshold — the clearing decision is provably identical (step-1 ≤ step-8 per c), the
    // recorded bound stays sound (the step-8 value carries), only the DP count changes. Null ⇒ no skip.
    skipUbByWorld: Array<Array<LongArray>?>? = null,
    skipBelowRawByCell: Map<Int, Long>? = null,
    // False ⇒ the NORMAL worlds only: the caller ([certifyLedger], v48) applies the aux floor itself, at the end.
    applyAux: Boolean = true,
): Tier15Result {
    if (cells.isEmpty()) return Tier15Result(emptyMap(), emptyMap())
    val worlds = certifierWorlds(scenario) ?: return Tier15Result(cells.associateWith { Long.MAX_VALUE }, emptyMap())
    val skipEnabled = skipUbByWorld != null && skipBelowRawByCell != null && CertifierTuning.tier15SegmentSkipEnabled

    // (value, per-crit-step harvest) of one (cell, world) step-1 pass. The per-c row is the FREE
    // by-product the exact tier later consumes as its c-loop pruning bound ([cPruneUbIn]) — sound for
    // exactly this (cell, world) pair (`fast ≥ exact` per c at step 1). Null row on a world bail.
    fun cellWorld(
        cell: Int,
        wi: Int,
        w: CertWorld,
    ): Pair<Long, LongArray?> {
        val out = LongArray(cell + 1) { 0L }
        val perCHolder = arrayOfNulls<LongArray>(1)
        val r =
            certifyMaxPerHitAtApPass(
                scenario,
                cell, // apTarget = the single cell = the loosest (and only harvested) cell
                convTaken = w.conv,
                critSecret = w.cs,
                critSecretExcluded = w.csExcluded,
                weaponsRestricted = w.wr,
                requirementBundle = w.bundle,
                fastAllCellsOut = out,
                fastCellCount = cell + 1,
                fastCSegmentStep = 1,
                // Only `out[cell]` and the top cell's per-c row are read below: the dead-label filter may drop every
                // state that cannot be harvested at this cell.
                fastLowestReadCell = cell,
                fastPerCOutHolder = perCHolder,
                fastSegmentSkipUb = if (skipEnabled) skipUbByWorld.getOrNull(wi)?.getOrNull(cell) else null,
                fastSkipBelowRaw = if (skipEnabled) (skipBelowRawByCell[cell] ?: Long.MIN_VALUE) else Long.MIN_VALUE
            )
        if (System.getenv("WAKFU_MAX_DAMAGE_CERT_TIMING") == "1") {
            System.err.println(
                "CERT_T15_WORLD cell=$cell world=$wi tier1RowMax=${skipUbByWorld?.getOrNull(wi)?.getOrNull(cell)?.maxOrNull()} " +
                    "skipBelow=${skipBelowRawByCell?.get(cell)} value=${if (r == Long.MAX_VALUE) "bail" else out[cell]} rowMax=${perCHolder[0]?.maxOrNull()}"
            )
        }
        return if (r == Long.MAX_VALUE) Long.MAX_VALUE to null else out[cell] to perCHolder[0]
    }

    val perCByCell = LinkedHashMap<Int, Array<LongArray?>>()
    // v44: the aux worlds' fast bound floors every cell's tier-1.5 value (fast ≥ tier-1.5 ≥ exact still holds:
    // all three share the same floor). The per-(cell, world) c-rows stay normal-world only.
    val auxFloor = if (applyAux) certifierAuxFloor(scenario, (cells.maxOrNull() ?: 0) + 1) { threads } else null
    if (threads <= 1) {
        val out = LinkedHashMap<Int, Long>()
        for (a in cells) {
            var best = 0L
            var bail = false
            val rows = arrayOfNulls<LongArray>(worlds.size)
            for ((wi, w) in worlds.withIndex()) {
                val (v, row) = cellWorld(a, wi, w)
                if (v == Long.MAX_VALUE) {
                    bail = true
                    break
                }
                rows[wi] = row
                best = maxOf(best, v)
            }
            out[a] = if (bail) Long.MAX_VALUE else floorAux(best, auxFloor, a, threads)
            if (!bail) perCByCell[a] = rows
        }
        return Tier15Result(out, perCByCell)
    }

    data class Task(
        val cell: Int,
        val worldIndex: Int,
        val world: CertWorld,
    )
    val tasks = cells.flatMap { a -> worlds.withIndex().map { (wi, w) -> Task(a, wi, w) } }
    val pool = Executors.newFixedThreadPool(min(threads, tasks.size))
    val results: List<Triple<Int, Int, Pair<Long, LongArray?>>> =
        try {
            pool.invokeAll(tasks.map { t -> Callable { Triple(t.cell, t.worldIndex, cellWorld(t.cell, t.worldIndex, t.world)) } }).map { it.get() }
        } finally {
            pool.shutdown()
        }
    val out = LinkedHashMap<Int, Long>()
    for (a in cells) out[a] = 0L
    val bailedCells = HashSet<Int>()
    for ((a, _, vr) in results) if (vr.first == Long.MAX_VALUE) bailedCells += a
    for ((a, wi, vr) in results) {
        if (a in bailedCells) continue
        out[a] = maxOf(out.getValue(a), vr.first)
        perCByCell.getOrPut(a) { arrayOfNulls(worlds.size) }[wi] = vr.second
    }
    for (a in bailedCells) out[a] = Long.MAX_VALUE
    for (a in cells) out[a] = floorAux(out.getValue(a), auxFloor, a, threads)
    return Tier15Result(out, perCByCell)
}

/**
 * B7 tier-1.5 output: [values] = the sharpened per-cell bound (raw units, `Long.MAX_VALUE` = bailed), and
 * [perCByCell] = the FREE per-(cell, world-index) per-crit-step harvest rows (world indices align with
 * `certifierWorlds`; a null row = that world's pass produced none). The exact tier consumes a row as its
 * c-loop pruning bound for the SAME (cell, world) — zero extra DP on the production badge path.
 */
internal class Tier15Result(
    val values: Map<Int, Long>,
    val perCByCell: Map<Int, Array<LongArray?>>,
)

/** The certificate tier asking for a worker count — lets a dynamic provider size each tier differently. */
enum class CertTier { FAST, TIER15, EXACT }

/**
 * Two-tier certificate orchestrator (P3.2). Tier 1 (fast, warm-once parallel) bounds every AP cell;
 * cells whose bound is `≤ incumbentObjective` are DONE (the incumbent is feasible, the bound an upper
 * bound ⇒ no build there beats it); the survivors are confirmed by the EXACT tier. All values are scaled
 * to OBJECTIVE units via the ONE formula so they compare directly against CP-SAT objectives.
 *
 * @param incumbentObjective a FEASIBLE objective already found; `null` skips elimination (every
 *   non-bailed cell goes to tier 2 — tests only; production always passes one).
 * @param forceTier2All confirm EVERY non-bailed cell exactly, ignoring the incumbent (oracle lock).
 * @param threads worker threads for both tiers' parallelism; 1 = fully serial. When the enclosing
 *   [StatBuilder.certifierThreadsProvider] is set it takes precedence, re-read at each tier's start —
 *   the warm-up path uses it to scale from 1 (search running) to the full count (search done).
 */
internal fun StatBuilder.certifyLedger(
    scenario: DamageScenario,
    cellCount: Int,
    clampedTable: LongArray,
    resFactor: Long,
    // The feasible incumbent at CALL time; superseded by [StatBuilder.certifierIncumbentProvider] (when
    // set) right before elimination — see [incumbentObjective] below.
    incumbentObjectiveIn: Long?,
    forceTier2All: Boolean,
    threads: Int,
    // B6: the incumbent-independent SCALED per-cell fast bounds (+ shape bail set) from a prior compute of THIS
    // shape. When non-null, the ~seconds-to-minutes tier-1 fast DP is SKIPPED and these are reused verbatim (a pure
    // function of the shape — byte-identical to recomputing them). Only the incumbent-dependent elimination + tier
    // 1.5 / exact confirmation re-run. Null ⇒ compute the fast pass as usual.
    precomputedFast: Map<Int, Long>? = null,
    precomputedBailed: Set<Int>? = null,
): CertLedger {
    fun scale(
        a: Int,
        maxPerHit: Long,
    ): Long = clampedTable[a] * (maxPerHit / PERHIT_DOWNSCALE) * resFactor / FINAL_DOWNSCALE

    // Re-read per tier so the warm-up scales up the moment the search finishes (see the provider's doc),
    // and per-TIER so tier-1.5's memory-light workers are not capped by the exact tier's heap formula.
    fun tierThreads(tier: CertTier): Int = certifierThreadsProvider?.invoke(tier) ?: threads

    // Stage timing (WAKFU_MAX_DAMAGE_CERT_TIMING=1): one stderr line with the tier-1 / tier-1.5 / exact
    // wall-clock split — the floor-decomposition measurement. No behavior change.
    val timingEnabled = System.getenv("WAKFU_MAX_DAMAGE_CERT_TIMING") == "1"
    val timeStart = if (timingEnabled) System.currentTimeMillis() else 0L
    var timeFastDoneMs = 0L
    var timeTier15DoneMs = 0L

    // Floor speed: on the incumbent path, harvest tier-1's per-world per-(cell, crit-step) bounds so
    // tier-1.5 can skip the step-1 segments that provably cannot cross the incumbent (its dominant cost).
    // Only worth collecting when tier-1.5 will actually run (incumbent path, skip enabled); the B6
    // precomputed branch has no fresh tier-1 run, so tier-1.5 stays unskipped there (sound, just slower).
    val tier15SkipUbByWorld: Array<Array<LongArray>?>? =
        if ((incumbentObjectiveIn != null || certifierIncumbentProvider != null) && !forceTier2All && CertifierTuning.tier15SegmentSkipEnabled && precomputedFast == null) {
            certifierWorlds(scenario)?.let { arrayOfNulls(it.size) }
        } else {
            null
        }

    // Tier 1: fast upper bound for every cell. A fast bail is shape-level (all-or-nothing) — no sound
    // bound anywhere ⇒ every cell bailed, maxCellObjective null. (B6: reused from cache when supplied.)
    val fastObj: LongArray
    val bailed: Set<Int>
    // v48: the AUX floor (the builds the normal worlds drop, [certifierAuxFloor]) only lifts FINAL per-cell values, so
    // no elimination / refinement decision below reads it: it is applied once, at the end, to every value this run
    // computes (a cell it lifts over the incumbent was only ever refined in vain). On a fresh fast pass it starts on its
    // OWN thread as soon as world[0] has warmed the shared caches (every later pass only reads them), beside the
    // remaining normal worlds and the refinement instead of serializing behind them: while both run, the search-time
    // warm-up holds two certifier threads instead of one (each aux pass re-reads the FAST thread count).
    var auxPrefetch: java.util.concurrent.Future<AuxFloor?>? = null

    fun startAuxPrefetch() {
        if (auxPrefetch != null) return
        damageMasteryCategories(scenario) // warm the shared memo single-threaded before the aux thread reads it
        val executor = Executors.newSingleThreadExecutor()
        try {
            auxPrefetch = executor.submit(Callable { certifierAuxFloor(scenario, cellCount) { tierThreads(CertTier.FAST) } })
        } finally {
            executor.shutdown()
        }
    }
    // The RAW normal-world fast bounds computed in THIS run (null on the B6 path, whose cached values already carry the
    // aux floor) — floored at the aux bound once, at the end (see below).
    var freshFastRaw: LongArray? = null
    if (precomputedFast != null && precomputedBailed != null) {
        bailed = precomputedBailed
        if (bailed.isNotEmpty()) return CertLedger(emptyMap(), bailed, emptySet(), null)
        fastObj = LongArray(cellCount) { precomputedFast.getValue(it) }
    } else {
        val fast =
            certifyAllCellsFast(
                scenario,
                cellCount,
                tierThreads(CertTier.FAST),
                perCellCByWorldOut = tier15SkipUbByWorld,
                threadsProvider = { tierThreads(CertTier.FAST) },
                applyAux = false,
                afterWarm = ::startAuxPrefetch
            )
        bailed = (0 until cellCount).filter { fast[it] == Long.MAX_VALUE }.toSet()
        if (bailed.isNotEmpty()) return CertLedger(emptyMap(), bailed, emptySet(), null)
        fastObj = LongArray(cellCount) { scale(it, fast[it]) }
        freshFastRaw = fast
        startAuxPrefetch() // no-op unless world[0] never ran
    }
    if (timingEnabled) timeFastDoneMs = System.currentTimeMillis() - timeStart
    // The RAW tier-1.5 / exact values computed in THIS run (cached confirms already carry the aux floor).
    val tier15FreshRaw = LinkedHashMap<Int, Long>()
    val exactFreshRaw = LinkedHashMap<Int, Long>()
    // Resolve the LIVE incumbent now — after the tier-1 fast DP, right before elimination. The warm-up path
    // launches this ledger on the search's FIRST streamed result, but by this point (minutes in) the search
    // has finished and its FINAL incumbent is far stronger: using it eliminates more cells and sharpens every
    // tier-1.5 skip threshold. Any FEASIBLE incumbent is sound here (elimination only compares bounds to it),
    // and the raw bounds cached from this run are incumbent-independent. Never lower than the call-time value
    // (a weaker late read could only widen survivor work; max() keeps this monotone).
    val incumbentObjective =
        certifierIncumbentProvider?.invoke()?.let { live -> maxOf(live, incumbentObjectiveIn ?: live) }
            ?: incumbentObjectiveIn
    // B4: survivors whose EXACT pass bailed (still sound — they keep fast). Cached so the reconstruction can keep
    // them at fast rather than treating them as not-yet-computed (which would force a needless recompute).
    val exactBailed = linkedSetOf<Int>()

    // Elimination: a cell whose fast ceiling cannot beat the incumbent is done on the fast value alone.
    val survivors =
        (0 until cellCount).filter { a ->
            forceTier2All || incumbentObjective == null || fastObj[a] > incumbentObjective
        }

    // Tier 2: exact confirmation per survivor. If the exact pass itself bails on a survivor
    // (Long.MAX_VALUE), keep its (still sound) fast value and leave it OUT of tier2Cells — that is not
    // a bail (a sound bound still exists), so bailedCells stays empty.
    val exactObj = LinkedHashMap<Int, Long>()
    // B7: tier-1.5 objectives for the survivors it sharpened (incumbent-independent; cached by the session cache
    // so a re-search reconstructs without re-running the DP). A cell CLEARED by tier-1.5 keeps this value.
    val tier15Obj = LinkedHashMap<Int, Long>()
    // E8 item A (perf): the winning (world, crit-step) captured for free alongside each EXACT confirmation — keyed
    // by the same cells as [exactObj] (the tier-2 cells). The E8 fast-path replays the argmax cell's pointer.
    val provByCell = LinkedHashMap<Int, CellProvenance>()
    if (incumbentObjective != null && !forceTier2All) {
        // B7 tier-1.5, then B1 flood control. First SHARPEN every survivor with the step-1 tier-1.5 pass: a
        // survivor whose (still sound, tighter) tier-1.5 bound already falls ≤ the incumbent is DONE and skips
        // the ~minutes-per-cell exact DP entirely. The rest fall through to the exact tier below.
        val survivorsSorted = survivors.sortedByDescending { fastObj[it] }
        // Floor speed: the largest RAW value that still scales `≤ incumbent` for each survivor — the
        // tier-1.5 segment-skip threshold. `scale` is monotone in raw (integer steps of PERHIT_DOWNSCALE),
        // so binary-search the quotient; a zero multiplier means scale ≡ 0 ≤ incumbent (skip everything —
        // such a cell was fast-eliminated anyway and never reaches tier-1.5).
        val skipBelowRawByCell: Map<Int, Long>? =
            if (tier15SkipUbByWorld != null) {
                survivorsSorted.associateWith { a ->
                    if (clampedTable[a] <= 0L || resFactor <= 0L) {
                        Long.MAX_VALUE
                    } else {
                        var lo = 0L
                        var hi = PERHIT_SCALED_MAX
                        while (lo < hi) {
                            val mid = (lo + hi + 1) / 2
                            if (clampedTable[a] * mid * resFactor / FINAL_DOWNSCALE <= incumbentObjective) lo = mid else hi = mid - 1
                        }
                        lo * PERHIT_DOWNSCALE + (PERHIT_DOWNSCALE - 1)
                    }
                }
            } else {
                null
            }
        // CASCADE (short-search rescue, [StatBuilder.certifyLedgerCascadeTier15]): with a WEAK incumbent
        // (a very short search) elimination leaves many survivors and the tier-1.5 batch pays a step-1
        // pass for EVERY one of them. Confirm one cell at a time instead, descending fast bound, exact
        // immediately when tier-1.5 cannot clear — and stop at the first exact > incumbent (the B1 break,
        // one tier earlier). Unprocessed cells keep their sound FAST bounds; the caller then constructs
        // the confirmed argmax (E8) or falls back to a full ledger. Values per processed cell are
        // byte-identical to the batch path (same passes, same inputs — only the SET of processed cells
        // changes), so the fuzz/oracle locks (cascade off) are unaffected.
        val tier15: Tier15Result
        val stillSurviving = ArrayList<Int>()

        // B4/B7 compute-path reuse: a cell already confirmed by a PRIOR compute of this shape (its
        // tier-1.5 / exact objective is incumbent-independent) is decided from the cache — no DP.
        fun cachedExactOf(a: Int): Long? = certifyLedgerPrecomputedExact?.get(a)

        fun cachedTier15Of(a: Int): Long? = certifyLedgerPrecomputedTier15?.get(a)
        if (certifyLedgerCascadeTier15) {
            val perCAccum = LinkedHashMap<Int, Array<LongArray?>>()
            for (a in survivorsSorted) {
                val cachedExact = cachedExactOf(a)
                if (cachedExact != null) {
                    exactObj[a] = cachedExact
                    certifyLedgerPrecomputedProv?.get(a)?.let { provByCell[a] = it }
                    if (cachedExact > incumbentObjective) break else continue
                }
                val cachedT15 = cachedTier15Of(a)
                if (cachedT15 != null && cachedT15 <= incumbentObjective) {
                    tier15Obj[a] = cachedT15
                    continue
                }
                // EXACT-FIRST probe: tier-1.5 only ever matters for a survivor it CLEARS (`tier-1.5 ≤ incumbent`); every
                // other survivor pays it just for the per-crit-step rows that prune its exact pass. So first run the exact
                // pass of the cell's most promising world alone, pruned by tier-1's step-8 rows (a sound `≥ dp(c)` per
                // (cell, world, c) — the bound tier-1.5's segment skip already carries into those very rows). If that one
                // world already exceeds the incumbent, tier-1.5 (≥ exact ≥ it) cannot clear the cell: skip it and confirm
                // the cell exactly on the tier-1 rows, the probed world reused and the cross-world floor starting at its
                // value. The cell's exact value and provenance are those of the plain path (same max over the same worlds);
                // only its tier-1.5 value — superseded by the exact one — is not computed. A probe at or below the
                // incumbent falls back to the plain path, its world reused there too.
                var probed: Map<Int, LongArray>? = null
                if (cachedT15 == null && tier15SkipUbByWorld != null && CertifierTuning.exactFirstProbeEnabled) {
                    val tier1Rows = Array(tier15SkipUbByWorld.size) { wi -> tier15SkipUbByWorld[wi]?.getOrNull(a) }
                    val probe = probeTopWorld(scenario, a, tier1Rows)
                    if (probe != null) {
                        probed = mapOf(probe.first to probe.second)
                        if (scale(a, probe.second[0]) > incumbentObjective) {
                            CertifierTuning.exactFirstProbeSkippedTier15ForTest.incrementAndGet()
                            val mph =
                                exactForCells(
                                    scenario,
                                    listOf(a),
                                    tierThreads(CertTier.EXACT),
                                    provOut = provByCell,
                                    ubByWorldCell = mapOf(a to tier1Rows),
                                    applyAux = false,
                                    presolvedByCell = mapOf(a to probed)
                                ).getValue(a)
                            if (mph == Long.MAX_VALUE) {
                                exactBailed += a
                                continue
                            }
                            val obj = scale(a, mph)
                            exactObj[a] = obj
                            exactFreshRaw[a] = mph
                            if (obj > incumbentObjective) break // ≥ the probe > incumbent: the rest keep their sound fast bounds
                            continue
                        }
                    }
                }
                if (cachedT15 == null) {
                    val one =
                        certifyCellsTier15(
                            scenario,
                            listOf(a),
                            tierThreads(CertTier.TIER15),
                            skipUbByWorld = tier15SkipUbByWorld,
                            skipBelowRawByCell = skipBelowRawByCell,
                            applyAux = false
                        )
                    one.perCByCell[a]?.let { perCAccum[a] = it }
                    val raw = one.values[a] ?: Long.MAX_VALUE
                    if (raw != Long.MAX_VALUE) {
                        val obj = scale(a, raw)
                        tier15Obj[a] = obj
                        tier15FreshRaw[a] = raw
                        if (obj <= incumbentObjective) continue
                    }
                } else {
                    tier15Obj[a] = cachedT15 // over-incumbent cached tier-1.5 ⇒ straight to exact
                }
                // Not cleared: confirm exactly NOW; a confirmed over-incumbent cell ends the cascade.
                val mph =
                    exactForCells(
                        scenario,
                        listOf(a),
                        tierThreads(CertTier.EXACT),
                        provOut = provByCell,
                        ubByWorldCell = perCAccum,
                        applyAux = false,
                        presolvedByCell = probed?.let { mapOf(a to it) }
                    ).getValue(a)
                if (mph == Long.MAX_VALUE) {
                    exactBailed += a
                    continue
                }
                val obj = scale(a, mph)
                exactObj[a] = obj
                exactFreshRaw[a] = mph
                if (obj > incumbentObjective) break // remaining survivors keep their sound fast bounds
            }
            // [values] deliberately empty: the cascade already folded cleared cells into [tier15Obj] and
            // confirmed the rest exactly — the only later consumer of this result is [Tier15Result.perCByCell].
            tier15 = Tier15Result(emptyMap(), perCAccum)
            if (timingEnabled) timeTier15DoneMs = System.currentTimeMillis() - timeStart
        } else {
            // Cells decided by cached confirms never enter the batch.
            val undecided = ArrayList<Int>()
            for (a in survivorsSorted) {
                val cachedExact = cachedExactOf(a)
                if (cachedExact != null) {
                    exactObj[a] = cachedExact
                    certifyLedgerPrecomputedProv?.get(a)?.let { provByCell[a] = it }
                    continue
                }
                val cachedT15 = cachedTier15Of(a)
                if (cachedT15 != null) {
                    tier15Obj[a] = cachedT15
                    if (cachedT15 <= incumbentObjective) continue
                    stillSurviving += a
                    continue
                }
                undecided += a
            }
            tier15 =
                certifyCellsTier15(
                    scenario,
                    undecided,
                    tierThreads(CertTier.TIER15),
                    skipUbByWorld = tier15SkipUbByWorld,
                    skipBelowRawByCell = skipBelowRawByCell,
                    applyAux = false
                )
            if (timingEnabled) timeTier15DoneMs = System.currentTimeMillis() - timeStart
            val tier15Raw = tier15.values
            for (a in undecided) {
                val raw = tier15Raw[a] ?: Long.MAX_VALUE
                if (raw != Long.MAX_VALUE) {
                    val obj = scale(a, raw)
                    tier15Obj[a] = obj
                    tier15FreshRaw[a] = raw
                    if (obj <= incumbentObjective) continue // cleared by tier-1.5 ⇒ no exact needed
                }
                stillSurviving += a // tier-1.5 could not clear it (or bailed) ⇒ confirm exactly
            }
        }

        // B1 flood control: for a required-target incumbent whose proxy sits far below the unconstrained
        // ceilings, elimination leaves MANY survivors, each ~minutes of exact DP. But once ONE survivor's
        // EXACT value exceeds the incumbent the badge is already lost — maxCell ≥ that value > incumbent ⇒
        // ProvenWithin — so the remaining survivors can keep their (still sound) tier-1.5/fast bound instead of
        // paying the exact pass. Confirm from the LOOSEST fast bound down (stillSurviving preserves that order)
        // so the over-incumbent cell surfaces first. VERDICT-PRESERVING: a ProvenOptimal request (every
        // survivor's exact ≤ incumbent) never breaks, so it confirms every still-surviving cell exactly; only a
        // lost-badge request stops early, and its ProvenWithin bound stays a sound global upper bound — mixing
        // fast/tier-1.5/exact per cell is already the ledger's documented semantics. (We deliberately do NOT also
        // skip the exact pass by a fast-vs-incumbent MARGIN: that relies on measured tightness, legitimately
        // loose on crit-band / coupling shapes, so it could flip a true ProvenOptimal to ProvenWithin. tier-1.5
        // clears only on a COMPUTED bound ≤ incumbent, never on a margin — so it never causes a false negative.)
        for (a in stillSurviving) {
            // Two-tier speed: tier-1.5's per-(cell, world) per-crit-step rows prune this exact pass's
            // c-loop for FREE (the step-1 DP already ran above) — value/provenance byte-identical.
            val mph =
                exactForCells(scenario, listOf(a), tierThreads(CertTier.EXACT), provOut = provByCell, ubByWorldCell = tier15.perCByCell, applyAux = false).getValue(a)
            if (mph == Long.MAX_VALUE) {
                exactBailed += a
                continue // exact bailed ⇒ keep tier-1.5/fast (still sound), not a tier-2 confirm
            }
            val obj = scale(a, mph)
            exactObj[a] = obj
            exactFreshRaw[a] = mph
            if (obj > incumbentObjective) break
        }
    } else {
        // Oracle / forceTier2All path: no tier-1.5 ran, so no free per-c bounds — the exact loops run
        // unpruned (a per-(cell, world) bound recompute was MEASURED to cost more than it saves).
        val exactRaw = exactForCells(scenario, survivors, tierThreads(CertTier.EXACT), provOut = provByCell, applyAux = false)
        for ((a, mph) in exactRaw) {
            if (mph == Long.MAX_VALUE) {
                exactBailed += a
            } else {
                exactObj[a] = scale(a, mph)
                exactFreshRaw[a] = mph
            }
        }
    }

    // v48: floor every value computed in THIS run at the aux bound — exactly the per-tier floor v44 applied inside each
    // pass (`max(value, aux)`, a bail on either side) — so every reported value is unchanged; only its timing moved.
    // An aux bail on a FAST value bails the whole shape (as the v44 fast pass did); on a tier-1.5 / exact value it
    // drops that tier's confirm for the cell (as a bailed pass did), which keeps its next sound bound.
    val timeAuxWaitStart = if (timingEnabled) System.currentTimeMillis() else 0L
    val freshFast = freshFastRaw
    if (freshFast != null || tier15FreshRaw.isNotEmpty() || exactFreshRaw.isNotEmpty()) {
        val auxThreads = tierThreads(CertTier.FAST)
        val prefetch = auxPrefetch
        val aux = if (prefetch != null) prefetch.get() else certifierAuxFloor(scenario, cellCount) { tierThreads(CertTier.FAST) }
        if (aux != null) {
            if (freshFast != null) {
                for (a in 0 until cellCount) {
                    val floored = floorAux(freshFast[a], aux, a, auxThreads)
                    if (floored == Long.MAX_VALUE) return CertLedger(emptyMap(), (0 until cellCount).toSet(), emptySet(), null)
                    fastObj[a] = scale(a, floored)
                }
            }
            for ((a, raw) in tier15FreshRaw) {
                val floored = floorAux(raw, aux, a, auxThreads)
                if (floored == Long.MAX_VALUE) tier15Obj.remove(a) else tier15Obj[a] = scale(a, floored)
            }
            for ((a, raw) in exactFreshRaw) {
                val floored = floorAux(raw, aux, a, auxThreads)
                if (floored == Long.MAX_VALUE) {
                    exactObj.remove(a)
                    exactBailed += a
                } else {
                    exactObj[a] = scale(a, floored)
                }
            }
        }
    }
    val timeAuxWaitMs = if (timingEnabled) System.currentTimeMillis() - timeAuxWaitStart else 0L
    // B4: the incumbent-independent fast array (keyed by cell, aux floor included), exposed for the session cache so a
    // re-search with a different incumbent can recompute the elimination boundary without re-running the fast DP.
    val fastObjectives = (0 until cellCount).associateWith { fastObj[it] }

    if (timingEnabled) {
        val total = System.currentTimeMillis() - timeStart
        System.err.println(
            "CERT_TIMING fastMs=$timeFastDoneMs tier15Ms=${(timeTier15DoneMs - timeFastDoneMs).coerceAtLeast(0)} " +
                "exactMs=${(total - maxOf(timeTier15DoneMs, timeFastDoneMs) - timeAuxWaitMs).coerceAtLeast(0)} auxWaitMs=$timeAuxWaitMs totalMs=$total " +
                "survivors=${survivors.size} exactCells=${exactObj.size}"
        )
    }
    val cellObjectives = LinkedHashMap<Int, Long>()
    // Tightest available sound bound per cell: exact ≤ tier-1.5 ≤ fast. (A cell absent from all three maps is an
    // eliminated non-survivor ⇒ its fast bound, ≤ incumbent, carries.)
    for (a in 0 until cellCount) cellObjectives[a] = exactObj[a] ?: tier15Obj[a] ?: fastObj[a]
    return CertLedger(
        cellObjectives,
        emptySet(),
        exactObj.keys.toSet(),
        cellObjectives.values.maxOrNull(),
        fastObjectives,
        exactBailed,
        tier15Obj,
        // Only exactly-confirmed cells carry provenance; a cell dropped from [exactObj] on the flood-control break
        // (an exact bail) is not added. Restrict to [exactObj] keys so the map never outlives its tier-2 cells.
        provByCell.filterKeys { it in exactObj }
    )
}

/**
 * The backtracked composition of a cell's winning certificate state: human-readable [lines] plus the E8 item-A
 * STRUCTURED provenance [itemIds] (the winning composition's equipmentIds). [itemIds] is empty when the certifier
 * bails (a diagnostic-only [lines]) — the E8 seam then falls back, which is sound.
 */
internal data class CertExplain(
    val lines: List<String>,
    val itemIds: List<Int>,
)

/**
 * PROVENANCE (diagnostics): explain the winning certificate state of [apTarget] — the same worlds as
 * [certifyMaxPerHitAtAp] are enumerated, the winning (world, crit-step) is re-run in explain mode, and
 * the backtracked composition (items, subs, skill allocation, budget cover) is returned as text.
 */
internal fun StatBuilder.certifyExplainAtAp(
    scenario: DamageScenario,
    apTarget: Int,
): CertExplain {
    val worlds =
        certifierWorlds(scenario)
            ?: return CertExplain(listOf("cell $apTarget: certifier bails (unsupported sub shape — no worlds)"), emptyList())
    var bestVal = -1L
    var bestWorld: CertWorld? = null
    var bestWorldC = -1
    for (w in worlds) {
        val cOut = IntArray(1) { -1 }
        val v = certifyMaxPerHitAtApPass(scenario, apTarget, w.conv, w.cs, w.csExcluded, w.wr, requirementBundle = w.bundle, winningCOut = cOut)
        if (v == Long.MAX_VALUE) {
            return CertExplain(
                listOf("cell $apTarget: certifier bails (world conv=${w.conv?.name?.en} cs=${w.cs?.name?.en} wr=${w.wr})"),
                emptyList()
            )
        }
        if (v > bestVal) {
            bestVal = v
            bestWorld = w
            bestWorldC = cOut[0]
        }
    }
    val w = bestWorld ?: return CertExplain(listOf("cell $apTarget: no world produced a state"), emptyList())
    val out = mutableListOf<String>()
    val ids = mutableListOf<Int>()
    certifyMaxPerHitAtApPass(scenario, apTarget, w.conv, w.cs, w.csExcluded, w.wr, requirementBundle = w.bundle, explainC = bestWorldC, explainOut = out, explainItemIds = ids)
    return CertExplain(out, ids)
}

/**
 * E8 item A (perf): the same backtrack as [certifyExplainAtAp] but WITHOUT the N-worlds scan — the winning
 * (world, crit-step) was captured for free during the badge's exact pass ([CellProvenance]) and cached, so this
 * replays only that ONE pass. That collapses the E8 fast-path's provenance cost from the whole scan (~minutes at
 * high level) to a single crit-step DP (~seconds). A stale/out-of-range pointer (should not happen — the cache key
 * pins [WakfuBuildSolver.CERTIFIER_VERSION], and a world-enumeration change bumps it) returns empty ⇒ the seam
 * falls back to the full [certifyExplainAtAp], which is sound.
 */
internal fun StatBuilder.certifyExplainAtApFromProvenance(
    scenario: DamageScenario,
    apTarget: Int,
    provenance: CellProvenance,
): CertExplain {
    val worlds =
        certifierWorlds(scenario)
            ?: return CertExplain(listOf("cell $apTarget: certifier bails (unsupported sub shape — no worlds)"), emptyList())
    val w =
        worlds.getOrNull(provenance.worldIndex)
            ?: return CertExplain(listOf("cell $apTarget: provenance world ${provenance.worldIndex} out of range (${worlds.size})"), emptyList())
    val out = mutableListOf<String>()
    val ids = mutableListOf<Int>()
    certifyMaxPerHitAtApPass(scenario, apTarget, w.conv, w.cs, w.csExcluded, w.wr, requirementBundle = w.bundle, explainC = provenance.c, explainOut = out, explainItemIds = ids)
    return CertExplain(out, ids)
}

/**
 * One certifier pass (see [certifyMaxPerHitAtAp]). [convTaken] = null certifies the no-conversion
 * world (conversion `moved` terms dropped). Non-null FORCE-takes that CONVERSION sub: it consumes the
 * slot its rarity dictates — a NORMAL one charges the normal cap (subCap − 1), an EPIC/RELIC one its
 * dedicated rarity slot (the matching rarity stage is skipped and the harvest requires an equipped
 * epic/relic item) — its condition gates every harvested state via
 * [subAllowedAt], and every pre-sub critM source is folded into mastery at `percent` — ceiling per
 * source, ≥ the model's single floored total, so the certified value stays an upper bound.
 */
internal fun StatBuilder.certifyMaxPerHitAtApPass(
    scenario: DamageScenario,
    apTarget: Int,
    convTaken: Sublimation?,
    // World C: this CRITICAL_MASTERY_AT_MOST≤0 budget sub (Critical Secret) force-taken — its crit
    // joins the budget, every PRE-COMBAT critM source is zeroed (satisfying its condition), and it
    // consumes the epic sub slot. [critSecretExcluded]: the same sub EXCLUDED from this world's
    // budget (worlds A/B when C exists — C covers its takers, so exclusion is sound and tight).
    critSecret: Sublimation? = null,
    critSecretExcluded: Sublimation? = null,
    // World W: NO_OFFHAND_OR_TWO_HANDED subs allowed, weapon slot limited to {empty, one-handed}.
    // false: those subs excluded, weapons free (the two worlds jointly cover every build).
    weaponsRestricted: Boolean = false,
    // v44 AUX worlds ([certifierAuxWorlds]) — fast tier only. SECONDARY-CAPPED world N: the Neutralité-family subs
    // ([isSecondaryCapDroppedSub]) are KEPT and every mastery source is re-valued under their `secondary masteries
    // ≤ 0` budget (the derivation sits with the value maps below).
    secondaryCapped: Boolean = false,
    // BLOCK-ASSUMED world M: this EPIC/RELIC block sub ([isBlockWorldSub]) is force-taken with its untracked block
    // condition assumed satisfiable — credited through the forced-sub constants exactly like an unconditional
    // forced sub (its DI → the DI constant, its start-of-combat crit → the free forced crit).
    assumedSub: Sublimation? = null,
    // v48 RELAXED capped aux world ([certifierAuxPlan]) only. [weaponsRelaxed]: the NO_OFFHAND_OR_TWO_HANDED subs are
    // allowed AND the weapon slot stays free — the union of both weapon worlds (an over-count). [freeCreditSubs]: subs
    // credited like an unconditional forced sub (DI / mastery / crit-mastery constants, start-of-combat crit) WITHOUT
    // any slot or rarity occupancy, their condition assumed satisfiable — only ever an over-count; the pass bails on
    // any shape where the credit could LOWER a value (a negative line, permanent crit or AP, a ramp, a conversion).
    weaponsRelaxed: Boolean = false,
    freeCreditSubs: List<Sublimation> = emptyList(),
    // v57 REQUIRES world split ([CertWorld.bundle]): null = unsplit, false = no requiring item, true = the bundle world.
    requirementBundle: Boolean? = null,
    // PROVENANCE (diagnostics): when [explainC] is set, only that crit-step runs, the frontier is
    // snapshotted after every DP stage, and the winning point is backtracked to the concrete
    // item/sub/skill choices that compose it — appended to [explainOut]. [winningCOut] (size ≥ 1)
    // receives the winning crit-step of a normal run so the caller knows which c to explain.
    explainC: Int? = null,
    explainOut: MutableList<String>? = null,
    // E8 item A: the parallel STRUCTURED provenance — the winning composition's equipmentIds (item stages only),
    // so the E8 fast-path recovers the items as typed ids instead of regex-parsing [explainOut]'s `slot:` strings.
    explainItemIds: MutableList<Int>? = null,
    winningCOut: IntArray? = null,
    // FAST tier-1 mode (P2): when non-null, skip the exact per-c loop and instead run ONE shared 4-D
    // DP, harvesting a SOUND upper bound for every AP cell `0 until fastCellCount` into this array
    // (returns 0L; the caller reads the array). [apTarget] must be the loosest cell (fastCellCount-1)
    // so the shared DP's AP ceiling covers every cell. The exact path is unchanged when this is null.
    fastAllCellsOut: LongArray? = null,
    fastCellCount: Int = 0,
    // B7 tier-1.5: the c-grid segment step for the fast pass. The default coarse step (P2.6) folds graw at
    // each segment's TOP crit (a sound over-count); passing 1 makes every segment width-1, so the graw fold
    // is EXACT per crit level — a strictly TIGHTER-or-equal, still-sound bound (`fast ≥ tier1.5 ≥ exact`).
    fastCSegmentStep: Int = FAST_C_SEGMENT_STEP,
    // Two-tier speed: when non-null (fast mode only, a size-1 holder), the pass allocates a
    // `LongArray(cEnumMax + 1)` into `holder[0]` and ALSO harvests the per-CRIT-STEP maximum for the TOP
    // cell (`fastCellCount - 1`) into it — `holder[0][c] ≥` this shape's exact dp(c) at that cell when
    // [fastCSegmentStep] == 1 (same graw fold per c, relaxed state space). A holder (not a caller array)
    // because cEnumMax is pass-internal. Tier-1.5 harvests this for free; the ledger threads it back in
    // as [cPruneUbIn] for the SAME (cell, world) exact pass.
    fastPerCOutHolder: Array<LongArray?>? = null,
    // Two-tier speed (exact mode only): a caller-supplied SOUND per-crit-step upper bound on this very
    // pass's dp(c) — the SAME (cell, world) tier-1.5 harvest ([fastPerCOut]) — used to prune the c-loop.
    // Alignment is the caller's contract: the bound must come from a step-1 fast pass with IDENTICAL
    // (apTarget, world) args, else it is not a sound bound for this pass. Null ⇒ the plain ascending loop.
    cPruneUbIn: LongArray? = null,
    // Cross-world prune (exact mode, only alongside [cPruneUbIn]): a live read of a value some OTHER world of the SAME
    // cell already reached. The cell's exact bound is the max over its worlds, so a crit step with `ub[c] < floor` can
    // never raise it (`dp(c) ≤ ub[c] < floor ≤ max`) and is skipped like a step below this pass's own best — the seed
    // included. Value- and provenance-identical for the cell: a world whose own max reaches the cell max never has its
    // max-achieving steps skipped (the floor never exceeds the cell max); only worlds that cannot win report less.
    cPruneFloor: (() -> Long)? = null,
    // Floor speed (fast mode, ALL-cells tier-1 run): when non-null (a size-1 holder), the pass allocates
    // `Array(fastCellCount) { LongArray(cEnumMax + 1) }` into `holder[0]` and harvests the per-(cell,
    // crit-step) maximum for EVERY cell — each entry is a sound `≥ dp_exact(cell, c)` (graw folded at the
    // segment top ≥ its value at any c in the segment; the full-ceiling DP explores a superset of the
    // cell-pinned state space). The ledger threads a (world, cell) row into tier-1.5 as [fastSegmentSkipUb].
    fastPerCellCOutHolder: Array<Array<LongArray>?>? = null,
    // Floor speed (fast mode, single-cell tier-1.5 run): tier-1's step-8 per-c row for THIS (cell, world)
    // plus the raw threshold at-or-below which a value cannot exceed the incumbent once scaled. A segment
    // whose row values all sit `≤` the threshold is SKIPPED — its step-1 value is `≤` the row there, so it
    // can never cross the incumbent and the CLEARING DECISION is provably identical; the (sound, step-8)
    // row values are carried into the outputs instead. CONTRACT: under a skip only the TOP cell's outputs
    // ([fastAllCellsOut]`[fastCellCount-1]`, [fastPerCOutHolder]) are meaningful — lower cells are
    // silently under-harvested — so only the single-cell tier-1.5 caller may pass this.
    fastSegmentSkipUb: LongArray? = null,
    fastSkipBelowRaw: Long = Long.MIN_VALUE,
    // Dead-label filter (fast mode): the caller reads NO output of a cell below this one ([fastAllCellsOut], the per-c
    // rows) — the single-cell tier-1.5 caller passes its cell. With the filter on, those cells are neither explored
    // nor harvested (their outputs stay 0); with it off the parameter is ignored. 0 = every cell is read.
    fastLowestReadCell: Int = 0,
): Long {
    // Cancellation used to be polled in the exact pass only, so a cancelled certificate ran its whole fast and tier-1.5
    // passes out (minutes at level 200 / 245, on every core once the search had ended). Polled here (every pass) and in the
    // fast pass's segment and stage loops: a bail — sound, and a cancelled run is never surfaced nor cached
    // ([WakfuBuildSolver.maxDamageCertificate] returns null).
    if (certifierCancelled()) return Long.MAX_VALUE
    // A search model's count classes ([RuneModel.countClasses]) are not mirrored per carrier: never certify one (the
    // certificates build their own per-carrier model; this guard only keeps a misuse sound).
    if (runeModel.countClasses.isNotEmpty()) return Long.MAX_VALUE
    val mastery = damagePreMasteryTerms(scenario) ?: return Long.MAX_VALUE
    if (skillTerms.percent[Characteristic.MASTERY_CRITICAL].orEmpty().isNotEmpty()) return Long.MAX_VALUE
    if (skillTerms.percent[Characteristic.DAMAGE_INFLICTED].orEmpty().isNotEmpty()) return Long.MAX_VALUE
    if (skillTerms.percent[Characteristic.ACTION_POINT].orEmpty().isNotEmpty()) return Long.MAX_VALUE
    if (skillTerms.percent[Characteristic.CRITICAL_HIT].orEmpty().isNotEmpty()) return Long.MAX_VALUE
    // Forced subs (P5.3): the blanket bail is narrowed to a per-sub shape guard near `subEntries` below —
    // a creditable forced sub is applied via constants + a slot charge; every unhandled shape still bails.
    // Best-element-concentration / per-stat-step subs (added after this certifier was written) are NOT
    // bailed: their Damage-Inflicted enters [diTerms] and is folded at each term's MAX contribution
    // below, so the certified value stays a SOUND upper bound (looser, never an under-estimate). Tighten
    // + add covering tests before wiring the certifier into the production proof (see
    // docs/code-review-followups.md).
    val convPercent = convTaken?.conversion?.percent ?: 0

    // Ceiling per source ⇒ Σ ≥ the model's floor(percent% · preSub total): the converted-mastery gain
    // never under-counts. Residual keeps `x − floor(percent%·x)` per source — likewise ≥ the real
    // leftover. Both exact at percent = 100 (Unraveling).
    fun convGain(x: Long): Long = if (convTaken == null) 0L else Math.ceilDiv(convPercent * x, 100L)

    fun convResidual(x: Long): Long = if (convTaken == null) x else x - Math.floorDiv(convPercent * x, 100L)

    // World C (critSecret taken): every PRE-COMBAT critM source is zeroed — the condition demands a
    // critM-free sheet. Start-of-combat sub critM (cmS) stays: it never feeds the sheet. Otherwise
    // compose with the conversion residual (the two worlds never coexist — both consume the epic slot).
    fun cmWorld(x: Long): Long = if (critSecret != null) 0L else convResidual(x)

    // Conversion moved terms are priced analytically and must be dropped. Every copy leaf and conditional
    // conjunction is seeded 0..1 and registered to its own marginal unit in subByVar/subDerivedVars.
    // Keep those terms: sub maps already contain one exact marginal per socket. An unregistered copy must
    // never leak into passive constants (the historical untracked-domain bug inflated bounds ~2.9e6 times).
    val certifierDroppedVars: Set<IntVar> = conversionMovedVars

    fun dropMoved(terms: List<Term>): List<Term> = if (certifierDroppedVars.isEmpty()) terms else terms.filter { it.variable !in certifierDroppedVars }

    val masteryTerms = dropMoved(mastery.terms)
    val (critMTermsAll, critMBase) = prePercentTermsFor(Characteristic.MASTERY_CRITICAL)
    val critMTerms = dropMoved(critMTermsAll)
    val (diTermsAll, diBase) = prePercentTermsFor(Characteristic.DAMAGE_INFLICTED)
    val diTerms = dropMoved(diTermsAll)
    val (apTermsAll, apBase) = prePercentTermsFor(Characteristic.ACTION_POINT)
    val apTerms = dropMoved(apTermsAll)
    val (critTermsAll, critBase) = prePercentTermsFor(Characteristic.CRITICAL_HIT)
    val critTerms = dropMoved(critTermsAll)

    // ---- TARGET-AWARE rows (CERTIFIER_VERSION 52, [StatBuilder.certifierTargetAware]) ---------------------------------
    // A ledger computed for a HARD-LEG result bounds the TARGETS-MET builds only: the hard leg enforced
    // `actualStat(row) ≥ target` for every required row in the solver's exact arithmetic (`actualStat` = base + items +
    // runes + skills + every sub line + passives — [StatBuilder.prePercentTermsFor]), so its incumbent and every build it
    // could have returned meet each row. A row enforced below therefore only ever drops builds the hard leg excludes —
    // provided each filter reads a SOUND OVER-ESTIMATE of the build's own stat, which is what every row argues:
    //  - AP: a build's AP cell IS its actual AP (items / skills / subs charged exactly, the budget subs filling the gap
    //    to the pin — the existing cell semantics), so a cell below the row holds no targets-met build. The top table
    //    cell is never zeroed (a row above [MAX_ROTATION_AP] is not enforced).
    //  - CC: a build harvested at crit step c has actual crit ≤ c (c is its arithmetic total, start-of-combat and budget
    //    subs included; a free-credited crit only raises c), and a build above the enumerated range is covered at
    //    [cEnumMax] — so steps below the row are skipped, and a row above [cEnumMax] is not enforced.
    //  - MP: a frontier point's mp (items floored at 0, skills exact, staged subs signed) plus [mpRowFree] (base,
    //    passives, every sub MP no DP stage carries at its positive max) ≥ the build's actual MP.
    //  - RANGE: a saturating key digit carries items floored at 0 and the Major range point exactly; base, passives
    //    (floored at 0) and every sub's positive range at max copies are a free constant [rangeRowFree].
    // A row whose axis cannot be priced that way (a %-skill on the stat, a rune carrying it) is simply not enforced —
    // the bound stays target-blind on that axis, as before v52. Off ([certifierTargetAware] false, the soft leg and the
    // free request, or the seam off) every row reads 0 and every filter below is inert: the target-blind certifier bit for bit.
    val targetAware = certifierTargetAware && CertifierTuning.targetAwareEnabled

    fun requiredRow(ch: Characteristic): Long =
        if (!targetAware) {
            0L
        } else {
            params.targetStats
                .filter { it.characteristic == ch && it.target > 0 && it.characteristic.isRequiredMostMasteriesTarget() }
                .maxOfOrNull { it.target.toLong() } ?: 0L
        }
    val apRowTarget = requiredRow(Characteristic.ACTION_POINT).takeIf { it <= MAX_ROTATION_AP } ?: 0L
    // Finalized against [cEnumMax] once it is known ([ccRowTarget]).
    val ccRowRequested = requiredRow(Characteristic.CRITICAL_HIT)
    // MP / RANGE rows need their axis to be exactly trackable: a %-skill on the stat makes the per-source split unsound
    // to price, so the row is simply not enforced (sound — the bound stays the target-blind one on that axis). A rune
    // carrying the stat is checked once the rune shape is known ([mpRowTarget] / [rangeRowTarget]).
    val mpRowRequested = if (skillTerms.percent[Characteristic.MOVEMENT_POINT].orEmpty().isEmpty()) requiredRow(Characteristic.MOVEMENT_POINT) else 0L
    val rangeRowRequested =
        if (CertifierTuning.targetAwareRangeEnabled && skillTerms.percent[Characteristic.RANGE].orEmpty().isEmpty()) {
            requiredRow(Characteristic.RANGE)
        } else {
            0L
        }

    // ---- Rune shapes (v44) ------------------------------------------------------------------------------
    // Three rune models reach this pass:
    //  - none, or the max-damage CHOICE COLLAPSE ([RuneModel.maxDamageChoiceCollapse]): the best M-feeding rune rides
    //    the equip var, the crit-mastery alternative its own bool — mirrored by [rawOptions]' two-option split.
    //    A secondary-capped carrier can instead retain explicit picks (its Pareto set, [MaxDamageRuneReads]), handled
    //    like the GENERAL fold below. The model's choice gates ([RuneModel.choiceGates]) are a search cut this pass
    //    never reads: it bounds a relaxation of the same optimum;
    //  - the GENERAL single-type fold: a target row (HP, a resistance, dodge, lock, initiative, an off-scenario
    //    secondary mastery — even 0-valued) put a non-damage rune stat in the model, so EVERY modeled type is its
    //    own pick bool with `Σ picks = equipped` — or, on a count carrier (below; every carrier once a type is a
    //    threshold read), its own count. The item's own stats form its base Raw and each pick (count vertex) becomes one
    //    per-item OPTION (base + that pick's contribution on every certifier axis). A socket holding an HP /
    //    resistance / dodge rune is an option whose delta is ZERO on every axis — dominated by the best
    //    M-feeding option, which is exactly "credit the best damage rune instead": an over-count, so sound;
    //  - a fold's COUNT CARRIER (CERTIFIER_VERSION 62, [RuneModel.countCarriers]: a carrier offering a type a threshold
    //    reads with a budget — a part-fill can be optimal): its count vars (0..slots, `Σ = slots·equipped`) are handled
    //    like explicit picks, ONE option per type at its full-fill VERTEX (slots · value). That covers every mixed fill:
    //    with every other choice fixed, each pass's valuation of the carrier is CONVEX in its rune counts — linear sums
    //    and `max(0, ·)` clamps of them (Graw at a fixed crit step, world N's per-source `pos(e + d) + pos(k) − (d + k + o)`,
    //    a conversion's per-source ceiling weighted (400 + c) ≥ 5c, Critical Secret's zeroed critM), and no rune feeds
    //    the exact AP / crit / MP / range / rarity axes — so a mixed fill is worth at most its best vertex, which is an
    //    option. Each pass's relaxation is per source and holds for any signed fill, so it bounds the real mixed build;
    //  - the per-stat COUNT model (forced runes / a secondary-cap>0 sub): not mirrored ⇒ bail (further down).
    // No rune feeds AP / crit today; those axes are EXACT per-carrier sums, so a rune there bails.
    val generalRuneFold = runeModel.runeVars.isNotEmpty() && runeModel.singleTypePerItem && !runeModel.maxDamageChoiceCollapse
    // v54: a secondary-capped carrier can keep explicit choices beside other carriers' collapsed
    // defaults. Only explicit picks (and a count carrier's counts, v62) leave the item base; an equip-var alias must keep
    // its item stats.
    val explicitRunePickItems =
        if (runeModel.singleTypePerItem) {
            runeModel.runeVars.keys.filterTo(HashSet()) { e -> equipVars[e] !in runeModel.runeVars.getValue(e).values }
        } else {
            emptySet()
        }
    val runePickVars: Set<IntVar> = explicitRunePickItems.flatMapTo(HashSet()) { runeModel.runeVars.getValue(it).values }
    if (runePickVars.isNotEmpty() && (apTerms.any { it.variable in runePickVars } || critTerms.any { it.variable in runePickVars })) return Long.MAX_VALUE
    // The collapse's crit-mastery swap bools (the crit rune + the suppression of the default M rune): in world N they
    // leave the item base and become a per-item SWAP option ([rawOptions]), exactly like a general-fold pick.
    val collapseRuneVars: Set<IntVar> =
        if (runeModel.maxDamageChoiceCollapse) {
            runeModel.runeVars
                .filterKeys { it !in explicitRunePickItems }
                .flatMapTo(HashSet()) { (equip, perStat) -> perStat.values.filter { it != equipVars[equip] } }
        } else {
            emptySet()
        }
    val runeOnlyVars = if (secondaryCapped) runePickVars + collapseRuneVars else runePickVars

    fun itemOnly(terms: List<Term>): List<Term> = if (runeOnlyVars.isEmpty()) terms else terms.filter { it.variable !in runeOnlyVars }

    // Per general-fold pick var: its contribution on one axis (a 0..1 pick ⇒ maxContribution = max(0, coefficient)).
    fun perPickContribution(terms: List<Term>): Map<IntVar, Long> {
        if (runePickVars.isEmpty()) return emptyMap()
        val out = HashMap<IntVar, Long>()
        for (t in terms) {
            if (t.variable !in runePickVars) continue
            out[t.variable] = (out[t.variable] ?: 0L) + t.maxContribution(tracker.of(t.variable))
        }
        return out
    }

    fun pos(x: Long): Long = maxOf(0L, x)

    // ---- SECONDARY-CAPPED world N (v44): the value maps under the Neutralité-family budget --------------------------
    // Every build this world covers carries an ACTIVE `each secondary mastery ≤ t` sub (t ≤ 0), so its FIRST-TURN read
    // (the condition's own read: items + runes + skills + base + FLAT subs — [firstTurnStat]) holds each of the six ≤ 0,
    // hence S = D + K + O ≤ 0 — the RELAXATION priced below (CERTIFIER_VERSION 56: the per-stat rule would allow a tighter
    // bound — K ≤ 0 alone, and no cross-stat relief from a negative line — left for later, docs/perf-review-backlog.md §E),
    // D the scenario's secondary masteries (summed into M), K critical mastery, O the other secondary masteries.
    // M = 100 + E + D (E elemental) and Graw = (400+c)·max(0, M) + 5c·max(0, K) ≤ (400+c)·(max(0, M) + max(0, K))
    // (5c ≤ 400 + c for c ≤ 100). Splitting every sum by SOURCE s (an item, a rune pick, a skill point, a sub, a
    // constant): max(0, M) ≤ 100 + Σ_s pos(e_s + d_s) and max(0, K) ≤ Σ_s pos(k_s), and −S ≥ 0 may be ADDED
    // (Lagrangian, λ = 1), so for every build of this world
    //     max(0, M) + max(0, K) ≤ 100 + Σ_read s [pos(e_s + d_s) + pos(k_s) − (d_s + k_s + o_s)] + Σ_unread s [pos(e_s + d_s) + pos(k_s)]
    // ⇒ Graw ≤ (400 + c)·M' with M' that sum and NO critical-mastery axis. Typical sources (all lines ≥ 0) are worth
    // e − o: the scenario secondaries and crit mastery are paid by the budget, an off-scenario secondary COSTS it,
    // a negative secondary line (Great Age-Old Staff −596 rear) frees exactly what it gives. UNREAD sources keep full
    // credit: the passives (outside preCombatStat), non-FLAT subs' own effects, the forced-conditional gates. A
    // conversion (critM → elemental) needs nothing extra: it only re-labels PRE-SUB critM, already credited by
    // pos(k_s) — so N covers the builds with no conversion taken. A path that violates S ≤ 0 may score anything;
    // it is a phantom path of a max, so an over-count at worst. Sound for any signed item / rune / sub lines.
    // World N×U (v63, convTaken set): the conversion is active, so the first-turn K is K − moved and S ≤ 0 no longer bounds the
    // pre-sub K. But the rule holds D ≤ 0 on its own and the conversion does not touch it (certifierWorldFacts admits only critical
    // mastery → the scenario element), so −D ≥ 0 alone is added: k is credited, never debited. Sound: the final M' = 100 + E + D +
    // moved and K' = K − moved give max(0, M') + max(0, K') ≤ max(0, 100 + E + D) + Σ_s pos(k_s). O stays out on purpose: it is not in
    // the objective, and a budget D + O ≤ 0 let a negative off-scenario line pay for scenario masteries, which the per-stat rule
    // forbids (it lifted the level-245 ledger 3 % above the normal worlds and lost the proven-optimal badge).
    val capCats = if (secondaryCapped) damageMasteryCategories(scenario) ?: return Long.MAX_VALUE else null
    // The split below treats every NON-FLAT sub as UNREAD, while the model's read does carry a non-FLAT sub's
    // PERMANENT effects ([buildPermanentSubTerms]): harmless when ≥ 0 (unread credit ≥ read credit), an under-count if
    // one were a NEGATIVE secondary mastery (its budget relief would go uncredited). None exists — only FLAT subs carry
    // permanent effects — so bail if one ever appears.
    if (capCats != null &&
        subModel.subVars.keys.any { s ->
            s.kind != SublimationKind.FLAT &&
                s.kind != SublimationKind.COMBAT_CONDITIONAL &&
                s.kind != SublimationKind.CONVERSION &&
                s.effects.filterIsInstance<SublimationEffect.StatEffect>().any { eff ->
                    eff.appliesBeforeCombat &&
                        eff.characteristic.foldedToUsableStat() in SECONDARY_MASTERY_CHARACTERISTICS &&
                        eff.magnitudeAtLevel(subModel.characterLevel) < 0
                }
        }
    ) {
        return Long.MAX_VALUE
    }
    // Review follow-up (CERTIFIER_VERSION 51): the FLAT valuation below prices a whole FLAT sub as a READ source, but a
    // RAMP ([SublimationEffect.PerStatStep]) — [perSubValue] folds its gated var into the sub — lands in the final sheet
    // only, OUTSIDE the first-turn read. A ramp into a secondary mastery would be subtracted from the budget relief it
    // never paid into (`capRead(0, d, k, o) = −o` where the unread credit is `pos(d) + pos(k)`): an under-count. No ramp
    // targets a mastery today (Poids Plume III: MP → DI) — bail if one ever does.
    if (capCats != null &&
        subModel.subVars.keys.any { s ->
            s.kind == SublimationKind.FLAT &&
                s.effects.any { it is SublimationEffect.PerStatStep && it.target.foldedToUsableStat() in SECONDARY_MASTERY_CHARACTERISTICS }
        }
    ) {
        return Long.MAX_VALUE
    }
    val capElemental = capCats?.let { dropMoved(it.elemental) }.orEmpty()
    val capScenarioSecondary = capCats?.let { dropMoved(it.scenarioSecondary) }.orEmpty()
    val capOtherSecondary = capCats?.let { dropMoved(it.otherSecondary) }.orEmpty()

    fun capRead(
        e: Long,
        d: Long,
        k: Long,
        o: Long,
    ): Long = pos(e + d) + pos(k) - (if (convTaken != null) d else d + k + o)

    fun capUnread(
        e: Long,
        d: Long,
        k: Long,
    ): Long = pos(e + d) + pos(k)

    // World N, per rune-only var (a general-fold pick, or the collapse's crit-mastery swap bool): the EXACT sum of its
    // coefficients in [terms] (a picked bool is 1).
    // A pick (0..1) contributes its coefficient; a COUNT carrier's var (0..slots, v62) its full-fill VERTEX, coefficient ·
    // slots — the option "every socket of this type" (see the rune-shape block: the mixed fills in between are bounded
    // by their vertices).
    fun perPickExact(terms: List<Term>): Map<IntVar, Long> {
        if (runeOnlyVars.isEmpty()) return emptyMap()
        val out = HashMap<IntVar, Long>()
        for (t in terms) {
            if (t.variable !in runeOnlyVars) continue
            out[t.variable] = (out[t.variable] ?: 0L) + t.coefficient * tracker.of(t.variable).last
        }
        return out
    }

    val diI = perCarrierContribution(itemOnly(diTerms))
    // World N, per carrier: the category sums of the item's own lines (rune picks are options below).
    // The collapse's default rides the equip var under its OWN characteristic (v54): an elemental
    // default feeds capItemE, never capItemD. Its crit swap suppresses that same category in pickM.
    val capItemE = if (capCats != null) perCarrierExactValue(itemOnly(capElemental)) else emptyMap()
    val capItemD = if (capCats != null) perCarrierExactValue(itemOnly(capScenarioSecondary)) else emptyMap()
    val capItemK = if (capCats != null) perCarrierExactValue(itemOnly(critMTerms)) else emptyMap()
    val capItemO = if (capCats != null) perCarrierExactValue(itemOnly(capOtherSecondary)) else emptyMap()
    val mI: Map<Equipment, Long> =
        if (capCats == null) {
            perCarrierContribution(itemOnly(masteryTerms))
        } else {
            (capItemE.keys + capItemD.keys + capItemK.keys + capItemO.keys).associateWith { e ->
                capRead(capItemE[e] ?: 0L, capItemD[e] ?: 0L, capItemK[e] ?: 0L, capItemO[e] ?: 0L)
            }
        }
    val cmI: Map<Equipment, Long> = if (capCats == null) perCarrierContribution(itemOnly(critMTerms)) else emptyMap()
    // AP/crit are COST dimensions: exact when-equipped sums (negatives kept), NOT optimistic maxes.
    val apI = perCarrierExactValue(apTerms)
    val crI = perCarrierExactValue(critTerms)
    val diS = perSubValue(diTerms)
    val mS: Map<Sublimation, Long>
    val cmS: Map<Sublimation, Long>
    if (capCats == null) {
        mS = perSubValue(masteryTerms)
        cmS = perSubValue(critMTerms)
    } else {
        val eS = perSubValue(capElemental)
        val dS = perSubValue(capScenarioSecondary)
        val oS = perSubValue(capOtherSecondary)
        val kS = perSubValue(critMTerms)
        mS =
            (eS.keys + dS.keys + oS.keys + kS.keys).associateWith { s ->
                val e = eS[s] ?: 0L
                val d = dS[s] ?: 0L
                val k = kS[s] ?: 0L
                // A FLAT sub's effects (permanent and start-of-combat alike) are all in the first-turn read.
                if (s.kind == SublimationKind.FLAT) capRead(e, d, k, oS[s] ?: 0L) else capUnread(e, d, k)
            }
        cmS = emptyMap()
    }
    val apS = perSubValue(apTerms)
    val crS = perSubValue(critTerms)
    // General-fold pick deltas on the value axes. World N re-values the whole OPTION (item + pick — or, under the
    // collapse, item + its crit-mastery SWAP) as one read source — pos() is not additive — and stores its delta over
    // the item-only base.
    val pickDi = perPickContribution(diTerms)
    val pickM: Map<IntVar, Long> =
        if (capCats == null) {
            perPickContribution(masteryTerms)
        } else {
            val eP = perPickExact(capElemental)
            val dP = perPickExact(capScenarioSecondary)
            val kP = perPickExact(critMTerms)
            val oP = perPickExact(capOtherSecondary)
            buildMap {
                for ((equip, perStat) in runeModel.runeVars) {
                    val baseValue = mI[equip] ?: 0L
                    for (v in perStat.values) {
                        if (v !in runeOnlyVars) continue
                        val option =
                            capRead(
                                (capItemE[equip] ?: 0L) + (eP[v] ?: 0L),
                                (capItemD[equip] ?: 0L) + (dP[v] ?: 0L),
                                (capItemK[equip] ?: 0L) + (kP[v] ?: 0L),
                                (capItemO[equip] ?: 0L) + (oP[v] ?: 0L)
                            )
                        put(v, option - baseValue)
                    }
                }
            }
        }
    val pickCm: Map<IntVar, Long> = if (capCats == null) perPickContribution(critMTerms) else emptyMap()

    // Raw stat tuple per carrier / sub: (di, m, critM, ap, crit, epic, relic, mp). graw filled per
    // crit c; mp rides the frontier for MP-sourced ramp valuation (items, subs and rings alike —
    // only base + passive MP stays in the constant [mpFreeMax]).
    data class Raw(
        val di: Long,
        val m: Long,
        val critM: Long,
        val ap: Int,
        val crit: Int,
        val epic: Int,
        val relic: Int,
        val mp: Long = 0L,
        // v52 RANGE row: the option's range, negatives floored at 0; 0 unless the row is tracked.
        val range: Int = 0,
    )

    // P5.3: FORCED subs are always equipped, so they are credited into the pass CONSTANTS (not the
    // optional pools) and charge a sub slot — mirroring `convTaken`. The classification below mirrors
    // [appliesVar] EXACTLY:
    //  • COMBAT_CONDITIONAL: the model credits NOTHING ([buildSublimationTerms] skips the kind) — an
    //    equipped-but-inert sub. Zero credit here too; the slot charge (subCap) and the epic/relic
    //    occupancy (forcedEpicPlain/forcedRelicPlain) still apply.
    //  • No condition, or an UNSUPPORTED condition type: the model credits the effects unconditionally
    //    on the pinned subVar. DI/mastery/critM fold into the value constants; crit/AP into the STATE
    //    axes — the permanent part into critConst/apConst (feeding both the c/AP arithmetic and the
    //    pre-combat condition windows), start-of-combat crit into a free, always-present crit budget
    //    (`forcedStartCritTotal`: widens the item-crit band + the AT_MOST hiding capacity, reduces the
    //    optional budget gap, and extends cEnumMax — it can never feed a pre-combat window).
    //  • A SUPPORTED condition: gated per harvested state in the EXACT pass (same [subAllowedAt] gate
    //    the choosable subs use, matching the model's `subVar ∧ condHolds`; the slot stays charged
    //    either way) and credited UNCONDITIONALLY in the FAST pass (sound over-count; keeps
    //    `fast ≥ exact`). Each credit axis is clamped ≥ 0: a NEGATIVE conditional effect credited at a
    //    state whose builds may BREAK the condition would under-count them — the clamp only ever
    //    raises the bound. NO_OFFHAND_OR_TWO_HANDED is world-split exactly like the optional keptSubs:
    //    full constant credit in the weapons-restricted world (every build there satisfies it), inert
    //    in the free world (its satisfying builds are covered by the restricted world).
    // Bails (sound): a forced perStatStep ramp (Featherweight — its valuation is not folded for forced
    // subs), start-of-combat AP, negative start-of-combat crit, and a supported-conditional sub
    // carrying crit/AP (a state axis cannot be gated per condition).
    // NOTE: a forced conditional sub's terms ride its GATED var, attributed back to the sub through
    // [subDerivedVars] (tracked [0,1]) — [perSubValue] keeps their optimistic interval maximum.
    // v44 world M: the assumed block sub rides the forced machinery (slot + rarity occupancy, constants).
    // Every forced shard is pinned at the chosen level: put all of its exact marginals into the
    // constants/condition credits and charge every carrier. No optional copies can raise that level.
    val forcedIds = subModel.forced.map { it.stateId }.toSet()
    val forcedUnits = subModel.forced + subByVar.filterKeys { it !in subModel.subVars.values }.values.filter { it.stateId in forcedIds }
    val forcedSubs = if (assumedSub == null) forcedUnits else forcedUnits + assumedSub
    // A forced CONVERSION / CRITICAL-SECRET sub is handled by ITS world (convTaken/critSecret): the
    // world charges its slot, gates its condition and applies its effect — it must not double-enter
    // the plain forced credits/charges below. [certifierWorlds] guarantees such a sub only ever
    // reaches a pass as the world's own special.
    val forcedPlainSubs = forcedSubs.filter { it != convTaken && it != critSecret }
    // A forced EPIC/RELIC plain sub occupies THE ≤1 epic/relic sub slot of its rarity: the choosable
    // rarity-sub stages are emptied below, and every harvested state must host the carrier item.
    val forcedEpicPlain = forcedPlainSubs.any { it.rarity == SublimationRarity.EPIC }
    val forcedRelicPlain = forcedPlainSubs.any { it.rarity == SublimationRarity.RELIC }
    // Pre-combat-condition split (mirrors [preCombatStat] / [permanentSubTermsByStat]): only PERMANENT
    // (appliesBeforeCombat) sub crit/AP shows on the character sheet, so only it feeds a build-static
    // start-of-combat condition — a start-of-combat crit still reaches the in-combat total c.
    val permCritByVar = permanentSubTermsByStat[Characteristic.CRITICAL_HIT].orEmpty().associate { it.variable to it.coefficient }
    val permApByVar = permanentSubTermsByStat[Characteristic.ACTION_POINT].orEmpty().associate { it.variable to it.coefficient }

    fun permCritOf(sub: Sublimation) = subByVar.entries.filter { it.value == sub }.sumOf { permCritByVar[it.key] ?: 0L }

    fun permApOf(sub: Sublimation) = subByVar.entries.filter { it.value == sub }.sumOf { permApByVar[it.key] ?: 0L }

    // Valuing a derived negative gate optimistically can yield zero. Its AP/crit axis still requires
    // condition-aware state machinery, so detect the term itself before deciding whether to bail.
    fun hasConditionalStateAxis(sub: Sublimation) =
        (apTerms + critTerms).any { term ->
            term.coefficient != 0L && (subByVar[term.variable] == sub || subDerivedVars[term.variable] == sub)
        }

    var forcedDiConst = 0L
    var forcedMConst = 0L
    var forcedCmConst = 0L
    var forcedPermCritTotal = 0L
    var forcedStartCritTotal = 0L
    var forcedPermApTotal = 0L
    val forcedCondCredits = mutableListOf<Pair<Sublimation, Raw>>()
    for (sub in forcedPlainSubs) {
        // A forced WORLD-SPECIAL (CONVERSION / the CS shape) in a world where it is NOT taken is
        // EQUIPPED-BUT-INERT: its slot is charged (subCap below), it is out of every optional
        // pool/budget (keptSubs / csExcluded), and its effect is zero by definition — nothing to
        // credit. [certifierWorlds] guarantees the special-ACTIVE builds get their own world.
        val inertSpecial =
            sub.kind == SublimationKind.CONVERSION ||
                (
                    sub.condition?.type == SublimationConditionType.CRITICAL_MASTERY_AT_MOST &&
                        (sub.condition?.value ?: 0) <= 0
                )
        if (inertSpecial) continue
        // Equipped-but-inert: zero model credit, slot + rarity occupancy already charged.
        if (sub.kind == SublimationKind.COMBAT_CONDITIONAL) continue
        if (sub.perStatStep != null) return Long.MAX_VALUE
        val di = diS[sub] ?: 0L
        val m = mS[sub] ?: 0L
        val cm = cmS[sub] ?: 0L
        val ap = apS[sub] ?: 0L
        val cr = crS[sub] ?: 0L
        val cond = sub.condition
        when {
            // The assumed block sub's condition reads block — not a certifier axis — so it is credited as
            // satisfiable (over-count), exactly like an unsupported-condition forced sub.
            cond == null || cond.type !in SUPPORTED_SUB_CONDITIONS || sub == assumedSub -> {
                val permCrit = permCritOf(sub)
                val startCrit = cr - permCrit
                // A negative start-of-combat crit would let the sheet crit exceed the in-combat total
                // c, breaking the pre-combat window bounds — no such sub exists; bail if one appears.
                if (startCrit < 0) return Long.MAX_VALUE
                // Start-of-combat AP has no band/window machinery (Vivacity/Carapace are permanent).
                if (ap != permApOf(sub)) return Long.MAX_VALUE
                forcedDiConst += di
                forcedMConst += m
                forcedCmConst += cm
                forcedPermCritTotal += permCrit
                forcedStartCritTotal += startCrit
                forcedPermApTotal += ap
            }
            cond.type == SublimationConditionType.NO_OFFHAND_OR_TWO_HANDED -> {
                if (hasConditionalStateAxis(sub)) return Long.MAX_VALUE
                if (weaponsRestricted || weaponsRelaxed) {
                    forcedDiConst += di
                    forcedMConst += m
                    forcedCmConst += cm
                }
            }
            else -> {
                if (hasConditionalStateAxis(sub)) return Long.MAX_VALUE
                forcedCondCredits += sub to Raw(di.coerceAtLeast(0L), m.coerceAtLeast(0L), cm.coerceAtLeast(0L), 0, 0, 0, 0)
            }
        }
    }
    // v48 relaxed aux world: the free credits (see [freeCreditSubs]). A sub here is never also forced or kept (the
    // caller excludes it from the pools), and only its NON-NEGATIVE value lines and start-of-combat crit are added —
    // raising di / m / critM and the in-combat crit only raises the bound, while start-of-combat crit never reaches a
    // pre-combat condition window. Anything that could lower a value or move an AP cell bails.
    for (sub in freeCreditSubs) {
        if (sub in forcedSubs || sub.kind == SublimationKind.CONVERSION || sub.kind == SublimationKind.COMBAT_CONDITIONAL || sub.perStatStep != null) {
            return Long.MAX_VALUE
        }
        val di = diS[sub] ?: 0L
        val m = mS[sub] ?: 0L
        val cm = cmS[sub] ?: 0L
        val cr = crS[sub] ?: 0L
        if (di < 0L || m < 0L || cm < 0L || cr < 0L || permCritOf(sub) != 0L || (apS[sub] ?: 0L) != 0L || permApOf(sub) != 0L) return Long.MAX_VALUE
        forcedDiConst += di
        forcedMConst += m
        forcedCmConst += cm
        forcedStartCritTotal += cr
    }
    val forcedCondDiTotal = forcedCondCredits.sumOf { it.second.di }
    val forcedCondMTotal = forcedCondCredits.sumOf { it.second.m }
    val forcedCondCmTotal = forcedCondCredits.sumOf { it.second.critM }
    // Skill points are a per-branch SHARED pool (addSkillConstraints: Σ branch points ≤ pool), so the
    // certifier cannot fold each objective skill stat at its individual max — that over-allocates the
    // pool (e.g. Luck's 61 pts can't be 20 crit AND 61 critM at once). Split skill contributions into
    // the PASSIVE constant part (base + always-on passives) which stays a constant, and the SKILL-VAR
    // part which is folded into the DP per branch as a pseudo-slot (below) so the allocation is solved
    // jointly with items/subs. mastery/critM may also reach the constant via passives — kept general.
    val skillVarSet = skillVars.values.toSet()

    fun passivePart(terms: List<Term>): Long {
        var sum = 0L
        for (t in terms) {
            if (carrierByVar[t.variable] != null ||
                subByVar[t.variable] != null ||
                subDerivedVars[t.variable] != null ||
                t.variable in skillVarSet
            ) {
                continue
            }
            val d = tracker.of(t.variable)
            sum += t.maxContribution(d)
        }
        return sum
    }
    // The conversion reads preSubStat(from) = the BASE constant + item/rune/skill sources — passives
    // and other subs' critM enter the sheet after it, so only critMBase converts here; the item/rune
    // part converts per-Raw ([convertRaw]) and the skill part per-point (branchInfos).
    // Forced-sub unconditional credits fold in as constants: they are always equipped, so their
    // value effects are part of every state's baseline and their PERMANENT crit/AP is part of the
    // sheet floor every pre-combat window reads. Forced-sub critM is NOT world-converted: a
    // conversion reads preSubStat (no subs) and world C zeroes only PRE-COMBAT critM sources — a
    // start-of-combat sub critM legally survives both.
    // World N (v44): the character's base values are a READ source; the passives are not in the condition's read ⇒
    // UNREAD (elemental, scenario-secondary and critical mastery all keep their credit). The 100 rides outside both.
    val mConst =
        if (capCats == null) {
            mastery.constant + passivePart(masteryTerms) + convGain(critMBase) + forcedMConst
        } else {
            100L +
                capRead(capCats.elementalConst - 100L, capCats.scenarioSecondaryConst, critMBase, capCats.otherSecondaryConst) +
                capUnread(passivePart(capElemental), passivePart(capScenarioSecondary), passivePart(critMTerms)) +
                forcedMConst
        }
    val diConst = diBase + passivePart(diTerms) + forcedDiConst
    val critMConst =
        if (capCats == null) {
            cmWorld(critMBase) + (if (critSecret != null) 0L else passivePart(critMTerms)) + forcedCmConst
        } else {
            0L
        }
    val critConst = critBase + passivePart(critTerms) + forcedPermCritTotal
    val apConst = apBase + passivePart(apTerms) + forcedPermApTotal

    // ---- MP plumbing for MP-sourced DI ramps (Featherweight) ---------------------------------------
    // The ramp's value depends on the build's MP, which competes with MASTERY for the same item slots —
    // a coupling visible only when item MP rides the (di, graw, mp) frontier itself (an item set that
    // maxes mastery is not the one that maxes MP; every aggregate MP bound stayed loose). Item MP is
    // carried per Raw; everything item-independent — base, passives, skills, subs, and the rings' MP
    // (the ring stage collapses to graw) — folds into [mpFreeMax] at its own sound max. Disabled
    // (ramps keep their tracked optimistic cap) when %-MP skills make the split unsound to price.
    val hasMpRampSubs = subModel.subVars.keys.any { it.perStatStep?.source == Characteristic.MOVEMENT_POINT }
    val mpRampEnabled = hasMpRampSubs && skillTerms.percent[Characteristic.MOVEMENT_POINT].orEmpty().isEmpty()
    // v52 MP row: the frontier's mp axis is needed for the row filter too (the same plumbing; no ramp valuation without a
    // ramp). A general-fold rune pick carrying MP would need a per-option MP delta — no rune does; the row is then simply
    // not enforced (the ramp keeps its own bail below).
    val mpTermsAndBase = if (mpRampEnabled || mpRowRequested > 0) prePercentTermsFor(Characteristic.MOVEMENT_POINT) else null
    val mpRowTarget =
        if (mpRowRequested > 0 && mpTermsAndBase != null && dropMoved(mpTermsAndBase.first).none { it.variable in runePickVars }) mpRowRequested else 0L
    val mpAxisEnabled = mpRampEnabled || mpRowTarget > 0
    val mpI: Map<Equipment, Long>
    val mpS: Map<Sublimation, Long>
    val mpSkillByVar: Map<IntVar, Long>
    val mpFreeMax: Long
    // v52 MP row: the item-independent MP no DP stage carries and [mpFreeMax] leaves out — credited on top of a frontier
    // point's mp by the row filter only (never by the ramp valuation, which stays value-exact):
    //  - the positive MP of NORMAL subs with NO damage line at all (they never enter the staged pools), top slots at max
    //    copies;
    //  - a world's force-taken specials (conversion / Critical Secret) and the relaxed aux world's slot-free credits, at
    //    their positive MP;
    //  - a CONDITIONAL forced sub's MP at its positive part instead of its signed value (a broken condition zeroes it).
    // None of these carries MP in the shipped catalog; each keeps the row's over-estimate sound if one ever does.
    var mpRowExtraFree = 0L
    if (mpAxisEnabled) {
        val (mpTermsAll, mpBase) = checkNotNull(mpTermsAndBase)
        val mpTerms = dropMoved(mpTermsAll)
        // No rune carries MP (a general-fold pick on the ramp's source axis would need a per-option MP delta).
        if (mpTerms.any { it.variable in runePickVars }) return Long.MAX_VALUE
        mpI = perCarrierContribution(mpTerms)
        // Sub MP rides the sub's own Raw (arrives only WITH the sub — Swiftness II's +1 MP no longer
        // splits from its −10 DI); skill MP is a priced branch-cell axis; ring MP rides the explicit
        // ring options. mpFreeMax keeps only what no DP axis carries: base + passives.
        mpS = perSubValue(mpTerms)
        val skillVarsForMp = skillVars.values.toSet()
        mpSkillByVar =
            mpTerms
                .filter { it.variable in skillVarsForMp }
                .groupBy { it.variable }
                .mapValues { (_, ts) -> ts.sumOf { it.coefficient } }
        // A forced conditional sub whose MP would need per-state gating has no machinery — bail (the ramp's valuation reads
        // the axis exactly; the row alone over-counts it below instead).
        if (mpRampEnabled && forcedCondCredits.any { (mpS[it.first] ?: 0L) != 0L }) return Long.MAX_VALUE
        // FORCED subs' MP is always equipped (Swiftness +1 / Heavy Armor −1): an exact, always-on
        // part of the ramp source. passivePart skips sub-var terms, so this is the only credit.
        val forcedSubMp = forcedPlainSubs.sumOf { mpS[it] ?: 0L }
        // Epic/relic sub MP cannot ride the frontier (their stage runs after the ramp valuation) —
        // keep it free but bounded to the ≤1-epic + ≤1-relic slots (none carries MP today). A slot
        // occupied by a forced plain sub contributes via forcedSubMp instead.
        val mpRaritySubFree =
            subModel.subVars.keys
                .filter { it.rarity != SublimationRarity.NORMAL && it !in forcedSubs }
                .filter { !(it.rarity == SublimationRarity.EPIC && forcedEpicPlain) }
                .filter { !(it.rarity == SublimationRarity.RELIC && forcedRelicPlain) }
                .mapNotNull { mpS[it]?.takeIf { v -> v > 0L } }
                .sortedDescending()
                .take(2)
                .sum()
        mpFreeMax = mpBase + passivePart(mpTerms) + mpRaritySubFree + forcedSubMp
        if (mpRowTarget > 0) {
            val damageSubs = diS.keys + mS.keys + cmS.keys + apS.keys + crS.keys
            val mpOnlySubFree =
                mpS.entries
                    .filter { (s, v) -> v > 0L && s.rarity == SublimationRarity.NORMAL && s !in damageSubs && s !in forcedSubs }
                    .map { (_, v) -> v }
                    .sortedDescending()
                    .take(MAX_NORMAL_SUBLIMATIONS.toInt())
                    .sum()
            val mpSpecialFree = (listOfNotNull(convTaken, critSecret) + freeCreditSubs).distinct().sumOf { maxOf(0L, mpS[it] ?: 0L) }
            val forcedConditionalMpLift =
                forcedPlainSubs.filter { it.condition != null }.sumOf { s ->
                    val v = mpS[s] ?: 0L
                    maxOf(0L, v) - v
                }
            mpRowExtraFree = mpOnlySubFree + mpSpecialFree + forcedConditionalMpLift
        }
    } else {
        mpI = emptyMap()
        mpS = emptyMap()
        mpSkillByVar = emptyMap()
        mpFreeMax = 0L
    }
    // v52 MP row: the item-independent MP the row filter credits on top of a frontier point's mp (see [mpRowExtraFree]).
    val mpRowFree = mpFreeMax + mpRowExtraFree

    // ---- v52 RANGE row: per-source range for the saturating range key dimension of every pass ------------------------
    // Items: exact when-equipped sums, the item's total floored at 0 in [raw] (an over-count of the build's range, sound
    // for a `≥ target` row). Skills: the paired Major "Range and damage" point (per-point range, enumerated like the MP
    // point). Item-independent sources — base, the passives (floored at 0), every sub's positive range at max copies (top
    // slots) — are credited as a FREE constant [rangeRowFree]; the dim then only has to reach `target − free`. A
    // general-fold rune pick carrying range (none does) would need a per-option range delta — the row is not enforced.
    val rangeTermsAndBase = if (rangeRowRequested > 0) prePercentTermsFor(Characteristic.RANGE) else null
    val rangeRowTarget =
        if (rangeTermsAndBase != null && dropMoved(rangeTermsAndBase.first).none { it.variable in runePickVars }) rangeRowRequested else 0L
    val rangeI: Map<Equipment, Long>
    val rangeSkillByVar: Map<IntVar, Long>
    val rangeRowFree: Long
    if (rangeRowTarget > 0) {
        val (rangeTermsAll, rangeBase) = checkNotNull(rangeTermsAndBase)
        val rangeTerms = dropMoved(rangeTermsAll)
        rangeI = perCarrierExactValue(rangeTerms)
        val skillVarsForRange = skillVars.values.toSet()
        rangeSkillByVar =
            rangeTerms
                .filter { it.variable in skillVarsForRange }
                .groupBy { it.variable }
                .mapValues { (_, ts) -> ts.sumOf { it.coefficient } }
        // Latent (CERTIFIER_VERSION 53, the PR #222 review): the RANGE_AT_LEAST exclusion below relies on the excluded sub's
        // OWN +range line staying out of its condition's pre-combat read. But [buildPermanentSubTerms] gates every PERMANENT
        // (`appliesBeforeCombat`) line on the RAW subVar, the sub's own included: such a sub could meet its threshold — and
        // the row — through its own line alone, which the exclusion then drops (an under-count of the build carrying it).
        // The extractor only flags a FLAT sub's lines permanent ("permanent ⟹ FLAT"), so no shipped sub has this shape —
        // bail if one ever does.
        if (subModel.subVars.keys.any { s ->
                s.condition?.type == SublimationConditionType.RANGE_AT_LEAST &&
                    (s.condition?.value ?: 0) >= rangeRowTarget &&
                    s.kind != SublimationKind.COMBAT_CONDITIONAL &&
                    s.kind != SublimationKind.CONVERSION &&
                    s.effects.filterIsInstance<SublimationEffect.StatEffect>().any { eff ->
                        eff.appliesBeforeCombat &&
                            eff.characteristic.foldedToUsableStat() == Characteristic.RANGE &&
                            eff.magnitudeAtLevel(subModel.characterLevel) > 0 &&
                            WakfuBuildSolver.scenarioGateMatches(eff.scenarioGate, params)
                    }
            }
        ) {
            return Long.MAX_VALUE
        }
        val subRangeFree =
            perSubValue(rangeTerms)
                .entries
                .filter { it.value > 0L }
                // A RANGE_AT_LEAST n sub with n ≥ the row is left out of the free credit. It applies only to a build whose
                // PRE-COMBAT range (its condition's read: base + items + runes + skills + the PERMANENT lines of FLAT subs —
                // never a conditional sub's own line, never the passives) is already ≥ n ≥ the row, and the over-estimate
                // below dominates that read source by source (items floored at 0, skills exact, every OTHER sub's positive
                // range credited, passives floored at 0) — so such a build passes the filter without the sub's line. A build
                // that carries it with the condition broken gets nothing from it (the solver gates its line), and every other
                // build gets nothing either. Furie II (+1 range under `range ≥ 4`) is the only such sub; against the GUI's
                // RANGE 4 its exclusion is what makes the row bind.
                .filterNot { (s, _) -> s.condition?.type == SublimationConditionType.RANGE_AT_LEAST && (s.condition?.value ?: 0) >= rangeRowTarget }
                .map { (_, v) -> v }
                .sortedDescending()
                .take(MAX_SUBLIMATIONS_TOTAL.toInt())
                .sum()
        // passivePart = every non-item / non-sub / non-skill source at its max (the selected passives' constants). Floored at
        // 0: the pre-combat read the RANGE_AT_LEAST exclusion above relies on does not see the passives.
        rangeRowFree = rangeBase + maxOf(0L, passivePart(rangeTerms)) + subRangeFree
    } else {
        rangeI = emptyMap()
        rangeSkillByVar = emptyMap()
        rangeRowFree = 0L
    }
    // The range the DP must still find on items + skills; 0 = the row is not enforced (no row, statically met by the
    // free part, or a need beyond [TARGET_AWARE_RANGE_MAX_NEED] — a key dimension that wide would explode the box).
    val rangeNeed =
        (rangeRowTarget - rangeRowFree)
            .coerceAtLeast(0L)
            .toInt()
            .let { if (it > TARGET_AWARE_RANGE_MAX_NEED) 0 else it }
    val rangeTracked = rangeNeed > 0
    if (rangeRowTarget > 0) {
        CertifierTuning.targetAwareRangeFreeForTest.set(rangeRowFree)
        CertifierTuning.targetAwareRangeNeedForTest.set(rangeNeed.toLong())
    }
    // v52 RANGE row: the saturating range key dimension `0..rangeNeed` shared by every pass, as the LOWEST key digit
    // (1 = untracked: every key and cost cell is the target-blind one).
    val rangeDim = if (rangeTracked) rangeNeed + 1 else 1
    // States the RANGE row's suffix-reachability prune drops in this pass — a plain local (flushed once into
    // [CertifierTuning.targetAwareRangePrunedForTest] at the pass's end), never a shared atomic in the DP's hot loop.
    var rangePruned = 0L

    // Per objective-relevant skill var: its per-point contribution to crit / ap / di / mastery / critM
    // (read from the model's own term coefficients), and the points it can take (its cap ∧ the pool).
    data class SkillVarInfo(
        val crit: Int,
        val ap: Int,
        val di: Long,
        val m: Long,
        val critM: Long,
        val cap: Int,
        val mp: Long = 0L,
        // v52 RANGE row: per-point range (the paired Major "Range and damage"); 0 unless tracked.
        val range: Int = 0,
    )

    fun skillCoef(
        terms: List<Term>,
        v: IntVar,
    ): Long = terms.filter { it.variable == v }.sumOf { it.coefficient }

    fun branchInfos(
        chars: List<SkillCharacteristic>,
        pool: Int,
    ): List<SkillVarInfo> =
        chars.mapNotNull { ch ->
            val v = skillVars[ch] ?: return@mapNotNull null
            val crit = skillCoef(critTerms, v)
            val ap = skillCoef(apTerms, v)
            val di = skillCoef(diTerms, v)
            // World N (v44): a skill point is a READ source — re-valued per point (p points ⇒ p× the value, the
            // λ-form is positively homogeneous) like an item line.
            val m =
                if (capCats == null) {
                    skillCoef(masteryTerms, v)
                } else {
                    capRead(skillCoef(capElemental, v), skillCoef(capScenarioSecondary, v), skillCoef(critMTerms, v), skillCoef(capOtherSecondary, v))
                }
            val cm = if (capCats == null) skillCoef(critMTerms, v) else 0L
            val mp = mpSkillByVar[v] ?: 0L
            val rng = if (rangeTracked) (rangeSkillByVar[v] ?: 0L).coerceAtLeast(0L) else 0L
            if (crit == 0L && ap == 0L && di == 0L && m == 0L && cm == 0L && mp == 0L && rng == 0L) {
                null
            } else {
                // Skill critM is a pre-sub source: under a taken conversion its per-point value feeds
                // mastery instead (ceiling per point ≥ the floored total — see convGain).
                SkillVarInfo(crit.toInt(), ap.toInt(), di, m + convGain(cm), cmWorld(cm), minOf(ch.maxPointsAssignable, pool), mp, rng.toInt())
            }
        }

    val cs = params.character.characterSkills
    val skillBranches =
        listOf(cs.strength, cs.intelligence, cs.agility, cs.luck, cs.major)
            .mapNotNull { b ->
                branchInfos(b.getCharacteristics(), b.maxPointsToAssign)
                    .takeIf { it.isNotEmpty() }
                    ?.let { b.maxPointsToAssign to it }
            }
    // The per-branch knapsack assumes ≤1 crit var and ≤1 ap var, and no var mixing a cost dimension
    // (crit/ap) with anything else. True for the current skill tree; bail otherwise (sound fallback).
    for ((_, infos) in skillBranches) {
        if (infos.count { it.crit != 0 } > 1 || infos.count { it.ap != 0 } > 1) return Long.MAX_VALUE
        if (infos.any { (it.crit != 0 || it.ap != 0) && (it.di != 0L || it.m != 0L || it.critM != 0L || it.mp != 0L) }) {
            return Long.MAX_VALUE
        }
        if (infos.any { it.crit != 0 && it.ap != 0 }) return Long.MAX_VALUE
        // The DI prefix credits a DI var by its DI alone, so one also carrying mastery / crit mastery / MP would lose
        // that axis (the Major DI point is pure DI). An MP+graw var's graw is folded at the fast pass's segment-top
        // crit, which is only ≥ its value at every crit of the segment for non-negative lines (the Major MP point is
        // +20). Neither shape exists: bail if one appears.
        if (infos.any { it.di != 0L && (it.m != 0L || it.critM != 0L || it.mp != 0L) }) return Long.MAX_VALUE
        if (infos.any { it.mp != 0L && (it.m < 0L || it.critM < 0L) }) return Long.MAX_VALUE
        // v52 RANGE row: a range-carrying skill var is enumerated on its own with its graw (the paired Major
        // point: +1 range, +40 mastery); one also mixing a cost axis, DI or MP has no builder — bail (sound).
        if (rangeTracked && infos.any { it.range != 0 && (it.di != 0L || it.mp != 0L || it.crit != 0 || it.ap != 0 || it.m < 0L || it.critM < 0L) }) {
            return Long.MAX_VALUE
        }
    }

    // v52 RANGE row: every point split over a branch's range-carrying vars, as `[points, range, graw]` —
    // the [mpGrawSplits] shape on the range axis. Empty need ⇒ the single empty split (cells unchanged).
    fun rangeGrawSplits(
        vars: List<SkillVarInfo>,
        budget: Int,
        cFold: Long,
    ): List<LongArray> {
        var splits = listOf(LongArray(3))
        for (v in vars) {
            val per = (400L + cFold) * v.m + 5L * cFold * v.critM
            splits =
                splits.flatMap { s ->
                    (0..minOf(v.cap.toLong(), budget - s[0]).toInt()).map { k -> longArrayOf(s[0] + k, s[1] + k * v.range, s[2] + k * per) }
                }
        }
        return splits
    }

    // B1 (CERTIFIER_VERSION 49): a skill var carrying MP AND mastery / crit mastery for the SAME point — the paired Major
    // "Movement Point and damage" (+1 MP and +20 elemental mastery). Its MP is a priced axis whenever an MP→DI ramp is
    // modeled ([mpRampEnabled]: Poids Plume III, choosable by default), and there it fits neither list of the branch-cell
    // builders below: the pure-MP list takes no mastery and the graw fill takes no MP. Before v49 it was silently
    // DROPPED — its mastery and the MP it feeds into the ramp both lost, an under-count of every cell whose optimum spends
    // the point (−5.3 % on the repro, and a wrong "proven optimal" badge). Every builder (fast / tier-1.5 [branchCellsF],
    // exact [branchCells], the explain `skills:` options, which the provenance backtrack must find identical) now
    // enumerates these vars on their own: each point taken rides the MP axis AND adds its graw. Without a ramp the MP
    // coefficient is 0 and the var stays in the graw fill, as before.
    fun isMpGrawVar(v: SkillVarInfo) = v.mp != 0L && (v.m != 0L || v.critM != 0L)

    // Every point split over a branch's MP+graw vars, as `[points, mp, graw]`: each var at 0..cap, Σ points ≤ [budget],
    // graw folded at [cFold] like the graw fill. Exhaustive because the two axes trade off (MP for the ramp vs graw from
    // another var), so no greedy order is safe. Tiny on the real tree (the Major MP point, cap 1 ⇒ two splits); a branch
    // without such a var gets the single empty split, so its cells are exactly the pre-v49 ones.
    fun mpGrawSplits(
        vars: List<SkillVarInfo>,
        budget: Int,
        cFold: Long,
    ): List<LongArray> {
        var splits = listOf(LongArray(3))
        for (v in vars) {
            val per = (400L + cFold) * v.m + 5L * cFold * v.critM
            splits =
                splits.flatMap { s ->
                    (0..minOf(v.cap.toLong(), budget - s[0]).toInt()).map { k -> longArrayOf(s[0] + k, s[1] + k * v.mp, s[2] + k * per) }
                }
        }
        return splits
    }

    fun raw(e: Equipment) =
        Raw(
            diI[e] ?: 0,
            mI[e] ?: 0,
            cmI[e] ?: 0,
            // ap/crit are charged EXACTLY, negatives included: flooring a Souvenir's −1 AP at 0 let
            // the DP host it for free, certifying a real AP-14 build into the AP-16 cell.
            (apI[e] ?: 0).toInt(),
            (crI[e] ?: 0).toInt(),
            // The "only one equipped at a time" groups ([Equipment.exclusiveGroup]): the budget is exact; an EPIC-group COMMON
            // item (18691, 18693) also passes for an epic-sub carrier here — a sound over-count, it hosts none in the game.
            if (e.exclusiveGroup == ExclusiveGroup.EPIC) 1 else 0,
            if (e.exclusiveGroup == ExclusiveGroup.RELIC) 1 else 0,
            // mp stays floored at 0: it is a VALUE axis (feeds the MP→DI ramp), never a cell
            // coordinate, so the floor only widens the bound (sound) — negative-MP tank items
            // would otherwise drag the frontier for no soundness gain.
            (mpI[e] ?: 0L).coerceAtLeast(0L),
            // v52 RANGE row: range floored at 0 per item (a `≥ target` row only ever gets easier — sound).
            range = if (rangeTracked) (rangeI[e] ?: 0L).coerceAtLeast(0L).toInt() else 0
        )

    fun rawSub(s: Sublimation): Raw =
        Raw(
            diS[s] ?: 0,
            mS[s] ?: 0,
            cmS[s] ?: 0,
            (apS[s] ?: 0).toInt(),
            (crS[s] ?: 0).toInt(),
            if (s.rarity ==
                SublimationRarity.EPIC
            ) {
                1
            } else {
                0
            },
            if (s.rarity == SublimationRarity.RELIC) 1 else 0,
            // EXACT (not clamped ≥ 0): a sub's MP malus must debit the state's mp axis, or an MP-sourced
            // ramp is valued at phantom MP. Concrete fantasy the old clamp caused: Heavy Armor I (−1 max
            // MP) + Featherweight I (+6% DI per MP above 4) on a 5-MP build — the model prices FW at 0
            // (MP drops to 4), the clamped certifier credited +6 DI on top of HA's +10 and inflated the
            // lvl-110 cell-13 bound past the true optimum (badge stuck at ProvenWithin, E8 unreachable).
            // Sound: non-ramp subs run BEFORE ramp subs (see orderedNormal's sort), so the debit is the
            // real build's MP at ramp-valuation time — tighter, never below a real build's value.
            mpS[s] ?: 0L
        )

    // Max-damage runes fold to ONE type per item. Compact CHOICE COLLAPSE carriers keep the best M-feeding
    // mastery rune OR the critical-mastery rune — never both: perCarrierContribution counted BOTH
    // (mI has the mastery rune, cmI the critM rune), so a dual-rune item splits into two Raw options
    // (mastery-rune-on / critM-rune-on) and the DP keeps whichever wins at each crit rate c; items with a single
    // always-on rune (or none) keep their single Raw. Under the GENERAL fold (v44) the item-only base excludes the
    // picks and every pick is its own option, also for capped carriers retaining explicit choices within the
    // collapse (see the rune-shape block above). Bail on the per-stat COUNT model.
    if (runeModel.runeVars.isNotEmpty()) {
        if (!runeModel.singleTypePerItem) return Long.MAX_VALUE
        if (!generalRuneFold) {
            val allowed =
                buildSet {
                    add(Characteristic.MASTERY_ELEMENTARY)
                    add(scenario.rangeBand.masteryCharacteristic)
                    if (scenario.orientation.grantsRearMastery) add(Characteristic.MASTERY_BACK)
                    if (scenario.berserk) add(Characteristic.MASTERY_BERSERK)
                    if (scenario.healing) add(Characteristic.MASTERY_HEALING)
                    add(Characteristic.MASTERY_CRITICAL)
                }
            if (runeModel.runeVars.any { (_, perStat) -> perStat.keys.any { it !in allowed } }) return Long.MAX_VALUE
        }
    }

    // Item + rune critM is a pre-sub source: under a taken conversion it feeds mastery instead.
    // Applied AFTER the rune-option split so each option converts exactly what it actually carries.
    fun convertRaw(r: Raw): Raw = if (convTaken == null && critSecret == null) r else r.copy(m = r.m + convGain(r.critM), critM = cmWorld(r.critM))

    fun itemRawOptions(e: Equipment): List<Raw> {
        val base = raw(e)
        if (e in explicitRunePickItems) {
            val picks = runeModel.runeVars[e]?.values ?: return listOf(convertRaw(base))
            // One option per pick (Σ picks = equipped ⇒ exactly one); on a count carrier one per type at its full-fill
            // vertex, which bounds every mixed fill (the rune-shape block above). Drop an option another one dominates on every
            // value axis (same item ⇒ same AP / crit / rarity / MP): the DP value — and convertRaw — is monotone in
            // di, m and critM, so the max is unchanged. A zero-delta (non-damage) pick always falls to the best
            // M-feeding one here.
            val options =
                picks
                    .map { v -> base.copy(di = base.di + (pickDi[v] ?: 0L), m = base.m + (pickM[v] ?: 0L), critM = base.critM + (pickCm[v] ?: 0L)) }
                    .distinct()
            val kept = options.filter { o -> options.none { p -> p != o && p.di >= o.di && p.m >= o.m && p.critM >= o.critM } }
            return kept.map { convertRaw(it) }
        }
        // World N: the collapse's default M rune rides the equip var (already in the base); its crit-mastery SWAP bool
        // (crit rune on, default suppressed) is valued with its item as ONE read source ([pickM]) — an item whose own
        // e + d is negative can be worth MORE with the swap, so dropping it could under-count. Both options differ
        // only in m (critM rides M' here), so the larger one dominates.
        if (secondaryCapped) {
            val swap = runeModel.runeVars[e]?.values?.firstOrNull { it in collapseRuneVars } ?: return listOf(convertRaw(base))
            return listOf(convertRaw(base.copy(m = base.m + maxOf(0L, pickM[swap] ?: 0L))))
        }
        runeModel.runeVars[e]?.get(Characteristic.MASTERY_CRITICAL) ?: return listOf(convertRaw(base))
        val slots = e.maxShardSlots.toLong()
        val runeMastery =
            runeModel.runeVars[e]
                .orEmpty()
                .keys
                .filter { it != Characteristic.MASTERY_CRITICAL }
                .sumOf { runeModel.coefficientFor(e, it) } * slots
        val runeCritM = runeModel.coefficientFor(e, Characteristic.MASTERY_CRITICAL) * slots
        // base counts BOTH runes; strip the one not chosen for each option.
        return listOf(convertRaw(base.copy(critM = base.critM - runeCritM)), convertRaw(base.copy(m = base.m - runeMastery)))
    }

    // v57 item EQUIP conditions: an item that can only be worn with another (a nation sword needs its EPIC ring) is offered
    // FUSED with it — each of its options summed with each of the required item's (stats, runes, rarity), so it consumes the
    // epic budget the ring takes and never pairs with another epic item, as in the game. The required item keeps its own
    // options in its slot (worn alone it is legal); fused + standalone both carry its epic bit, so the DP never counts it
    // twice. In the REQUIRES world split ([CertWorld.bundle]) the fused options are the bundle world's ring-stage entry, so
    // the ring slot is counted exactly; unsplit, they ride the item's own slot and leave the ring's slot free — an over-count
    // of at most one ring (sound). A requirement outside the pool leaves the item no option (the pool filter dropped it).
    val poolById = allEquips.associateBy { it.equipmentId }

    fun rawOptions(e: Equipment): List<Raw> {
        var options = itemRawOptions(e)
        for (requiredId in e.requiredItemIds) {
            val required = poolById[requiredId] ?: return emptyList()
            val requiredOptions = itemRawOptions(required)
            options =
                options
                    .flatMap { a ->
                        requiredOptions.mapNotNull { b ->
                            if (a.epic + b.epic > 1 || a.relic + b.relic > 1) {
                                null
                            } else {
                                Raw(a.di + b.di, a.m + b.m, a.critM + b.critM, a.ap + b.ap, a.crit + b.crit, a.epic + b.epic, a.relic + b.relic, a.mp + b.mp, a.range + b.range)
                            }
                        }
                    }.distinct()
        }
        return options
    }

    // The items an option of [e] puts in the build: [e] and what it can't be worn without (the explain's provenance ids).
    fun wornIds(e: Equipment): List<Int> = listOf(e.equipmentId) + e.requiredItemIds

    // mpI too: an MP-only item (pure-MP boots) has no damage stat yet is exactly what feeds an
    // MP-sourced ramp — omitting it would silently value the ramp at the item-free MP floor. Under the general rune
    // fold the item-only maps exclude the picks, so a socketed item whose only value is its rune must be listed too.
    // v52 RANGE row: likewise a RANGE-only item (a pure-range ring) is how a targets-met build meets the row — left out,
    // every state of such a build would miss the range digit and the cell would read 0 (an under-count, caught by the
    // pure-range-ring lock of `MaxDamageTargetAwareCertificateTest`).
    // v52 (pre-existing under-count): an EPIC / RELIC item is a resource even with no stat the scenario reads — it is the
    // carrier an epic / relic sub needs (Σ subRarity ≤ Σ itemRarity). Before v52 such an item never entered the DP, so a
    // build socketing Mesure III (+20 DI) on a damage-less epic belt was out of every pass's reach (−15 % on the
    // `MaxDamageTargetAwareCertificateTest` repro). Appended last so every other item keeps its order. Read on the RARITY:
    // an EPIC-group COMMON item with no read stat carries no sub, so leaving it out drops only builds no better than the
    // same build without it.
    val itemEquips =
        (
            diI.keys + mI.keys + cmI.keys + apI.keys + crI.keys + mpI.keys +
                (if (rangeTracked) rangeI.keys else emptySet()) +
                explicitRunePickItems +
                allEquips.filter { it.rarity == Rarity.EPIC || it.rarity == Rarity.RELIC }
        ).distinct()

    // Forced-item pinning (P5.1): a forced SINGLE-OCCUPANCY slot is restricted to the forced-name options
    // and made a MANDATORY pick in the exact pass. The certifier does the restriction ITSELF (not only via
    // the upstream pool filter), so the exact ledger stays == the pinned CP-SAT optimum on a RAW pool too.
    //
    // Not pinned (⇒ the certifier BAILS, badge honestly absent):
    //  - WEAPONS: the combined 1H/off-hand/2H slot bakes in explicit empties.
    //  - RINGS: forcing one ring leaves the SECOND ring free (any distinct-name), which restricting the
    //    ring pool to the forced name can't express — a raw-pool `Twin + free-ring` build would be missed
    //    (an under-count). A sound two-pick "forced first + free second" ring rework is deferred.
    val forcedNames = params.forcedItems.map { it.lowercase() }.toSet()
    val forcedSlots =
        if (forcedNames.isEmpty()) {
            emptySet()
        } else {
            itemEquips.filter { it.name.fr.lowercase() in forcedNames }.map { it.itemType }.toSet()
        }
    val unpinnableForcedSlots =
        setOf(ItemType.ONE_HANDED_WEAPONS, ItemType.OFF_HAND_WEAPONS, ItemType.TWO_HANDED_WEAPONS, ItemType.RING)
    if (forcedSlots.any { it in unpinnableForcedSlots }) return Long.MAX_VALUE

    fun keepIfForced(e: Equipment): Boolean = e.itemType !in forcedSlots || e.name.fr.lowercase() in forcedNames

    // v57 REQUIRES world split ([CertWorld.bundle]): in both halves a requiring item leaves its own slot; the bundle half
    // also empties the one- and two-handed slots (its sword holds the main hand) and offers each requiring item — fused
    // with its ring — as a RING-stage entry ([bundleRings]), so the ring slot its ring takes is counted exactly.
    fun inWorldSlot(e: Equipment): Boolean =
        when (requirementBundle) {
            null -> true
            false -> e.requiredItemIds.isEmpty()
            true -> e.requiredItemIds.isEmpty() && e.itemType != ItemType.ONE_HANDED_WEAPONS && e.itemType != ItemType.TWO_HANDED_WEAPONS
        }
    val bundleRings = if (requirementBundle == true) itemEquips.filter { it.requiredItemIds.isNotEmpty() } else emptyList()

    // Equipment vars are boolean, so the build equips TWO DISTINCT rings (Σ ringVar ≤ 2). Applying the
    // ring cells twice would let the certifier double the single best ring — keep rings per-equip and
    // pick the top-2 DISTINCT rings per cost cell below. Other slots flatten to their rune options.
    val itemsByType =
        itemEquips
            .filter { it.itemType != ItemType.RING }
            .filter { keepIfForced(it) }
            .filter { inWorldSlot(it) }
            .groupBy { it.itemType }
            .mapValues { (_, equips) -> equips.flatMap { rawOptions(it) } }

    // Ring options keep their carrier's NAME: the model forbids wearing two same-name rings
    // (Σ same-fr-name ring vars ≤ 1 — a Wakfu rule), so the ring-pair stage must never pair a
    // Mythic with its own Legendary sibling. Both certificate fantasies at cell 16 were exactly
    // such pairs (Souvenir ancestral ×2, then Anneau Chuchotis ancestral ×2).
    // The key is the ring's PAIRING key ([ringPairingKeys]) — its name, or one key for a whole clique of rings that exclude
    // each other (the FORBIDS triples), so every pairing rule below (the fast / tier-1.5 pair loop, the exact pass's top-2 per
    // cost cell and its cross-cell runner-up, the MP rings, the explain) refuses those pairs exactly as it refuses a same-name
    // pair. A bundle entry (a nation sword fused with its ring) keeps the sword's name.
    val ringKeys = ringPairingKeys(allEquips.filter { it.itemType == ItemType.RING })

    fun ringKey(e: Equipment): String = ringKeys[e.equipmentId] ?: e.name.fr.lowercase()

    data class RingEntry(
        val nameKey: String,
        val options: List<Raw>,
    )
    val ringOptionsByEquip =
        (
            itemEquips
                .filter { it.itemType == ItemType.RING }
                .filter { keepIfForced(it) }
                .filter { inWorldSlot(it) } + bundleRings
        ).map { RingEntry(ringKey(it), rawOptions(it)) }
    // The ring stage keeps only each ring's best GRAW per cost cell — any ring DI would be silently
    // DROPPED (an under-count). No ring in the current dataset carries Damage Inflicted, but bail if
    // one ever does rather than certify a value below the true cell max.
    if (ringOptionsByEquip.any { e -> e.options.any { it.di != 0L } }) return Long.MAX_VALUE

    // Negative-stat items (Souvenir ancestral −1 max-AP, L'un seul −5 crit, Epaulectriques −10 crit)
    // are charged their EXACT cost. Clamping them at 0 shifted every build containing one into the
    // WRONG cell: a real AP-14 Souvenir-pair build certified as an AP-16 state and took cell 16's hit
    // multiplier — the certificate's residual fantasy at cells 15/16 — while CRIT_AT_MOST conditions
    // read an inflated pre-combat crit (an UNDER-count risk on the value side). The DP axes stay
    // non-negative by seeding the start state at (apOff, critOff): stored = real + offset, and the
    // offsets sum each slot's worst-case negative (rings twice, weapons as the worse of 1H+off vs 2H),
    // so no stage sequence can underflow.
    val weaponTypes = setOf(ItemType.ONE_HANDED_WEAPONS, ItemType.OFF_HAND_WEAPONS, ItemType.TWO_HANDED_WEAPONS)

    fun worstAp(options: List<Raw>) = minOf(options.minOfOrNull { it.ap } ?: 0, 0)

    fun worstCrit(options: List<Raw>) = minOf(options.minOfOrNull { it.crit } ?: 0, 0)
    val weaponWorstAp =
        minOf(
            worstAp(itemsByType[ItemType.ONE_HANDED_WEAPONS].orEmpty()) + worstAp(itemsByType[ItemType.OFF_HAND_WEAPONS].orEmpty()),
            worstAp(itemsByType[ItemType.TWO_HANDED_WEAPONS].orEmpty())
        )
    val weaponWorstCrit =
        minOf(
            worstCrit(itemsByType[ItemType.ONE_HANDED_WEAPONS].orEmpty()) + worstCrit(itemsByType[ItemType.OFF_HAND_WEAPONS].orEmpty()),
            worstCrit(itemsByType[ItemType.TWO_HANDED_WEAPONS].orEmpty())
        )
    val nonWeaponSlotOptions = itemsByType.filterKeys { it !in weaponTypes }.values
    val allRingOptions = ringOptionsByEquip.flatMap { it.options }
    val apOff = -(nonWeaponSlotOptions.sumOf { worstAp(it) } + weaponWorstAp + 2 * worstAp(allRingOptions))
    val critOff = -(nonWeaponSlotOptions.sumOf { worstCrit(it) } + weaponWorstCrit + 2 * worstCrit(allRingOptions))

    // Effective crit clamps at critCap (the scorer's coerceIn(0, 100) upper side). A build whose
    // item+skill crit ALONE exceeds critCap − critConst is pruned above critItemHigh at every
    // enumerated c, so the DP would silently UNDER-count it. Unreachable with today's catalog
    // (max item+skill crit ≈ 80 at level 245 vs 97) — bail loudly if the data ever gets there.
    fun bestCrit(options: List<Raw>) = maxOf(options.maxOfOrNull { it.crit } ?: 0, 0)
    val weaponBestCrit =
        maxOf(
            bestCrit(itemsByType[ItemType.ONE_HANDED_WEAPONS].orEmpty()) + bestCrit(itemsByType[ItemType.OFF_HAND_WEAPONS].orEmpty()),
            bestCrit(itemsByType[ItemType.TWO_HANDED_WEAPONS].orEmpty())
        )
    val ringBestCrit =
        ringOptionsByEquip
            .map { e -> bestCrit(e.options) }
            .sortedDescending()
            .take(2)
            .sum()
    val maxItemCrit = nonWeaponSlotOptions.sumOf { bestCrit(it) } + weaponBestCrit + ringBestCrit
    val subEntries =
        (diS.keys + mS.keys + cmS.keys + apS.keys + crS.keys)
            .distinct()
            .map { it to rawSub(it) }

    // (P5.3 forced-sub crediting/bailing happens in the classification above, before the constants —
    // it protects BOTH passes.)
    val critCap =
        scenario.critCapPercent
            .toLong()
            .coerceIn(0L, 100L)
            .toInt()
    // The crit DP dimension is item crit = c − critConst, enumerated over total crit c ∈ 0..critCap, so
    // it assumes critCap ≥ critConst (the always-on base+passive crit). If the scenario caps usable crit
    // BELOW the base (critCapPercent < base crit — never the production default of 100, but the CLI/GUI
    // can lower it), every c < critConst is skipped and the DP would under-count to 0. Bail to CP-SAT.
    if (critCap < critConst) return Long.MAX_VALUE
    val maxSkillCrit =
        skillBranches.sumOf { (pool, infos) ->
            infos.firstOrNull { it.crit > 0 }?.let { it.crit * minOf(it.cap, pool) } ?: 0
        }
    // OVER-CAP cells: effective crit clamps at critCap (the scorer's coerceIn upper side), but item
    // crit rides BUNDLED on gear (you can't shed it without shedding the mastery it comes with), so a
    // top-mastery build can arithmetically exceed the cap — at 245 the per-slot crit maxes + skills
    // reach ~110. Those builds live in cells c > critCap (exact arithmetic bands as usual) VALUED at
    // the capped rate; without these cells they are pruned above critItemHigh at every c ≤ critCap
    // and the certificate silently UNDER-counts them. Budget-sub overshoot needs no extra cells: a
    // pure-crit sub wasted past the cap can be dropped for free (value unchanged, a slot back).
    // Forced start-of-combat crit is always present, so the top reachable arithmetic total includes it.
    val cEnumMax = maxOf(critCap, (critConst + maxItemCrit + maxSkillCrit + forcedStartCritTotal).toInt())
    // v52 CC row: a build harvested at crit step c has actual crit ≤ c, and a build whose budget subs push its crit past
    // [cEnumMax] is covered AT [cEnumMax] (the overshoot dropped for free, see above) — so every step below the row may be
    // skipped as long as the row itself is ≤ [cEnumMax]; a higher row would skip the very step that covers those builds,
    // so it is not enforced.
    val ccRowTarget = if (ccRowRequested in 1L..cEnumMax.toLong()) ccRowRequested else 0L
    val apHigh = (apTarget - apConst).toInt()
    // Cells BELOW the AP constant require charging net-negative AP (wearing −AP gear to drop below the
    // always-on AP). The exact negative-AP DP UNDER-COUNTS that charge — a systematic, sometimes
    // double-digit-% under-count the P6.1 fuzz lock surfaced across many random pools (exact < CP-SAT
    // ONLY ever at apHigh < 0; at/above the constant the exact pass is exact). An under-count is the one
    // fatal class, so the exact pass BAILS on every below-constant cell (Long.MAX_VALUE → exact-bail
    // marker); the orchestrator keeps the SOUND fast bound there (fast ≥ CP-SAT is locked and holds on
    // every below-base cell), which still eliminates these low-AP cells — the optimum always wants MORE
    // AP, never less, so a below-base cell is never the survivor a tight bound would be needed for. The
    // old threshold `apHigh < -apOff` (only the arithmetically-infeasible floor at −apOff) let the buggy
    // negative-charge band [−apOff, 0) through and emit an unsound (too-low) exact value.
    if (apHigh < 0) return Long.MAX_VALUE
    // The DP's `n` dimension counts NORMAL-slot consumers ONLY: transition subs taken by the normal stages
    // plus the budget subs charged at harvest. Wakfu allows 10 normal subs (one per distinct ≥3-socket
    // carrier) + 1 epic + 1 relic ON TOP; the epic/relic subs ride their DEDICATED slots ([applyRaritySub]
    // adds at the SAME n) and must NOT charge this cap. Accordingly a force-taken conversion or a forced
    // plain sub charges a normal slot only when it is NORMAL rarity — an EPIC/RELIC one consumes its rarity
    // slot instead (already enforced: the matching rarity stage is skipped/emptied and the harvest requires
    // the equipped epic/relic item). Critical Secret is wrapper-guaranteed EPIC — never a normal charge.
    // (The alternative — an n that counts TOTAL subs, capped at 12, filtered by `n − epicItem − relicItem
    // ≤ 10` at harvest — was tried and is LOOSE: it widened every take(subCap)/topK budget-and-hiding
    // capacity and let states charge 11–12 normal-slot subs whenever epic/relic ITEMS were merely equipped;
    // the lvl-110 cell-13 bound crossed the true optimum and the badge could never be won. See
    // docs/SUBLIMATION_STACKING_PLAN.md.)
    val subCap =
        (System.getenv("WAKFU_MAX_DAMAGE_CERT_SUBCAP")?.toIntOrNull() ?: MAX_NORMAL_SUBLIMATIONS.toInt()) -
            (if (convTaken?.rarity == SublimationRarity.NORMAL) 1 else 0) -
            forcedPlainSubs.count { it.rarity == SublimationRarity.NORMAL }
    if (subCap < 0) return Long.MAX_VALUE

    // --- Sublimation couplings (mirror createSublimationModel) -------------------------------
    // Subs touch DI / crit% / AP / mastery (no current choosable sub gives mastery, but a FLAT one
    // would fold into graw via grawOf — kept fully general). Couplings vs the old free 0/1 pool:
    //  • epic/relic subs need an equipped epic/relic ITEM (Σ subRarity ≤ Σ itemRarity); modeled as a
    //    dedicated slot requiring state itemRarity≥1 — they do NOT consume the item's own ≤1 cap.
    //  • a NORMAL sub needs a distinct ≥3-socket carrier item (Σ normalSub ≤ Σ carriers); vacuous
    //    when there are ≥ that many carrier slots (the build hosts a damage-irrelevant carrier in
    //    any otherwise-spent slot) — guarded, else bail.
    //  • conditions read PRE-sub build stats. AP/CRIT are tracked, so gated EXACTLY. Two families are
    //    DROPPED from these pools — the Neutralité family (each secondary mastery ≤ 0: satisfying it caps the
    //    secondary masteries the scenario sums into M) and the EPIC/RELIC block subs (Mesure: block is
    //    untracked and its DI+crit mix fits no optional stage). The drop is sound ONLY because the AUX
    //    worlds cover every build they exclude (v44, [certifierAuxWorlds]; before, it was an unguarded
    //    "a damage build never satisfies it" assumption that under-counted on a seeded 4-item pool).
    //    Other conditions on untracked stats (range, dodge, NORMAL block subs) are credited (sound).
    // Crit reaches a total `c` from items (the tracked DP dimension) OR pure-crit subs (a free
    // budget). The graw-max build sources crit from subs first, so pre-sub crit = c − subCrit;
    // tracking ITEM crit lets every CRIT_AT_MOST condition be gated exactly per state.
    fun structurallyDropped(sub: Sublimation): Boolean = (!secondaryCapped && isSecondaryCapDroppedSub(sub, scenario)) || isBlockWorldSub(sub)

    // DIAGNOSTIC ablation hook (manual audits only — never set in production/tests): excluding a
    // sub UNDER-counts by design; it exists to quantify each sub's contribution to a cell.
    val ablatedIds =
        System
            .getenv("WAKFU_MAX_DAMAGE_CERT_EXCLUDE_SUBS")
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.toSet()
            .orEmpty()
    val keptSubs =
        subEntries
            .filter { (sub, _) ->
                // Every forced shard is already credited at the exact chosen level in constants/condition
                // credits and charged a slot. Keeping it optional would credit beyond that chosen level.
                sub !in forcedSubs &&
                    !structurallyDropped(sub) &&
                    sub.stateId !in ablatedIds &&
                    (weaponsRestricted || weaponsRelaxed || sub.condition?.type != SublimationConditionType.NO_OFFHAND_OR_TWO_HANDED)
            }
    // StatBuilder registers separate marginal units. Forced units all stay in constants/condition credits;
    // optional units in the DP stages relax the ordered prefix (k largest units >= any real k-shard prefix), never
    // under-counting; the pure-DI / pure-mastery budgets keep it exactly (v65, [familyPrefixBudget]).

    // Pure-crit / pure-AP subs (a crit%-only or AP-only effect) form free BUDGETS that fill the gap
    // between the build's PRE-sub crit/AP (the tracked DP dimensions) and the pinned total; every other
    // kept sub is a frontier transition (di + graw). The budgets make CRIT_AT_MOST / AP_AT_MOST exact
    // per state (pre-sub crit = critConst + critDim; pre-sub AP = apConst + apDim). Vivacity is +1 AP,
    // Carapace −2 AP (lets the build over-equip AP gear, the budget pulls the total back to the pin). A
    // kept sub mixing crit% or AP with di/mastery would need an extra source axis — bail instead.
    fun isPureCrit(r: Raw) = r.crit > 0 && r.di == 0L && r.m == 0L && r.critM == 0L && r.ap == 0 && r.mp == 0L

    fun isPureAp(r: Raw) = r.ap != 0 && r.di == 0L && r.m == 0L && r.critM == 0L && r.crit == 0 && r.mp == 0L
    if (keptSubs.any { (it.second.crit != 0 || it.second.ap != 0) && !isPureCrit(it.second) && !isPureAp(it.second) }) {
        return Long.MAX_VALUE
    }
    val critBudgetSubs = keptSubs.filter { isPureCrit(it.second) && it.first != critSecretExcluded }
    val apBudgetSubs = keptSubs.filter { isPureAp(it.second) }
    // The budget pools charge NORMAL sub slots at harvest ([minSubsToCover] counts against `n0 + gaps ≤
    // subCap`); a pure-crit/pure-AP sub of EPIC/RELIC rarity would ride its dedicated rarity slot instead —
    // an un-modeled charge shape, so BAIL (always sound). The force-taken specials are exempt: world C's
    // Critical Secret (EPIC) deliberately sits in the capacity pool while [critBudgetSortedForCharge]
    // excludes it from charging. No other non-NORMAL pure-crit/AP sub exists in the current choosable set.
    if ((critBudgetSubs + apBudgetSubs).any { it.first != critSecret && it.first != convTaken && it.first.rarity != SublimationRarity.NORMAL }) {
        return Long.MAX_VALUE
    }

    fun isTransition(r: Raw) = !isPureCrit(r) && !isPureAp(r)
    val normalTransitionSubs =
        keptSubs.filter { isTransition(it.second) && it.first.rarity == SublimationRarity.NORMAL }
    // Merge only identical marginals of the SAME family and condition into a multiplicity stage.
    // Different marginals remain separate optional stages: taking the k largest relaxes the real ordered
    // prefix and never under-counts (the harvest budgets below keep the order since v65). Every stage uses
    // the family's existing shared condition gate.
    val normalTransitionStages =
        normalTransitionSubs
            .groupBy { Triple(it.first.stateId, it.first.condition, it.second) }
            .map { (_, entries) -> Triple(entries.first().first, entries.first().second, entries.size) }
    // A forced plain EPIC/RELIC sub occupies THE ≤1 slot of its rarity ⇒ no choosable sub of that
    // rarity can also be socketed — empty its stage (used by BOTH passes).
    val epicSubs =
        if (forcedEpicPlain) {
            emptyList()
        } else {
            keptSubs.filter { isTransition(it.second) && it.first.rarity == SublimationRarity.EPIC }
        }
    val relicSubs =
        if (forcedRelicPlain) {
            emptyList()
        } else {
            keptSubs.filter { isTransition(it.second) && it.first.rarity == SublimationRarity.RELIC }
        }

    // ---- FAMILY BUDGETS (v15): mono-axis unconditional transition subs leave the DP -----------------
    // A pure-DI or pure-mastery unconditional sub trades against nothing per copy — the optimal k-slot
    // selection from such a family is a sorted prefix, exactly like the existing pure-crit / pure-AP
    // budgets. So they are pulled OUT of the DP stages (each stage sweeps the whole frontier, and the
    // DI × mastery × copies combinatorics were what inflated it under stacking) and priced at HARVEST:
    // free slots = subCap − n0 − critGapSubs − apGapSubs, and the bound enumerates every split
    // k_DI + k_graw ≤ free over the two prefix-sum arrays. In v15 the reachable value set was IDENTICAL
    // to the staged encoding (sorted-prefix selection, slots charged the same way), so every certified
    // value was unchanged — locked by the fuzz == CP-SAT suite and the banked 245 oracle. Anything conditional / ramp / conversion / best-element keeps its
    // exact per-state DP stage; an all-zero Raw (e.g. an off-element DI sub in a mono-element
    // scenario) is dropped outright (it can never move a max, it only wasted a stage). Since v65 the
    // budgets are ordered family prefixes, below: the sorted prefix was exact only while a family's
    // marginals did not rise.
    fun isBudgetEligible(sub: Sublimation) = sub.condition == null && sub.perStatStep == null && sub.conversion == null && sub.bestElementConcentration == null

    fun isZeroRaw(r: Raw) = r.di == 0L && r.m == 0L && r.critM == 0L && r.mp == 0L && r.crit == 0 && r.ap == 0

    fun isPureDi(r: Raw) = r.di != 0L && r.m == 0L && r.critM == 0L && r.mp == 0L && r.crit == 0 && r.ap == 0

    fun isPureGraw(r: Raw) = r.di == 0L && (r.m != 0L || r.critM != 0L) && r.mp == 0L && r.crit == 0 && r.ap == 0
    // ORDERED FAMILY PREFIXES (CERTIFIER_VERSION 65). A cumulable family is socketed as an ordered prefix of its marginal
    // units: the model chains copy_j ≤ copy_{j−1} (createSublimationModel), so its j-th unit is only ever worn beside the
    // j−1 before it. Its marginals need not decrease: Carnage III at level 110 is 49 for one shard (45 % of 110, floored)
    // then +50 for the second (90 % → 99). Pricing the budget by the k LARGEST units (v15–v64) credited a lone 50 no build
    // can socket — the 1.94 level-110 ledger sat 0.07 % above its CP-SAT-proven optimum, so the badge was never won. Each
    // budget is now an exact knapsack over the families' ordered prefixes ([familyPrefixBudget]): best[k] = the most any
    // choice of prefixes, k units in all, adds. Still an upper bound of every real build (each socketed family IS a prefix
    // of its units; a unit dropped from a family — a pure-DI unit ≤ 0 — only lets the later ones in cheaper), and never
    // above the old sorted prefix.
    val unitOrdinal: Map<Sublimation, Int> =
        buildMap {
            subModel.subVars.keys.forEach { put(it, 1) }
            subModel.copyVars.values.forEach { vars -> vars.forEachIndexed { i, v -> subByVar[v]?.let { put(it, i + 2) } } }
        }

    val diBudgetUnitList = normalTransitionSubs.filter { (sub, r) -> isBudgetEligible(sub) && isPureDi(r) && r.di > 0 }
    val grawBudgetUnitList = normalTransitionSubs.filter { (sub, r) -> isBudgetEligible(sub) && isPureGraw(r) }
    // A family is keyed by its stateId, so two modelled NORMAL subs sharing one would chain unrelated units (an under-count):
    // bail (sound) rather than trust the catalog's uniqueness. Likewise a budget unit of unknown shard order.
    val budgetStateIds = (diBudgetUnitList + grawBudgetUnitList).map { it.first.stateId }.toSet()
    val sharedStateId =
        subModel.subVars.keys
            .filter { it.rarity == SublimationRarity.NORMAL && it.stateId in budgetStateIds }
            .groupBy { it.stateId }
            .values
            .any { it.size > 1 }
    if (sharedStateId || (diBudgetUnitList + grawBudgetUnitList).any { it.first !in unitOrdinal }) return Long.MAX_VALUE

    fun orderedFamilies(units: List<Pair<Sublimation, Raw>>): List<List<Raw>> =
        units
            .groupBy { it.first.stateId }
            .values
            .map { family -> family.sortedBy { unitOrdinal.getValue(it.first) }.map { it.second } }
    val diBudgetFamilies = orderedFamilies(diBudgetUnitList).map { family -> family.map { it.di } }
    val grawBudgetFamilies = orderedFamilies(grawBudgetUnitList).map { family -> family.map { it.m to it.critM } }
    // What is LEFT for the DP: mixed-axis (DI↔MP), ramps, conditionals — and a pure-DI ≤ 0 unit is
    // dropped like a zero Raw (a maximizing bound never sockets a strictly harmful unconditional sub).
    val stagedTransitions =
        normalTransitionStages.filter { (sub, r, _) ->
            !isZeroRaw(r) &&
                !(isBudgetEligible(sub) && isPureDi(r)) &&
                !(isBudgetEligible(sub) && isPureGraw(r))
        }

    // MP SATURATION CLAMP (v49, value-exact). The frontier's mp axis is read by the MP→DI ramp stages ONLY, and a ramp
    // saturates: contribution(mpFreeMax + mp) = min(cap, perStep·max(0, ·−threshold)) is constant from threshold +
    // ⌈cap / perStep⌉ on. Between the skill stages and the ramps the axis moves only by the staged transitions' MP lines
    // (Armure lourde II −1, Vélocité II +1; the ramps last), so a point whose mp is ≥ this clamp after the skills keeps
    // every ramp saturated whatever it takes later — and so does the clamp value itself. Rewriting mp as
    // min(mp, clamp) there changes no path's value, while points that differ only in MP beyond the ramps' reach (the
    // paired Major MP point on an already-saturated item set) collapse instead of multiplying every later stage's
    // frontier. Long.MAX_VALUE = no clamp (no ramp modeled, a degenerate ramp, or the A/B seam off).
    // v52 MP row: the row filter is the axis's other reader — it reads `mpRowFree + mp ≥ target` at harvest — so the clamp
    // must also stay ≥ the row's need plus every later debit: a clamped point then still passes exactly when its unclamped
    // self would (both always pass), and the clamp stays value-exact for the ramps (it only ever rises). With the row but
    // no staged ramp, the row's floor alone is the clamp.
    val mpSaturationClamp: Long =
        if (!mpAxisEnabled || !CertifierTuning.mpSaturationClampEnabled) {
            Long.MAX_VALUE
        } else {
            val ramps =
                if (!mpRampEnabled) {
                    emptyList()
                } else {
                    stagedTransitions.mapNotNull { (sub, _, _) ->
                        sub.perStatStep?.takeIf { it.source == Characteristic.MOVEMENT_POINT && it.target == Characteristic.DAMAGE_INFLICTED }
                    }
                }
            // Every staged MP debit taken at once (copies included) — the most the axis can fall before a ramp / the harvest.
            val laterDebit = stagedTransitions.sumOf { (_, r, mult) -> maxOf(0L, -r.mp) * mult }
            val rowFloor = if (mpRowTarget > 0) mpRowTarget - mpRowFree + laterDebit else null
            when {
                ramps.any { it.perStep <= 0 || it.cap <= 0 } -> Long.MAX_VALUE
                ramps.isEmpty() -> rowFloor ?: Long.MAX_VALUE
                else -> maxOf(ramps.maxOf { it.threshold.toLong() + Math.ceilDiv(it.cap, it.perStep) } - mpFreeMax + laterDebit, rowFloor ?: Long.MIN_VALUE)
            }
        }
    val diPrefix = familyPrefixBudget(diBudgetFamilies, subCap)

    // The graw value of a mastery/critM unit depends on the crit rate it is folded at — build the
    // family budget per effective crit (a handful of units; negligible). A prefix never has to be taken
    // whole: a family whose units all lose at this c simply stays out.
    fun grawBudgetPrefix(cEff: Long): LongArray =
        familyPrefixBudget(
            grawBudgetFamilies.map { family -> family.map { (m, cm) -> (400L + cEff) * m + 5L * cEff * cm } },
            subCap
        )

    // The harvest bound over every budget split: max over k_DI + k_graw ≤ free of
    // (dBase + diPrefix[k_DI]) × (gBase + gp[k_graw]). Both prefixes are non-decreasing, so for a fixed
    // k_DI only the k_graw ENDPOINTS can win (max if the DI factor is positive, 0 if it is negative) —
    // ≤ 2·(free+1) products per point, free ≤ subCap.
    fun budgetMax(
        dBase: Long,
        gBase: Long,
        free: Int,
        gp: LongArray,
    ): Long {
        var bestV = dBase * gBase
        if (free <= 0 || (diPrefix.size == 1 && gp.size == 1)) return bestV
        for (kd in 0..minOf(free, diPrefix.size - 1)) {
            val d = dBase + diPrefix[kd]
            val kg = minOf(free - kd, gp.size - 1)
            val vMax = d * (gBase + gp[kg])
            if (vMax > bestV) bestV = vMax
            val v0 = d * gBase
            if (v0 > bestV) bestV = v0
        }
        return bestV
    }

    // Budgets deliberately OVER-count (sound: a wider budget only raises the upper bound, never cuts
    // a build) but are capped at their top-[subCap] values — a build can never socket more than
    // subCap subs, so anything beyond that is pure slack. Forced start-of-combat crit joins the
    // budget as an always-present part (it consumes no optional slot — its slot is already charged):
    // the item-crit band must reach down by it, or a real build wearing low-crit gear over the forced
    // crit would fall outside the band and be silently under-counted.
    val maxSubCrit =
        critBudgetSubs
            .map { it.second.crit.toLong() }
            .sortedDescending()
            .take(subCap)
            .sum() + forcedStartCritTotal
    // Sub AP ranges over [minSubAp, maxSubAp]; items + skills supply the pre-sub AP dimension and the
    // budget fills the gap to the pin, so apDim ranges [apHigh − maxSubAp, apHigh − minSubAp].
    val maxSubAp =
        apBudgetSubs
            .map { it.second.ap }
            .filter { it > 0 }
            .sortedDescending()
            .take(subCap)
            .sum()
    val minSubAp =
        apBudgetSubs
            .map { it.second.ap }
            .filter { it < 0 }
            .sorted()
            .take(subCap)
            .sum()
    val apCeil = apHigh - minSubAp
    // No floor at 0: negative-AP items (Souvenir ancestral −1 max-AP) can pull the item+skill AP
    // below zero while the plus-budget (Vivacity…) still covers the gap to the pin.
    val apFloor = apHigh - maxSubAp

    // Start-of-combat vs permanent crit/AP for the pre-combat windows (permCritOf/permApOf are defined
    // with the forced-sub classification above): a start-of-combat crit budget sub (Secondary
    // Devastation II, +7) still reaches the in-combat crit `c` but does NOT raise the pre-combat crit a
    // CRIT_AT_MOST reads; a permanent one (Influence II, +15) does. So at a state the pre-combat crit
    // can be pushed as low as max(itemCrit, c − Σstart) (hide the rest behind start subs) or as high as
    // min(c, itemCrit + Σperm). Forced start crit is ALWAYS hiding (it is always equipped), so it joins
    // the Σstart capacity.
    fun topK(values: List<Long>): Long =
        values
            .filter { it > 0L }
            .sortedDescending()
            .take(subCap)
            .sum()
    val maxStartCrit = topK(critBudgetSubs.map { it.second.crit - permCritOf(it.first) }) + forcedStartCritTotal
    val maxPermCrit = topK(critBudgetSubs.map { permCritOf(it.first) })
    val maxStartAp = topK(apBudgetSubs.map { it.second.ap - permApOf(it.first) })
    val maxPermAp = topK(apBudgetSubs.map { permApOf(it.first) })

    // NO bail when the kept subs outnumber the sub slots or the ≥3-socket carriers: transition subs
    // are exactly counted by the DP's n ≤ subCap dimension, and the budget/carrier assumptions only
    // OVER-count what a real build can socket — an upper bound survives over-counting, never a bail.
    // (The old `keptSubs.size > subCap` / carrier-count bails made the certifier bail on EVERY cell
    // of the real catalog — ~30 damage-relevant choosable subs vs 10 slots.)

    // BUDGET SUBS CONSUME SLOTS TOO. The crit/AP gaps a harvested state claims are filled by budget
    // subs, and every one of them occupies a real sub slot the DP's n dimension never charged — so
    // the DP could take subCap DI transitions AND a full crit budget (phantom slots). At harvest,
    // charge each gap its MINIMUM cover count (greedy over the sorted budget values — no set of
    // fewer subs can cover the gap, so the charge never over-prunes a real build).
    val critBudgetSorted = critBudgetSubs.map { it.second.crit.toLong() }.filter { it > 0 }.sortedDescending()
    // World C: Critical Secret's crit is credited before counting gap subs (it is EPIC — it occupies
    // the dedicated epic sub slot, whose stage this world skips), and it never counts as one of the
    // gap-covering budget subs.
    val csWorldCrit = critSecret?.let { (crS[it] ?: 0L).coerceAtLeast(0L) } ?: 0L
    val critBudgetSortedForCharge =
        if (critSecret == null) {
            critBudgetSorted
        } else {
            critBudgetSubs
                .filter { it.first != critSecret }
                .map { it.second.crit.toLong() }
                .filter { it > 0 }
                .sortedDescending()
        }
    val apPlusSorted =
        apBudgetSubs
            .map { it.second.ap.toLong() }
            .filter { it > 0 }
            .sortedDescending()
    val apMinusSorted =
        apBudgetSubs
            .map { -it.second.ap.toLong() }
            .filter { it > 0 }
            .sortedDescending()

    fun minSubsToCover(
        gap: Long,
        sortedDesc: List<Long>,
    ): Int {
        if (gap <= 0) return 0
        var covered = 0L
        for ((k, v) in sortedDesc.withIndex()) {
            covered += v
            if (covered >= gap) return k + 1
        }
        return Int.MAX_VALUE // gap not coverable ⇒ the state is unreachable
    }

    // Whether [sub]'s condition can hold at a DP state with item crit/AP `preCrit`/`preAp` and total
    // in-combat crit `c`. The condition reads the PRE-COMBAT (character-sheet) crit/AP — base + item +
    // rune + skill + PERMANENT subs — NOT the start-of-combat budget (see [preCombatStat]). AT_MOST can
    // hide crit behind start-of-combat subs (min pre-combat = max(itemCrit, c − Σstart)); AT_LEAST can
    // stack permanent subs (max pre-combat = min(c, itemCrit + Σperm)). AP has no start-of-combat source
    // (Vivacity / Carapace are permanent), so pre-combat AP == the pinned total apTarget. Conditions on
    // stats the certifier does not track fall through to `true`.
    fun subAllowedAt(
        sub: Sublimation,
        preCrit: Int,
        preAp: Int,
        c: Int,
    ): Boolean {
        val cond = sub.condition ?: return true
        val n = (cond.value ?: 0).toLong()
        val preCombatCritMin = maxOf(critConst + preCrit, c - maxStartCrit)
        val preCombatCritMax = minOf(c.toLong(), critConst + preCrit + maxPermCrit)
        val preCombatApMin = maxOf(apConst + preAp, apTarget - maxStartAp)
        val preCombatApMax = minOf(apTarget.toLong(), apConst + preAp + maxPermAp)
        return when (cond.type) {
            SublimationConditionType.AP_AT_MOST -> preCombatApMin <= n
            SublimationConditionType.AP_AT_LEAST -> preCombatApMax >= n
            SublimationConditionType.AP_EXACT -> preCombatApMin <= n && n <= preCombatApMax
            SublimationConditionType.CRIT_AT_MOST -> preCombatCritMin <= n
            SublimationConditionType.CRIT_AT_LEAST -> preCombatCritMax >= n
            else -> true
        }
    }

    if (System.getenv("WAKFU_MAX_DAMAGE_CERT_DEBUG") == "1") {
        System.err.println(
            "CERT_DEBUG ap=$apTarget apBase=$apBase apConst=$apConst apHigh=$apHigh critCap=$critCap " +
                "critConst=$critConst diConst=$diConst critMConst=$critMConst mConst=$mConst " +
                "apOff=$apOff critOff=$critOff branches=${skillBranches.map { it.first }}"
        )
        System.err.println(
            "CERT_DEBUG_MP rampEnabled=$mpRampEnabled mpFreeMax=$mpFreeMax " +
                "mpItems=${mpI.entries.filter { it.value != 0L }.map { "${it.key.name.en}=${it.value}" }}"
        )
        for ((sub, _) in subModel.subVars) {
            val di = diS[sub] ?: 0L
            val m = mS[sub] ?: 0L
            val cm = cmS[sub] ?: 0L
            val ap = apS[sub] ?: 0L
            val cr = crS[sub] ?: 0L
            if (di == 0L && m == 0L && cm == 0L && ap == 0L && cr == 0L) continue
            System.err.println(
                "CERT_DEBUG_SUB id=${sub.stateId} '${sub.name.en}' rarity=${sub.rarity} kind=${sub.kind} " +
                    "cond=${sub.condition?.type}/${sub.condition?.value} forced=${sub in subModel.forced} " +
                    "di=$di m=$m critM=$cm ap=$ap crit=$cr"
            )
        }
        val socketByType =
            allEquips.groupBy { it.itemType }.mapValues { (_, es) ->
                "${es.count { it.maxShardSlots >= NORMAL_SUB_SOCKET_COST }}/${es.size}"
            }
        System.err.println("CERT_DEBUG_SOCKETS perType=$socketByType")
        val branches =
            mapOf(
                "STR" to params.character.characterSkills.strength,
                "INT" to params.character.characterSkills.intelligence,
                "AGI" to params.character.characterSkills.agility,
                "LUCK" to params.character.characterSkills.luck,
                "MAJOR" to params.character.characterSkills.major
            )

        fun coef(
            terms: List<Term>,
            v: IntVar,
        ) = terms.filter { it.variable == v }.sumOf { it.coefficient }
        for ((bn, branch) in branches) {
            System.err.println("CERT_DEBUG_BRANCH $bn pool=${branch.maxPointsToAssign}")
            for (ch in branch.getCharacteristics()) {
                val v = skillVars[ch] ?: continue
                val cm = coef(masteryTerms, v)
                val ccm = coef(critMTerms, v)
                val ccr = coef(critTerms, v)
                val cap = coef(apTerms, v)
                val cdi = coef(diTerms, v)
                if (cm == 0L && ccm == 0L && ccr == 0L && cap == 0L && cdi == 0L) continue
                System.err.println(
                    "CERT_DEBUG_SKILL $bn ${ch.characteristic} cap=${ch.maxPointsAssignable} " +
                        "m=$cm critM=$ccm crit=$ccr ap=$cap di=$cdi"
                )
            }
        }
        val epicItems = allEquips.count { it.exclusiveGroup == ExclusiveGroup.EPIC }
        val relicItems = allEquips.count { it.exclusiveGroup == ExclusiveGroup.RELIC }
        System.err.println("CERT_DEBUG_RARITY epicItems=$epicItems relicItems=$relicItems")
    }

    // ---- DEAD-LABEL FILTER ([CertifierTuning.deadLabelFilterEnabled]) --------------------------------------------------
    // The harvest of every pass reads a state only inside an AP band and a crit band (the exact pass: `[apFloor, apCeil]`
    // × `[critLowBand, critItemHigh]` of its crit step; the fast passes: the union of those bands over the cells and crit
    // steps the pass harvests). The AP / crit coordinates of a state move in the ITEM and SKILL stages only — every sub
    // stage keeps both (the staged transitions and the epic / relic subs carry `ap == crit == 0`: any other shape bails
    // above, and [subsKeepApCrit] re-checks it) — and each of those stages adds one of its cost cells' (ap, crit) or
    // nothing. So with `sufMax / sufMin[i]` = the sums, over the stages from the i-th on, of the largest / smallest AP
    // (crit) a stage can add (0 included: the stage skipped), a state at the boundary before stage i whose
    //   ap + sufApMax[i] < bandLow,  ap + sufApMin[i] > bandHigh,  or the same on crit
    // is DEAD: no choice of the remaining stages brings it into the band, so the harvest never reads it nor any state
    // built from it. The test is closed under successors (`sufMax[i] ≥ delta + sufMax[i+1]` for every option of stage
    // i), hence a state that is NOT dead has no dead ancestor: dropping the dead states — never creating them, never
    // carrying them — leaves every surviving state's frontier fed by exactly the same `add` calls in the same order.
    // Every harvested value, per-crit-step row and argmax (state, point) is therefore identical; only the work changes.
    // It is the RANGE row's suffix-reachability prune ([rangeLeftAfter]) applied to the two cost axes, completing the
    // upper bounds the exact pass already had (`apUpper` / `critUpper`) with the lower ones and the fast passes' crit
    // band. Off in explain mode: the provenance backtrack walks stage snapshots, kept byte-for-byte as they were.
    val subsKeepApCrit = (stagedTransitions.map { it.second } + epicSubs.map { it.second } + relicSubs.map { it.second }).all { it.ap == 0 && it.crit == 0 }
    val deadFilter = CertifierTuning.deadLabelFilterEnabled && explainC == null && subsKeepApCrit
    var deadRefused = 0L

    // Suffix reach of a stage list (cost-cell maps keyed like `ckOf` / `ckOfF` on a crit radix [critDimX]), in REAL units.
    class StageReach(
        n: Int,
    ) {
        val apMax = IntArray(n + 1)
        val apMin = IntArray(n + 1)
        val critMax = IntArray(n + 1)
        val critMin = IntArray(n + 1)
    }

    fun stageReach(
        stages: List<Map<Int, Frontier>>,
        critDimX: Int,
    ): StageReach {
        val out = StageReach(stages.size)
        for (i in stages.indices.reversed()) {
            // 0 = the stage skipped (a MANDATORY stage cannot skip: counting it anyway only widens the reach — sound).
            var aMax = 0
            var aMin = 0
            var cMax = 0
            var cMin = 0
            for (ck in stages[i].keys) {
                // The very decode the stage loops apply to a cost cell.
                val ckb = ck / rangeDim
                val rcrit = (ckb / 4) % critDimX - critOff
                val rap = (ckb / 4) / critDimX - apOff
                if (rap > aMax) aMax = rap
                if (rap < aMin) aMin = rap
                if (rcrit > cMax) cMax = rcrit
                if (rcrit < cMin) cMin = rcrit
            }
            out.apMax[i] = out.apMax[i + 1] + aMax
            out.apMin[i] = out.apMin[i + 1] + aMin
            out.critMax[i] = out.critMax[i + 1] + cMax
            out.critMin[i] = out.critMin[i + 1] + cMin
        }
        return out
    }

    // Perf instrumentation (WAKFU_MAX_DAMAGE_CERT_STATS): aggregate DP size over every stage of every
    // crit step, so this pass's cost is a thermal-noise-free number (states + frontier points visited,
    // total Frontier.add calls). One CERT_STATS line per (world, cell) at the tail. No behavior change.
    val statsEnabled = System.getenv("WAKFU_MAX_DAMAGE_CERT_STATS") == "1"
    var statStages = 0L
    var statStates = 0L
    var statPoints = 0L
    if (statsEnabled) {
        Frontier.statsEnabled = true
        Frontier.statsAddCalls = 0L
    }

    // ======================= FAST tier-1 pass (P2) =======================================================
    // ONE 4-D-frontier DP (di, m, critM, mp) — graw NOT pre-folded — covering ALL crit levels at once,
    // harvested for every AP cell. Every simplification vs the exact pass is a SOUND OVER-COUNT (never an
    // under-count): ∃-relaxed sub-condition gates, rings as two independent slots (same-name pairs
    // allowed), skills valued by independent per-axis maxima. The `fast ≥ exact` lock guards soundness.
    if (fastAllCellsOut != null) {
        val maxCell = fastCellCount - 1
        // Stage-timing instrumentation (WAKFU_MAX_DAMAGE_CERT_TIMING=1): the per-pass DP-vs-harvest split —
        // the fast pass's own floor decomposition. No behavior change.
        val fastTimingEnabled = System.getenv("WAKFU_MAX_DAMAGE_CERT_TIMING") == "1"
        var fastDpNanos = 0L
        var fastHarvestNanos = 0L
        var fastHarvestCoordinates = 0L
        var fastSegmentsRun = 0
        var fastSegmentsSkipped = 0
        // Two-tier speed: allocate the per-crit-step harvest for the top cell (see [fastPerCOutHolder]).
        val fastPerCOut = fastPerCOutHolder?.let { h -> LongArray(cEnumMax + 1).also { h[0] = it } }
        // Floor speed: the ALL-cells per-(cell, crit-step) harvest (see [fastPerCellCOutHolder]).
        val fastPerCellC = fastPerCellCOutHolder?.let { h -> Array(fastCellCount) { LongArray(cEnumMax + 1) }.also { h[0] = it } }
        // Crit spans the FULL reachable range of the crit AXIS (no per-c band). The axis accumulates
        // item crit AND skill crit (the branch stage adds its crit points to it — `critItemHigh` in the
        // exact pass is a misnomer), so the ceiling must be their SUM: capping at maxItemCrit alone
        // pruned real item+skill-crit states and under-counted every cell (~0.5% on the panel).
        val critHighF = maxItemCrit + maxSkillCrit
        val critDimF = critHighF + 2 * critOff + 1
        val apCeilF = apCeil // apTarget was passed as the loosest cell, so this is the DP's AP ceiling.
        // Dead-label filter: the lowest cell whose outputs anyone reads — the caller's ([fastLowestReadCell]) and the AP
        // row's (v52: every cell below the row is zeroed at the tail of this pass, per-c rows included). The harvest
        // reads a state for cell `a` only when `ap ∈ [a − apConst − maxSubAp, a − apConst − minSubAp]`, so the AP band of
        // this pass is the union over `a ∈ [lowCellF, maxCell]` (REAL units). Filter off ⇒ cell 0, the historical pass.
        val lowCellF = if (!deadFilter) 0 else maxOf(fastLowestReadCell.coerceIn(0, maxCell), minOf(apRowTarget, maxCell.toLong()).toInt())
        val apBandLowF = lowCellF - apConst - maxSubAp
        val apBandHighF = maxCell - apConst - minSubAp

        // v52 RANGE row: the saturated range rides as the LOWEST digit (`rangeDim` = 1 ⇒ keys unchanged).
        fun keyF(
            ap: Int,
            crit: Int,
            epic: Int,
            relic: Int,
            n: Int,
            rng: Int = 0,
        ) = (((((ap.toLong() * critDimF + crit) * 2 + epic) * 2 + relic) * (subCap + 1)) + n) * rangeDim + rng

        fun ckOfF(r: Raw) = ((((r.ap + apOff) * critDimF + (r.crit + critOff)) * 2 + r.epic) * 2 + r.relic) * rangeDim + minOf(rangeNeed, r.range)

        fun ckRangeF(ck: Int) = ck % rangeDim

        fun maxRangeOfF(cells: Map<Int, Frontier>): Int = if (rangeDim == 1) 0 else cells.keys.maxOfOrNull { ckRangeF(it) } ?: 0

        // ∃-gate (P2.3, c-bucketed): allow a sub iff its condition holds for SOME (c ∈ [cLow,cHigh],
        // apTarget ∈ [0,maxCell]) — using the endpoint that makes it easiest. Over-allowing is a sound
        // over-count. The c range is the current gate BUCKET (see below), not always the full
        // [0,cEnumMax]: bucketing kills the worst contradiction (a CRIT_AT_MOST DI sub admitted via a
        // low c, then harvested at a high c stacking critM) because each bucket's harvest only reads
        // the c values its own gates were relaxed over.
        fun subAllowedExists(
            sub: Sublimation,
            preCrit: Int,
            preAp: Int,
            cLow: Int,
            cHigh: Int,
        ): Boolean {
            val cond = sub.condition ?: return true
            val n = (cond.value ?: 0).toLong()
            val critMinAchievable = maxOf(critConst + preCrit, cLow - maxStartCrit) // c pushed to cLow
            val critMaxAchievable = minOf(cHigh.toLong(), critConst + preCrit + maxPermCrit) // c = cHigh
            val apMinAchievable = maxOf(apConst + preAp, 0L - maxStartAp) // apTarget = 0
            val apMaxAchievable = minOf(maxCell.toLong(), apConst + preAp + maxPermAp) // apTarget = maxCell
            return when (cond.type) {
                SublimationConditionType.CRIT_AT_MOST -> critMinAchievable <= n
                SublimationConditionType.CRIT_AT_LEAST -> critMaxAchievable >= n
                SublimationConditionType.AP_AT_MOST -> apMinAchievable <= n
                SublimationConditionType.AP_AT_LEAST -> apMaxAchievable >= n
                SublimationConditionType.AP_EXACT -> apMinAchievable <= n && n <= apMaxAchievable
                else -> true
            }
        }

        // ---- coarse c-grid of 3-D passes (P2.6 — MEASURED as the tight/fast structure) ---------------
        // A single shared 4-D frontier (di, m, critM, mp) exploded combinatorially on the real catalog
        // (OOM uncapped; capped, its component-wise fold mixed one path's mastery with another's critM
        // and over-counted ~16 % even with NO subs at all once budget crit raised the harvest c). So:
        // split [0, cEnumMax] into SEGMENTS and run a 3-D (di, graw, mp) pass per segment — graw folded
        // at the segment's TOP crit (both coefficients of graw_c grow with c, so graw_top ≥ graw_c for
        // every c in the segment: sound). 3-D frontiers stay naturally small (scalar graw collapses the
        // m/critM tradeoff — the exact pass's shape), so no cap and no axis mixing; the looseness is
        // bounded by the grid step instead. Segment edges also sit on kept crit-condition thresholds
        // (CRIT_AT_MOST n flips at n + maxStartCrit; CRIT_AT_LEAST at n), making the per-segment
        // ∃-gates near-exact for free.
        val segmentEdges =
            (
                (0..cEnumMax step fastCSegmentStep) +
                    keptSubs.mapNotNull { (sub, _) ->
                        val cond = sub.condition ?: return@mapNotNull null
                        val n = cond.value ?: 0
                        when (cond.type) {
                            SublimationConditionType.CRIT_AT_MOST -> (n + maxStartCrit.toInt() + 1)
                            SublimationConditionType.CRIT_AT_LEAST -> n
                            else -> null
                        }
                    }
            ).filter { it in 0..cEnumMax }
                .distinct()
                .sorted()

        // Raw option lists are segment-independent — build once, fold per segment.
        val weaponRawsF: List<Raw> =
            if (weaponTypes.any { it in itemsByType }) {
                val oneH = itemsByType[ItemType.ONE_HANDED_WEAPONS].orEmpty()
                val offH = if (weaponsRestricted) emptyList() else itemsByType[ItemType.OFF_HAND_WEAPONS].orEmpty()
                val twoH = if (weaponsRestricted) emptyList() else itemsByType[ItemType.TWO_HANDED_WEAPONS].orEmpty()
                val oneOpts = listOf(Raw(0, 0, 0, 0, 0, 0, 0)) + oneH
                val offOpts = listOf(Raw(0, 0, 0, 0, 0, 0, 0)) + offH
                val combined = mutableListOf<Raw>()
                for (a in oneOpts) {
                    for (b in offOpts) {
                        if (a.epic + b.epic > 1 || a.relic + b.relic > 1) continue
                        combined.add(
                            Raw(a.di + b.di, a.m + b.m, a.critM + b.critM, a.ap + b.ap, a.crit + b.crit, a.epic + b.epic, a.relic + b.relic, a.mp + b.mp, a.range + b.range)
                        )
                    }
                }
                // Identical Raw vectors are indistinguishable to the DP — dedupe ONCE per pass instead of
                // re-adding (and re-rejecting) them in perCostF at every segment; rune variants collide often.
                (combined + twoH).distinct()
            } else {
                emptyList()
            }
        // Rings: singles + DISTINCT-NAME pairs as ONE slot, mirroring the exact pass's name discipline
        // (two independent ring slots let the best ring pair with itself / its own rune variant).
        val ringRawsF = mutableListOf<Raw>()
        for (i in ringOptionsByEquip.indices) {
            val ei = ringOptionsByEquip[i]
            for (r in ei.options) {
                if (r.ap > apCeilF + apOff || r.crit > critHighF + critOff) continue
                ringRawsF += r
                for (j in i + 1 until ringOptionsByEquip.size) {
                    val ej = ringOptionsByEquip[j]
                    if (ej.nameKey == ei.nameKey) continue
                    for (r2 in ej.options) {
                        if (r.epic + r2.epic > 1 || r.relic + r2.relic > 1) continue
                        ringRawsF +=
                            Raw(
                                r.di + r2.di,
                                r.m + r2.m,
                                r.critM + r2.critM,
                                r.ap + r2.ap,
                                r.crit + r2.crit,
                                r.epic + r2.epic,
                                r.relic + r2.relic,
                                r.mp + r2.mp,
                                r.range + r2.range
                            )
                    }
                }
            }
        }

        // Identical single/pair ring Raw vectors — same dedupe rationale as the weapons above.
        val ringRawsDeduped = ringRawsF.distinct()

        val orderedNormalF = stagedTransitions.sortedBy { (sub, _, _) -> if (sub.perStatStep?.source == Characteristic.MOVEMENT_POINT) 1 else 0 }
        // Per-STAGE candidate-volume instrumentation (WAKFU_MAX_DAMAGE_CERT_STATS=1, valid at threads=1 —
        // the deltas read process-global Frontier counters): Frontier.add calls + points scanned per stage
        // label, summed over every segment of this pass; one CERT_STAGE_STATS line per world at the tail.
        val stageStatsEnabled = System.getenv("WAKFU_MAX_DAMAGE_CERT_STATS") == "1"
        val stageAdds = LinkedHashMap<String, Long>()
        val stageScans = LinkedHashMap<String, Long>()

        fun <T> stageStat(
            label: String,
            block: () -> T,
        ): T {
            if (!stageStatsEnabled) return block()
            val a0 = Frontier.statsAddCalls
            val s0 = Frontier.statsPointsScanned
            val r = block()
            stageAdds.merge(label, Frontier.statsAddCalls - a0, Long::plus)
            stageScans.merge(label, Frontier.statsPointsScanned - s0, Long::plus)
            return r
        }
        // Fast pass credits forced conditional DI UNCONDITIONALLY (sound over-count — never below a real
        // build, which applies it only when its condition holds — so `fast ≥ exact` holds; the exact pass
        // gates it per state). Forced FLAT DI is already in [diConst].
        val dConst = 100L + diConst + forcedCondDiTotal
        // Dense DP storage for the fast pass (the P1.3 pattern, ported): [keyF] is already a mixed-radix
        // index into apDimF × critDimF × 2 × 2 × (subCap+1), so a flat Frontier?[] replaces the old
        // HashMap<Long, Frontier> — no hashing, no Long boxing, no per-stage map allocation. MEASURED
        // (CERT_FAST_TIMING @245): the segment DPs were ~70 % of the fast tier. Two buffers double-buffer
        // each stage (allocated once per pass, cleared per segment/stage via the live list); the harvested
        // values are identical (same point sets — only iteration order changes, and every consumer is an
        // order-independent max / Pareto frontier).
        val apDimF = apCeilF + 2 * apOff + 1
        val denseBoxF = apDimF * critDimF * 4 * (subCap + 1) * rangeDim
        val bufAF = DenseDp(denseBoxF)
        val bufBF = DenseDp(denseBoxF)
        var dpF = bufAF
        var ndF = bufBF
        // A/B seam (off by default): AP feasibility depends only on the state's AP coordinate, so build
        // its exact ascending `(cell, gap-charge)` list once per pass instead of rechecking every cell
        // for every live state in every c segment.
        val indexedHarvestEnabled = CertifierTuning.indexedFastHarvestEnabled
        val indexedApCoordinates =
            if (indexedHarvestEnabled) {
                Array(apDimF) { storedAp ->
                    indexedFastHarvestApCoordinates(
                        stateAp = storedAp - apOff,
                        cellCount = fastCellCount,
                        apConst = apConst,
                        minSubAp = minSubAp,
                        maxSubAp = maxSubAp,
                        apPlusSorted = apPlusSorted,
                        apMinusSorted = apMinusSorted
                    ).let { packed ->
                        // Dead-label filter: the cells below [lowCellF] are read by no one — drop their (ascending) pairs.
                        var from = 0
                        while (from < packed.size && packed[from] < lowCellF) from += 2
                        if (from == 0) packed else packed.copyOfRange(from, packed.size)
                    }
                }
            } else {
                null
            }
        for ((si, cLow) in segmentEdges.withIndex()) {
            if (certifierCancelled()) return Long.MAX_VALUE // see the function's first lines
            val cHigh = if (si + 1 < segmentEdges.size) segmentEdges[si + 1] - 1 else cEnumMax
            // v52 CC row: every crit step of this segment is below the row ⇒ no targets-met build (the
            // exact pass skips the same steps, so `fast ≥ exact` and the c-loop pruning rows stay consistent).
            if (ccRowTarget > 0 && cHigh < ccRowTarget) {
                fastSegmentsSkipped++
                continue
            }
            // Floor speed (tier-1.5 single-cell runs): if tier-1's step-8 bounds cap every crit step of
            // this segment at-or-below the incumbent threshold, its step-1 DP cannot change the clearing
            // decision (step-1 ≤ step-8 per c) — carry the sound step-8 values and skip the DP entirely.
            if (fastSegmentSkipUb != null &&
                (cLow..cHigh).all { (if (it < fastSegmentSkipUb.size) fastSegmentSkipUb[it] else 0L) <= fastSkipBelowRaw }
            ) {
                for (c in cLow..cHigh) {
                    val ub = if (c < fastSegmentSkipUb.size) fastSegmentSkipUb[c] else 0L
                    if (ub > fastAllCellsOut[maxCell]) fastAllCellsOut[maxCell] = ub
                    if (fastPerCOut != null && c < fastPerCOut.size && ub > fastPerCOut[c]) fastPerCOut[c] = ub
                }
                CertifierTuning.tier15SegmentsSkippedForTest.incrementAndGet()
                fastSegmentsSkipped++
                continue
            }
            fastSegmentsRun++
            val segmentDpStart = if (fastTimingEnabled) System.nanoTime() else 0L
            // Fold graw at the segment's top EFFECTIVE crit (values clamp at critCap like the harvest).
            val cEffHi = minOf(cHigh, critCap).toLong()

            fun grawOfF(r: Raw) = (400L + cEffHi) * r.m + 5L * cEffHi * r.critM

            dpF.clear()
            dpF.getOrPut(keyF(apOff, critOff, 0, 0, 0).toInt()).add(0, 0)

            // Carry every live state into [ndF] (the "skip this stage's option" transition), then swap.
            // Mirrors the old `nd[k] = fr.copy()` seeding, minus the HashMap.
            // v52 RANGE row: [rangeLeftAfter] = the most range the stages AFTER this one can add; a carried
            // state that cannot reach [rangeNeed] with it is dropped (Int.MAX_VALUE = no pruning).
            // Dead-label filter: [band] = the STORED `[apMin, apMax, critMin, critMax]` a state must sit in AFTER this
            // stage to still reach the harvest band (null = no filter: the sub stages, or the seam off).
            fun beginStageF(
                rangeLeftAfter: Int = Int.MAX_VALUE,
                band: IntArray? = null,
            ) {
                ndF.clear()
                for (i in 0 until dpF.liveCount) {
                    val k = dpF.liveKeys[i]
                    if (rangeDim > 1 && rangeLeftAfter != Int.MAX_VALUE && ckRangeF(k) + rangeLeftAfter < rangeNeed) {
                        rangePruned++
                        continue
                    }
                    if (band != null) {
                        val rest = ((k / rangeDim) / (subCap + 1)) / 4
                        val crit0 = rest % critDimF
                        val ap0 = rest / critDimF
                        if (ap0 < band[0] || ap0 > band[1] || crit0 < band[2] || crit0 > band[3]) {
                            deadRefused++
                            continue
                        }
                    }
                    dpF.slots[k]?.let { ndF.put(k, it.copy()) }
                }
            }

            fun endStageF() {
                val t = dpF
                dpF = ndF
                ndF = t
            }

            fun perCostF(options: List<Raw>): Map<Int, Frontier> {
                val m = HashMap<Int, Frontier>()
                for (r in options) {
                    if (r.ap > apCeilF + apOff || r.crit > critHighF + critOff) continue
                    val g = grawOfF(r)
                    // v52 RANGE row: a pure-RANGE item is a resource for a tracked RANGE row — never worthless then.
                    if (r.di <= 0 && g <= 0 && r.epic + r.relic == 0 && r.crit == 0 && r.ap == 0 && r.mp == 0L && (rangeDim == 1 || r.range == 0)) continue
                    val ck = ckOfF(r)
                    m.getOrPut(ck) { Frontier() }.add(r.di, g, r.mp)
                }
                return m
            }

            fun applyCellsF(
                cells: Map<Int, Frontier>,
                rangeLeftAfter: Int = Int.MAX_VALUE,
                band: IntArray? = null,
            ) {
                beginStageF(rangeLeftAfter, band)
                val apMinS = band?.get(0) ?: Int.MIN_VALUE
                val apMaxS = band?.get(1) ?: Int.MAX_VALUE
                val critMinS = band?.get(2) ?: Int.MIN_VALUE
                val critMaxS = band?.get(3) ?: Int.MAX_VALUE
                for (i in 0 until dpF.liveCount) {
                    val k = dpF.liveKeys[i]
                    val fr = dpF.slots[k] ?: continue
                    val rng0 = k % rangeDim
                    var rest = k / rangeDim
                    val n0 = rest % (subCap + 1)
                    rest /= (subCap + 1)
                    val relic0 = rest % 2
                    rest /= 2
                    val epic0 = rest % 2
                    rest /= 2
                    val crit0 = rest % critDimF
                    val ap0 = rest / critDimF
                    for ((ck, cfr) in cells) {
                        val rrng = ck % rangeDim
                        val ckb = ck / rangeDim
                        val rrelic = ckb % 2
                        val repic = (ckb / 2) % 2
                        val rcrit = (ckb / 4) % critDimF - critOff
                        val rap = (ckb / 4) / critDimF - apOff
                        val ap1 = ap0 + rap
                        val crit1 = crit0 + rcrit
                        val epic1 = epic0 + repic
                        val relic1 = relic0 + rrelic
                        if (ap1 > apCeilF + 2 * apOff || crit1 > critHighF + 2 * critOff || epic1 > 1 || relic1 > 1) continue
                        // Dead-label filter: the target cannot reach the harvest band any more — never created.
                        if (ap1 < apMinS || ap1 > apMaxS || crit1 < critMinS || crit1 > critMaxS) {
                            deadRefused++
                            continue
                        }
                        val rng1 = minOf(rangeNeed, rng0 + rrng)
                        if (rangeDim > 1 && rangeLeftAfter != Int.MAX_VALUE && rng1 + rangeLeftAfter < rangeNeed) {
                            rangePruned++
                            continue
                        }
                        val tgt = ndF.getOrPut(keyF(ap1, crit1, epic1, relic1, n0, rng1).toInt())
                        fr.forEachPoint { pd, pg, pm -> cfr.forEachPoint { qd, qg, qm -> tgt.add(pd + qd, pg + qg, pm + qm) } }
                    }
                }
                endStageF()
            }

            // Item slots (non-weapon), the grouped weapon slot, then the ring singles+pairs slot.
            // v52 RANGE row: the stage cells are built first so the suffix-reachability prune knows how
            // much range the later stages (items, then the skill branches' range vars) can still add.
            val slotCellsF = itemsByType.filterKeys { it !in weaponTypes }.map { (type, entries) -> type to perCostF(entries) }
            val weaponCellsF = if (weaponRawsF.isNotEmpty()) perCostF(weaponRawsF) else null
            val ringCellsF = if (ringRawsDeduped.isNotEmpty()) perCostF(ringRawsDeduped) else null
            val skillsMaxRangeF = if (rangeDim == 1) 0 else skillBranches.sumOf { (pool, infos) -> infos.filter { it.range > 0 }.sumOf { it.range * minOf(it.cap, pool) } }
            var rangeLeftF =
                if (rangeDim == 1) {
                    Int.MAX_VALUE
                } else {
                    slotCellsF.sumOf { maxRangeOfF(it.second) } + (weaponCellsF?.let { maxRangeOfF(it) } ?: 0) + (ringCellsF?.let { maxRangeOfF(it) } ?: 0) + skillsMaxRangeF
                }

            fun applyItemStageF(
                cells: Map<Int, Frontier>,
                band: IntArray?,
            ) {
                if (rangeDim > 1) rangeLeftF -= maxRangeOfF(cells)
                applyCellsF(cells, rangeLeftF, band)
            }
            val itemStagesF =
                slotCellsF.map { (type, cells) -> "slot:${type.name}" to cells } +
                    listOfNotNull(weaponCellsF?.let { "weapons" to it }, ringCellsF?.let { "rings" to it })
            // v52 RANGE row: the stages run in decreasing cost-cell count, so the wide ones (the weapon pairs, the ring pairs) meet
            // a still-small state set instead of the fully range-split one at the end — the DP is a commutative convolution, so
            // every value is unchanged (the four orders tried gave one ledger), only the work moves: CRA 245 GUI-default fast
            // tier 40.6 s → 24.1 s on one thread (21.2 s target-blind). The target-blind order (rangeDim 1) is untouched.
            val orderedStagesF = if (rangeDim == 1) itemStagesF else itemStagesF.sortedByDescending { it.second.size }
            // (The item stages are applied below, after [branchCellsF]: the dead-label filter needs the skill cells' AP /
            // crit reach before the first item stage runs. A pure move — the stage order is unchanged.)

            // Skills: per branch, enumerate the crit/ap/di/mp/MP+graw point split; the remaining points
            // fill graw greedily by rate at the segment's fold crit — the exact pass's own shape (exact at
            // the fold point, ≥ any c in the segment).
            fun branchCellsF(
                infos: List<SkillVarInfo>,
                pool: Int,
            ): Map<Int, Frontier> {
                val critVar = infos.firstOrNull { it.crit != 0 }
                val apVar = infos.firstOrNull { it.ap != 0 }
                val diVars = infos.filter { it.di != 0L }.sortedByDescending { it.di }
                val mpVars = infos.filter { it.mp > 0L && it.di == 0L && it.m == 0L && it.critM == 0L && it.crit == 0 && it.ap == 0 }.sortedByDescending { it.mp }
                val mpCapTotal = mpVars.sumOf { it.cap }
                // v52 RANGE row: range-carrying vars leave the graw fill and get their own exact split.
                val grawVars = infos.filter { it.di == 0L && it.crit == 0 && it.ap == 0 && it.mp == 0L && (rangeDim == 1 || it.range == 0) }
                // B1: the MP+graw vars (the Major MP point under a ramp) — their own exact split, see [mpGrawSplits].
                val mpGrawSplitsF = mpGrawSplits(infos.filter { isMpGrawVar(it) }, pool, cEffHi)
                val rangeGrawSplitsF = if (rangeDim == 1) listOf(LongArray(3)) else rangeGrawSplits(infos.filter { it.range != 0 }, pool, cEffHi)

                fun fillGraw(points: Int): Long {
                    var rem = points
                    var g = 0L
                    for (gv in grawVars.sortedByDescending { (400L + cEffHi) * it.m + 5L * cEffHi * it.critM }) {
                        if (rem <= 0) break
                        val per = (400L + cEffHi) * gv.m + 5L * cEffHi * gv.critM
                        if (per <= 0) continue
                        val take = minOf(rem, gv.cap)
                        g += take * per
                        rem -= take
                    }
                    return g
                }
                val diCapTotal = diVars.sumOf { it.cap }
                val cells = HashMap<Int, Frontier>()
                val critPts = critVar?.let { minOf(it.cap, pool) } ?: 0
                val apPtsMax = apVar?.let { minOf(it.cap, pool) } ?: 0
                for (ccPts in 0..critPts) {
                    val crit = ccPts * (critVar?.crit ?: 0)
                    if (crit > critHighF + critOff) break
                    for (apPts in 0..minOf(apPtsMax, pool - ccPts)) {
                        val ap = apPts * (apVar?.ap ?: 0)
                        if (ap > apCeilF + apOff) break
                        val rem0 = pool - ccPts - apPts
                        for (d in 0..minOf(rem0, diCapTotal)) {
                            var di = 0L
                            var left = d
                            for (dv in diVars) {
                                val take = minOf(left, dv.cap)
                                di += take * dv.di
                                left -= take
                                if (left <= 0) break
                            }
                            for (mpPts in 0..minOf(rem0 - d, mpCapTotal)) {
                                var mpv = 0L
                                var leftMp = mpPts
                                for (mv in mpVars) {
                                    val take = minOf(leftMp, mv.cap)
                                    mpv += take * mv.mp
                                    leftMp -= take
                                    if (leftMp <= 0) break
                                }
                                val ckBase = (((ap + apOff) * critDimF + (crit + critOff)) * 2 * 2) * rangeDim
                                for (x in mpGrawSplitsF) {
                                    for (y in rangeGrawSplitsF) {
                                        val fill = rem0 - d - mpPts - x[0].toInt() - y[0].toInt()
                                        if (fill < 0) continue
                                        val ck = ckBase + minOf(rangeNeed.toLong(), y[1]).toInt()
                                        cells.getOrPut(ck) { Frontier() }.add(di, fillGraw(fill) + x[2] + y[2], mpv + x[1])
                                    }
                                }
                            }
                        }
                    }
                }
                return cells
            }
            val branchCellsListF = skillBranches.map { (pool, infos) -> stageStat("skills") { branchCellsF(infos, pool) } }
            // Dead-label filter: this segment's harvest reads a state only at crit steps `c ∈ [max(cLow, CC row), cHigh]`,
            // i.e. with `crit ∈ [c − critConst − maxSubCrit, c − critConst]` — or, at c = 0 (the clamped step), any crit
            // `≤ −critConst`: no lower bound then. The AP / crit-moving stages are the item stages then the skill
            // branches, in application order; the band a state must sit in after stage i is the harvest band widened by
            // what the stages after i can still add ([stageReach]).
            val reachF = if (deadFilter) stageReach(orderedStagesF.map { it.second } + branchCellsListF, critDimF) else null
            val cLowReadF = maxOf(cLow.toLong(), ccRowTarget)
            val critBandHighF = cHigh - critConst
            val critBandLowF = if (cLowReadF <= 0L) Long.MIN_VALUE else cLowReadF - critConst - maxSubCrit

            fun toStoredF(x: Long): Int = x.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

            fun bandAfterF(stage: Int): IntArray? =
                reachF?.let { r ->
                    intArrayOf(
                        toStoredF(apBandLowF + apOff - r.apMax[stage + 1]),
                        toStoredF(apBandHighF + apOff - r.apMin[stage + 1]),
                        if (critBandLowF == Long.MIN_VALUE) Int.MIN_VALUE else toStoredF(critBandLowF + critOff - r.critMax[stage + 1]),
                        toStoredF(critBandHighF + critOff - r.critMin[stage + 1])
                    )
                }
            var stageIndexF = 0
            for ((label, cells) in orderedStagesF) {
                if (certifierCancelled()) return Long.MAX_VALUE // see the function's first lines
                stageStat(label) { applyItemStageF(cells, bandAfterF(stageIndexF)) }
                stageIndexF++
            }
            for (cellsB in branchCellsListF) {
                stageStat("skills") {
                    if (rangeDim > 1) rangeLeftF -= maxRangeOfF(cellsB)
                    applyCellsF(cellsB, rangeLeftF, bandAfterF(stageIndexF))
                }
                stageIndexF++
            }
            // v52 RANGE row: nothing after the skills adds tracked range — drop every state short of the need.
            if (rangeDim > 1) {
                stageStat("range-filter") {
                    ndF.clear()
                    for (i in 0 until dpF.liveCount) {
                        val k = dpF.liveKeys[i]
                        if (ckRangeF(k) < rangeNeed) {
                            rangePruned++
                            continue
                        }
                        ndF.put(k, dpF.slots[k] ?: continue)
                    }
                    endStageF()
                }
            }
            // v49: MP beyond the ramps' saturation collapses here (see [mpSaturationClamp]) — every value unchanged.
            if (mpSaturationClamp != Long.MAX_VALUE) {
                stageStat("mp-clamp") {
                    ndF.clear()
                    for (i in 0 until dpF.liveCount) {
                        val k = dpF.liveKeys[i]
                        val fr = dpF.slots[k] ?: continue
                        ndF.put(k, clampFrontierMp(fr, mpSaturationClamp))
                    }
                    endStageF()
                }
            }

            // Normal transition subs (j ∈ 0..mult each, n ≤ subCap; ap==crit==0). Ramps LAST, valued per
            // point from its mp axis. ∃-gate over the state's item crit/ap within this segment's c range.
            for ((sub, r, mult) in orderedNormalF) {
                if (r.ap > apCeilF) continue
                stageStat("subs") {
                    val g = grawOfF(r)
                    val pssMp =
                        if (mpRampEnabled) {
                            sub.perStatStep?.takeIf { it.source == Characteristic.MOVEMENT_POINT && it.target == Characteristic.DAMAGE_INFLICTED }
                        } else {
                            null
                        }
                    // A ramp's per-copy DI reads the state's accumulated MP — never stacked (maxCopies > 1
                    // demands perStatStep == null); defensive clamp so a future data drift stays sound.
                    val stageMult = if (pssMp == null) mult else 1
                    beginStageF()
                    for (i in 0 until dpF.liveCount) {
                        val k = dpF.liveKeys[i]
                        val fr = dpF.slots[k] ?: continue
                        val kb = k / rangeDim
                        val n0 = kb % (subCap + 1)
                        if (n0 >= subCap) continue
                        var rest = kb / (subCap + 1)
                        rest /= 2
                        rest /= 2
                        val crit0 = rest % critDimF
                        val ap0 = rest / critDimF
                        if (!subAllowedExists(sub, crit0 - critOff, ap0 - apOff, cLow, cHigh)) continue
                        for (j in 1..minOf(stageMult, subCap - n0)) {
                            val tgt = ndF.getOrPut(k + j * rangeDim) // n0 → n0+j, other coords (range digit included) unchanged
                            fr.forEachPoint { pd, pg, pm ->
                                val di1 = if (pssMp == null) r.di else minOf(r.di, pssMp.contribution((mpFreeMax + pm).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()).toLong())
                                tgt.add(pd + j * di1, pg + j * g, pm + j * r.mp)
                            }
                        }
                    }
                    endStageF()
                }
            }

            // Epic/relic sub slot: at most one, on an equipped epic/relic item (state rarity ≥ 1). It rides
            // its DEDICATED slot, so it does NOT increment the n dimension (which counts normal-slot
            // consumers only) — the take merges into the SAME key (skip = the carried copy, take = the
            // added points; one stage call ⇒ at most one rarity sub per path).
            fun applyRaritySubF(
                options: List<Pair<Sublimation, Raw>>,
                epic: Boolean,
            ) {
                if (options.isEmpty()) return
                beginStageF()
                for (i in 0 until dpF.liveCount) {
                    val k = dpF.liveKeys[i]
                    val fr = dpF.slots[k] ?: continue
                    var rest = (k / rangeDim) / (subCap + 1)
                    val relic0 = rest % 2
                    rest /= 2
                    val epic0 = rest % 2
                    rest /= 2
                    val crit0 = rest % critDimF
                    val ap0 = rest / critDimF
                    if (epic && epic0 < 1) continue
                    if (!epic && relic0 < 1) continue
                    for ((sub, r) in options) {
                        if (!subAllowedExists(sub, crit0 - critOff, ap0 - apOff, cLow, cHigh)) continue
                        val tgt = ndF.getOrPut(k)
                        fr.forEachPoint { pd, pg, pm -> tgt.add(pd + r.di, pg + grawOfF(r), pm) }
                    }
                }
                endStageF()
            }
            if (convTaken?.rarity != SublimationRarity.EPIC && critSecret == null) applyRaritySubF(epicSubs, epic = true)
            if (convTaken?.rarity != SublimationRarity.RELIC) applyRaritySubF(relicSubs, epic = false)
            val segmentHarvestStart =
                if (fastTimingEnabled) {
                    fastDpNanos += System.nanoTime() - segmentDpStart
                    System.nanoTime()
                } else {
                    0L
                }

            // Harvest THIS SEGMENT's c range: every (cell a, crit step c) reads the states in its exact
            // band with the same budget/slot coupling as the exact pass. Point graw is folded at the
            // segment's top effective crit (≥ its value at any c in the segment); the CONSTANTS stay
            // exact per c. The force-taken conversion's condition is checked with the EXACT per-(a, c)
            // arithmetic (both are known here — same bounds as the exact pass's subAllowedAt).
            // Family-budget graw prefixes per crit step of this segment (the budget is priced with the
            // EXACT per-c fold at harvest — tighter than the segment-top point fold, still ≥ any build).
            val gpByC = Array(cHigh - cLow + 1) { grawBudgetPrefix(minOf((cLow + it), critCap).toLong()) }
            // Crit feasibility is likewise a function only of the state's crit coordinate and this
            // segment. Preserve the reference order exactly: the special clamped c=0 coordinate first,
            // then the positive direct interval in ascending order, each carrying its precomputed charge.
            val indexedCritCoordinates =
                if (indexedHarvestEnabled) {
                    Array(critDimF) { storedCrit ->
                        indexedFastHarvestCritCoordinates(
                            stateCrit = storedCrit - critOff,
                            cLow = cLow,
                            cHigh = cHigh,
                            critConst = critConst,
                            critOff = critOff,
                            maxSubCrit = maxSubCrit,
                            csWorldCrit = csWorldCrit,
                            forcedStartCritTotal = forcedStartCritTotal,
                            critBudgetSortedForCharge = critBudgetSortedForCharge
                        )
                    }
                } else {
                    null
                }

            fun harvestCoordinate(
                fr: Frontier,
                n0: Int,
                relic: Int,
                epic: Int,
                crit: Int,
                ap: Int,
                a: Int,
                apGapSubsA: Int,
                c: Int,
                critGapSubsC: Int,
            ) {
                if (n0 + critGapSubsC + apGapSubsA > subCap) return
                // v52 CC row: a build harvested at step c has actual crit ≤ c.
                if (ccRowTarget > 0 && c < ccRowTarget) return
                if (convTaken != null) {
                    if (convTaken.rarity == SublimationRarity.EPIC && epic == 0) return
                    if (convTaken.rarity == SublimationRarity.RELIC && relic == 0) return
                    val cond = convTaken.condition
                    if (cond != null) {
                        val n = (cond.value ?: 0).toLong()
                        val preCombatCritMin = maxOf(critConst + crit, c - maxStartCrit)
                        val preCombatCritMax = minOf(c.toLong(), critConst + crit + maxPermCrit)
                        val preCombatApMin = maxOf(apConst + ap, a - maxStartAp)
                        val preCombatApMax = minOf(a.toLong(), apConst + ap + maxPermAp)
                        val ok =
                            when (cond.type) {
                                SublimationConditionType.AP_AT_MOST -> preCombatApMin <= n
                                SublimationConditionType.AP_AT_LEAST -> preCombatApMax >= n
                                SublimationConditionType.AP_EXACT -> preCombatApMin <= n && n <= preCombatApMax
                                SublimationConditionType.CRIT_AT_MOST -> preCombatCritMin <= n
                                SublimationConditionType.CRIT_AT_LEAST -> preCombatCritMax >= n
                                else -> true
                            }
                        if (!ok) return
                    }
                }
                if (critSecret != null && epic == 0) return
                val cEff = minOf(c, critCap)
                // Conditional forced credits are unconditional in the FAST pass (sound
                // over-count, clamped ≥ 0 — keeps `fast ≥ exact` vs the gated exact harvest).
                val grawConstC = (400L + cEff) * (mConst + forcedCondMTotal) + 5L * cEff * (critMConst + forcedCondCmTotal)
                val freeSlots = subCap - n0 - critGapSubsC - apGapSubsA
                val gpC = gpByC[c - cLow]
                fr.forEachPoint { pd, pg, pm ->
                    // v52 MP row: same over-estimate of the build's MP as the exact harvest.
                    if (mpRowTarget > 0 && mpRowFree + pm < mpRowTarget) return@forEachPoint
                    val perHit = budgetMax(dConst + pd, grawConstC + pg, freeSlots, gpC)
                    if (perHit > fastAllCellsOut[a]) fastAllCellsOut[a] = perHit
                    // Per-crit-step harvest for the top cell (exact-pass c-loop pruning bounds).
                    if (fastPerCOut != null && a == maxCell && c < fastPerCOut.size && perHit > fastPerCOut[c]) fastPerCOut[c] = perHit
                    // ALL-cells per-(cell, crit-step) harvest (tier-1.5 segment-skip bounds).
                    if (fastPerCellC != null && c < fastPerCellC[a].size && perHit > fastPerCellC[a][c]) fastPerCellC[a][c] = perHit
                }
            }

            for (ki in 0 until dpF.liveCount) {
                val k = dpF.liveKeys[ki]
                val fr = dpF.slots[k] ?: continue
                // v52 RANGE row: a state short of the need holds no targets-met build.
                if (rangeDim > 1 && k % rangeDim < rangeNeed) continue
                var rest = k / rangeDim
                val n0 = rest % (subCap + 1)
                rest /= (subCap + 1)
                val relic = rest % 2
                rest /= 2
                val epic = rest % 2
                rest /= 2
                val crit = rest % critDimF - critOff
                val ap = rest / critDimF - apOff
                if (indexedHarvestEnabled) {
                    val apCoordinates = indexedApCoordinates!![ap + apOff]
                    val critCoordinates = indexedCritCoordinates!![crit + critOff]
                    var ai = 0
                    while (ai < apCoordinates.size) {
                        val a = apCoordinates[ai]
                        val apGapSubsA = apCoordinates[ai + 1]
                        var ci = 0
                        while (ci < critCoordinates.size) {
                            val c = critCoordinates[ci]
                            val critGapSubsC = critCoordinates[ci + 1]
                            fastHarvestCoordinates++
                            CertifierTuning.indexedFastHarvestCoordinatesForTest.incrementAndGet()
                            harvestCoordinate(fr, n0, relic, epic, crit, ap, a, apGapSubsA, c, critGapSubsC)
                            ci += 2
                        }
                        ai += 2
                    }
                } else {
                    for (a in lowCellF..maxCell) {
                        val apHighA = a - apConst
                        if (ap < apHighA - maxSubAp || ap > apHighA - minSubAp) continue
                        val apGapA = apHighA - ap
                        val apGapSubsA = if (apGapA >= 0) minSubsToCover(apGapA, apPlusSorted) else minSubsToCover(-apGapA, apMinusSorted)
                        if (apGapSubsA == Int.MAX_VALUE) continue
                        for (c in cLow..cHigh) {
                            val critItemHighC = (c - critConst).toInt()
                            val critLowBandC = if (c == 0) -critOff else critItemHighC - maxSubCrit.toInt()
                            if (crit < critLowBandC || crit > critItemHighC) continue
                            // Forced start-of-combat crit is credited before counting gap subs (mirrors
                            // the exact harvest): always present, slot already charged.
                            val critGapSubsC =
                                if (c == 0) {
                                    0
                                } else {
                                    minSubsToCover(
                                        c.toLong() - critConst - crit - csWorldCrit - forcedStartCritTotal,
                                        critBudgetSortedForCharge
                                    )
                                }
                            if (critGapSubsC == Int.MAX_VALUE) continue
                            fastHarvestCoordinates++
                            harvestCoordinate(fr, n0, relic, epic, crit, ap, a, apGapSubsA, c, critGapSubsC)
                        }
                    }
                }
            }
            if (fastTimingEnabled) fastHarvestNanos += System.nanoTime() - segmentHarvestStart
        }
        // v52 AP row: cells below the row hold no targets-met build (cell AP == actual AP); the exact pass returns 0 for them
        // too. Their per-crit-step rows (the tier-1.5 skip / exact c-loop bounds) are zeroed alike — 0 bounds their empty set.
        if (apRowTarget > 0) {
            for (a in 0 until minOf(apRowTarget, fastCellCount.toLong()).toInt()) {
                fastAllCellsOut[a] = 0L
                fastPerCellC?.get(a)?.fill(0L)
                if (a == maxCell) fastPerCOut?.fill(0L)
            }
        }
        if (rangePruned > 0L) CertifierTuning.targetAwareRangePrunedForTest.addAndGet(rangePruned)
        if (deadRefused > 0L) CertifierTuning.deadLabelsRefusedForTest.addAndGet(deadRefused)
        if (fastTimingEnabled) {
            System.err.println(
                "CERT_FAST_TIMING conv=${convTaken?.name?.en ?: "-"} critSecret=${critSecret?.name?.en ?: "-"} wr=$weaponsRestricted " +
                    "step=$fastCSegmentStep cells=$fastCellCount dpMs=${fastDpNanos / 1_000_000} harvestMs=${fastHarvestNanos / 1_000_000} " +
                    "harvestIndexed=$indexedHarvestEnabled coordinates=$fastHarvestCoordinates " +
                    "segmentsRun=$fastSegmentsRun segmentsSkipped=$fastSegmentsSkipped"
            )
        }
        if (stageStatsEnabled && stageAdds.isNotEmpty()) {
            val byScans = stageScans.entries.sortedByDescending { it.value }
            System.err.println(
                "CERT_STAGE_STATS conv=${convTaken?.name?.en ?: "-"} cs=${critSecret?.name?.en ?: "-"} wr=$weaponsRestricted " +
                    byScans.joinToString(" ") { (label, scans) -> "$label=${stageAdds[label] ?: 0}/$scans" }
            )
        }
        return 0L
    }
    // ===================== end FAST tier-1 pass ==========================================================

    // Dense DP storage (P1.3): the packed state key is a mixed-radix index into the box
    // apDim × critDim × 2 × 2 × (subCap+1), so it addresses a flat Frontier?[] directly (no hashing,
    // no Long boxing). apDim covers the loosest AP headroom (apCeil + 2·apOff); critDim grows with c,
    // so size the box for the largest crit step (c = cEnumMax) and DOUBLE-BUFFER two stores swapped
    // each stage — allocated ONCE per pass, cleared (via the live list) between crit steps and stages,
    // so no per-stage allocation happens. Every key computed for a smaller c is < this box (critDim(c)
    // ≤ maxCritDim), so one size serves all crit steps.
    val apDim = apCeil + 2 * apOff + 1
    val maxCritDim = (cEnumMax - critConst).toInt() + 2 * critOff + 1
    // The provenance backtrack decodes range-free keys — explain mode is not supported with the dim (bail, sound).
    if (explainC != null && rangeDim > 1) return Long.MAX_VALUE
    // v52 AP row: every build of a cell below the row has actual AP == the cell < target ⇒ no targets-met
    // build lives here. 0 is a sound bound over the (empty) targets-met set; the fast pass zeroes the same cells.
    if (apRowTarget > 0 && apTarget < apRowTarget) return 0L
    val denseBox = apDim * maxCritDim * 4 * (subCap + 1) * rangeDim
    val bufA = DenseDp(denseBox)
    val bufB = DenseDp(denseBox)

    // ---- Exact-pass c-loop pruning (two-tier speed) ---------------------------------------------------
    // The exact answer is `max over c of dp(c)` — ~cEnumMax nearly-identical full DPs, of which only a
    // handful can win. When the caller SUPPLIES a per-crit-step upper bound `ub[c] ≥ dp(c)` ([cPruneUbIn]
    // — harvested for free from tier-1.5's step-1 fast pass, whose per-c graw fold is exact and whose
    // state space is a strict relaxation: ∃-gates, independent skill maxima — the per-cell `fast ≥ exact`
    // lock argument, applied per c): run the argmax-ub step FIRST to seed `best` high, scan the rest
    // ascending, and SKIP any c with `ub[c] < best` (strict — `dp(c) ≤ ub(c) < best` can never raise the
    // max, and a tie `ub == best` is never skipped, so the tie-aware update below lands `bestC` on the
    // SMALLEST max-achieving c exactly like the plain ascending loop). Value and provenance are
    // byte-identical; only the number of full DPs changes. The pass deliberately does NOT compute the
    // bound itself: a per-(cell, world) step-1 self-call was MEASURED to cost as much as the exact loop
    // it prunes (lvl-110 forceTier2All 835 s → 1560 s — a 1.87× regression), so pruning happens only
    // where the bound already exists (the production badge path, where tier-1.5 just ran). Off in
    // explain mode (a single pinned c) and via [CertifierTuning.cLoopPruneEnabled] (the A/B test seam).
    val cPruneUb: LongArray? =
        if (explainC == null && CertifierTuning.cLoopPruneEnabled && cPruneUbIn != null && cPruneUbIn.size >= cEnumMax + 1) {
            cPruneUbIn
        } else {
            null
        }
    val cSeed = cPruneUb?.let { ub -> (0..cEnumMax).maxByOrNull { ub[it] } } ?: -1
    // Processing order: the seed first (its DP sets `best` near the max so the ascending scan prunes),
    // then ascending. Without bounds this is the plain ascending loop, byte-for-byte.
    val cOrder = if (cPruneUb != null && cSeed >= 0) listOf(cSeed) + (0..cEnumMax).filter { it != cSeed } else (0..cEnumMax).toList()

    val perCObserver = CertifierTuning.exactPerCObserverForTest
    var best = 0L
    var bestDbg = ""
    var bestC = -1
    var bestKey = 0L
    var bestPt: LongArray? = null
    for (c in cOrder) {
        if (explainC != null && c != explainC) continue
        // v52 CC row: a build harvested at crit step c has actual crit ≤ c (c is its arithmetic total,
        // budget subs included), so a step below the row holds no targets-met build.
        if (ccRowTarget > 0 && c < ccRowTarget) continue
        if (cPruneUb != null && c != cSeed && cPruneUb[c] < best) {
            CertifierTuning.cPruneSkippedForTest.incrementAndGet()
            continue // ub[c] < best ⇒ dp(c) ≤ ub[c] < best — this crit step can never raise the max
        }
        if (cPruneUb != null && cPruneFloor != null && cPruneUb[c] < cPruneFloor()) {
            CertifierTuning.cPruneCrossWorldSkippedForTest.incrementAndGet()
            continue // ub[c] < another world's value ⇒ this step can never raise the CELL's max
        }
        // c is the ARITHMETIC crit total (bands, budget gaps and conditions use it exactly); the
        // VALUE uses the capped effective rate — over-cap cells price their crit at critCap.
        val cEff = minOf(c, critCap)
        // The crit dimension is the build's PRE-sub crit (base+passive folded into critConst): items,
        // runes and folded skill (Luck) crit. Pure-crit subs fill the gap to the total crit c.
        // Item crit can be NEGATIVE (L'un seul −5, Epaulectriques −10), so the reachable band is
        // [−critOff, critItemHigh]; a cell below even the most negative wearable crit is infeasible.
        val critItemHigh = (c - critConst).toInt()
        if (critItemHigh < -critOff) continue
        val critItemLow = critItemHigh - maxSubCrit.toInt()
        val grawConst = (400L + cEff) * mConst + 5L * cEff * critMConst
        val dConst = 100L + diConst
        // Family-budget graw prefix at this exact crit step (see the budget block above the passes).
        val gpExact = grawBudgetPrefix(cEff.toLong())

        fun grawOf(r: Raw) = (400L + cEff) * r.m + 5L * cEff * r.critM
        // state key packs (ap, crit, epic, relic, subCount). epic/relic in {0,1}, subCount in 0..subCap.
        // ap/crit are STORED with the negative-item offsets (stored = real + apOff/critOff ≥ 0), so
        // the base-critDim packing and the % / decodes below stay non-negative. The dimension leaves
        // TWICE the offset of headroom: an intermediate stage may overshoot the final band by the
        // not-yet-applied negative capacity (equip the +2-AP amulet BEFORE the −1-AP rings) and come
        // back down — only the HARVEST enforces the exact band. 2·off covers any reachable
        // intermediate, and at c = 0 it keeps the start coordinate critOff inside critDim.
        val critDim = critItemHigh + 2 * critOff + 1

        // v52 RANGE row: the saturated range rides as the LOWEST digit (`rangeDim` = 1 ⇒ keys unchanged).
        fun key(
            ap: Int,
            crit: Int,
            epic: Int,
            relic: Int,
            n: Int,
            rng: Int = 0,
        ) = (((((ap.toLong() * critDim + crit) * 2 + epic) * 2 + relic) * (subCap + 1)) + n) * rangeDim + rng

        // Cost cells likewise carry the option's (saturated) range as their lowest digit.
        fun ckOf(r: Raw) = ((((r.ap + apOff) * critDim + (r.crit + critOff)) * 2 + r.epic) * 2 + r.relic) * rangeDim + minOf(rangeNeed, r.range)

        fun ckRange(ck: Int) = ck % rangeDim

        // Test seam ([CertifierTuning.exactPerCObserverForTest]): this crit step's harvested maximum.
        var cStepMax = 0L
        // Double-buffered dense stores: dp is the current one; each stage clears the OTHER and fills it.
        var dp = bufA
        dp.clear()
        dp.getOrPut(key(apOff, critOff, 0, 0, 0).toInt()).add(0, 0)
        // Provenance snapshots: (stage name, deep copy of dp AFTER the stage). Only in explain mode.
        val snaps = if (explainC == c && explainOut != null) mutableListOf<Pair<String, HashMap<Long, Frontier>>>() else null

        fun snap(name: String) {
            // Perf tally: snap() runs at EVERY stage boundary (init, each slot, weapons, rings, skills,
            // every sub) regardless of explain mode, so it is the single hook that measures DP size per
            // stage. Sums states (dp keys) and frontier points after each stage across all crit steps.
            if (statsEnabled) {
                statStages++
                statStates += dp.liveCount.toLong()
                for (i in 0 until dp.liveCount) statPoints += (dp.slots[dp.liveKeys[i]]?.size ?: 0).toLong()
            }
            if (snaps == null) return
            // Materialize the dense store into the old map shape (explain-only path; perf irrelevant).
            val copy = HashMap<Long, Frontier>()
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                dp.slots[k]?.let { copy[k.toLong()] = it.copy() }
            }
            snaps.add(name to copy)
        }
        snap("init")

        // Reduce a slot's items to a Frontier per (ap,crit,epic,relic) cost bucket — collapses ~470 raw
        // items to a handful of cost cells, the key speedup. Then one DP transition per cost cell.
        fun perCost(
            options: List<Raw>,
            keepWorthless: Boolean = false,
        ): Map<Int, Frontier> {
            val m = HashMap<Int, Frontier>()
            for (r in options) {
                if (r.ap > apCeil + apOff || r.crit > critItemHigh + critOff) continue
                val g = grawOf(r)
                // Skip only items worthless on EVERY axis: crit/AP are COST dimensions but also
                // resources — a pure-crit (or pure-AP) item is how high-c (high-AP) states become
                // reachable at all, so dropping it would UNDER-count those cells (unsound). A FORCED
                // slot ([keepWorthless]) keeps even a null option: equipping a zero-stat forced item is a
                // real (0,0,0) transition the MANDATORY slot needs so the state doesn't die (under-count).
                // v52 RANGE row: a pure-RANGE item is a resource for a tracked RANGE row — never worthless then.
                if (!keepWorthless && r.di <= 0 && g <= 0 && r.epic + r.relic == 0 && r.crit == 0 && r.ap == 0 && r.mp == 0L && (rangeDim == 1 || r.range == 0)) continue
                val ck = ckOf(r)
                m.getOrPut(ck) { Frontier() }.add(r.di, g, r.mp)
            }
            return m
        }

        // v52 RANGE row: the most range a cost-cell map can add (0 when untracked).
        fun maxRangeOf(cells: Map<Int, Frontier>): Int = if (rangeDim == 1) 0 else cells.keys.maxOfOrNull { ckRange(it) } ?: 0

        // [apUpper]/[critUpper] are the STORED-coordinate upper bounds this stage may keep. They are
        // stage-aware: apUpper = apCeil + apOff + (worst negative AP still available in the not-yet-
        // applied stages). A state above that can never be pulled back into the exact harvest band by
        // any remaining stage, so dropping it here is sound (see the item-stage apply loop below). At
        // the last negative-capable stage the remaining negative is 0 and apUpper collapses to the
        // exact band apCeil + apOff — the axis stops being 2× wide.
        fun applyCells(
            cells: Map<Int, Frontier>,
            apUpper: Int,
            critUpper: Int,
            mandatory: Boolean = false,
            // v52 RANGE row: the most range the stages AFTER this one can still add. A state whose saturated
            // range plus that cannot reach [rangeNeed] can never be harvested — dropping it is sound (and the lever that
            // keeps the extra dimension cheap). Int.MAX_VALUE = no pruning.
            rangeLeftAfter: Int = Int.MAX_VALUE,
            // Dead-label filter: the STORED `[apMin, apMax, critMin, critMax]` a state must sit in AFTER this stage to
            // still reach the harvest band — applied to the carried states and to the created ones, on top of the
            // historical [apUpper] / [critUpper] (which only the created states meet). Null = the historical pass.
            band: IntArray? = null,
        ) {
            val nd = if (dp === bufA) bufB else bufA
            nd.clear()
            // Carry every state forward (the "skip this stage" option = leaving the slot empty). The
            // source frontier is already non-dominated, so copy() reuses its points directly —
            // byte-identical to re-adding them through the O(n) dominance check, but without the
            // per-point rescan. A MANDATORY (forced-item, P5.1) stage skips this: the slot must be
            // equipped, so every state has to take one of the restricted forced-name cells.
            if (!mandatory) {
                for (i in 0 until dp.liveCount) {
                    val k = dp.liveKeys[i]
                    if (rangeDim > 1 && rangeLeftAfter != Int.MAX_VALUE && ckRange(k) + rangeLeftAfter < rangeNeed) {
                        rangePruned++
                        continue
                    }
                    if (band != null) {
                        val rest = ((k / rangeDim) / (subCap + 1)) / 4
                        val crit0 = rest % critDim
                        val ap0 = rest / critDim
                        if (ap0 < band[0] || ap0 > band[1] || crit0 < band[2] || crit0 > band[3]) {
                            deadRefused++
                            continue
                        }
                    }
                    nd.put(k, (dp.slots[k] ?: continue).copy())
                }
            }
            val apMinS = band?.get(0) ?: Int.MIN_VALUE
            val apMaxS = band?.get(1) ?: Int.MAX_VALUE
            val critMinS = band?.get(2) ?: Int.MIN_VALUE
            val critMaxS = band?.get(3) ?: Int.MAX_VALUE
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                val fr = dp.slots[k] ?: continue
                val rng0 = k % rangeDim
                var rest = k / rangeDim
                val n0 = rest % (subCap + 1)
                rest /= (subCap + 1)
                val relic0 = rest % 2
                rest /= 2
                val epic0 = rest % 2
                rest /= 2
                val crit0 = rest % critDim
                val ap0 = rest / critDim
                for ((ck, cfr) in cells) {
                    // Cost cells carry their deltas BIASED by (+apOff, +critOff) so every packed
                    // component is non-negative (mixed-radix decode breaks on a negative low digit:
                    // crit −10 with ap 0 would decode as ap −1 / crit +8). Un-bias on read.
                    val rrng = ck % rangeDim
                    val ckb = ck / rangeDim
                    val rrelic = ckb % 2
                    val repic = (ckb / 2) % 2
                    val rcrit = (ckb / 4) % critDim - critOff
                    val rap = (ckb / 4) / critDim - apOff
                    val ap1 = ap0 + rap
                    val crit1 = crit0 + rcrit
                    val epic1 = epic0 + repic
                    val relic1 = relic0 + rrelic
                    if (ap1 > apUpper || crit1 > critUpper || epic1 > 1 || relic1 > 1) continue
                    // Dead-label filter: the target cannot reach the harvest band any more — never created.
                    if (ap1 < apMinS || ap1 > apMaxS || crit1 < critMinS || crit1 > critMaxS) {
                        deadRefused++
                        continue
                    }
                    val rng1 = minOf(rangeNeed, rng0 + rrng)
                    if (rangeDim > 1 && rangeLeftAfter != Int.MAX_VALUE && rng1 + rangeLeftAfter < rangeNeed) {
                        rangePruned++
                        continue
                    }
                    val tgt = nd.getOrPut(key(ap1, crit1, epic1, relic1, n0, rng1).toInt())
                    fr.forEachPoint { pd, pg, pm -> cfr.forEachPoint { qd, qg, qm -> tgt.add(pd + qd, pg + qg, pm + qm) } }
                }
            }
            dp = nd
        }

        // Item slots as a REORDERABLE stage list. Only item stages carry negative AP/crit (skills add
        // only; transition subs are ap==crit==0 — the isPureAp/isPureCrit bail above guarantees it), so
        // [apOff]/[critOff] sum exactly these stages' worst negatives. Applying the biggest-negative
        // slots FIRST front-loads the headroom tightening: once a stage's negative capacity is spent,
        // every later stage prunes at a tighter band (down to the exact band after the last one). Stage
        // order is mathematically arbitrary (the DP is a commutative convolution) and provenance matches
        // stages by name, so the sort is sound. Each stage stores its worst negative (≤ 0) per axis.
        class ItemStage(
            val name: String,
            val cells: Map<Int, Frontier>,
            val apNeg: Int,
            val critNeg: Int,
            val mandatory: Boolean = false,
        ) {
            // v52 RANGE row: the most range this stage can add (for the suffix-reachability prune).
            val maxRange: Int = maxRangeOf(cells)
        }
        val itemStages = mutableListOf<ItemStage>()
        // Weapons grouped (1H+offhand OR 2H) like rarityAwareUpper.weaponOptions.
        for ((type, entries) in itemsByType) {
            if (type in weaponTypes) continue
            val forced = type in forcedSlots
            itemStages += ItemStage("slot:${type.name}", perCost(entries, keepWorthless = forced), worstAp(entries), worstCrit(entries), mandatory = forced)
        }
        if (weaponTypes.any { it in itemsByType }) {
            val oneH = itemsByType[ItemType.ONE_HANDED_WEAPONS].orEmpty()
            // World W: the NO_OFFHAND_OR_TWO_HANDED condition holds by construction — off-hand and
            // two-handed options are simply not offered (one-handed alone is allowed by the condition).
            val offH = if (weaponsRestricted) emptyList() else itemsByType[ItemType.OFF_HAND_WEAPONS].orEmpty()
            val twoH = if (weaponsRestricted) emptyList() else itemsByType[ItemType.TWO_HANDED_WEAPONS].orEmpty()
            // 1H/off-hand pair (each side optional) plus the 2H alternative, as ONE combined slot.
            val pair = mutableListOf(Raw(0, 0, 0, 0, 0, 0, 0))
            val oneOpts = listOf(Raw(0, 0, 0, 0, 0, 0, 0)) + oneH
            val offOpts = listOf(Raw(0, 0, 0, 0, 0, 0, 0)) + offH
            val combined = mutableListOf<Raw>()
            for (a in oneOpts) {
                for (b in offOpts) {
                    if (a.epic + b.epic > 1 || a.relic + b.relic > 1) continue
                    combined.add(Raw(a.di + b.di, a.m + b.m, a.critM + b.critM, a.ap + b.ap, a.crit + b.crit, a.epic + b.epic, a.relic + b.relic, a.mp + b.mp, a.range + b.range))
                }
            }
            pair.clear()
            pair.addAll(combined + twoH)
            itemStages += ItemStage("slot:weapons", perCost(pair), weaponWorstAp, weaponWorstCrit)
        }

        // Ring slot = TWO DISTINCT rings. Per plain ring take its best rune option's graw at this
        // crit rate, keep the top-2 graw per cost cell, then offer every 1-ring and 2-distinct-ring
        // combination as one slot (the same ring is never paired with itself; a same-cost pair uses
        // best + 2nd-best). MP-CARRYING rings are excluded from that pool and offered EXPLICITLY —
        // single, paired with each cost cell's best plain ring, and paired with each other — so their
        // (graw, mp) tradeoff rides the frontier instead of their MP being granted for free.
        if (ringOptionsByEquip.isNotEmpty()) {
            val mpRingEquips = ringOptionsByEquip.filter { e -> e.options.any { it.mp > 0L } }
            val plainRingEquips = ringOptionsByEquip.filter { e -> e.options.none { it.mp > 0L } }

            // Per cost cell: top-2 GRAW among DISTINCT-NAME rings. A same-name sibling (other rarity)
            // in the SAME cell is a pure alternative — it can never appear in any pair its better
            // sibling couldn't — so only the better one is kept; ACROSS cells both survive (different
            // costs) and the pairing below refuses same-name combinations like the model does.
            class RingBest(
                val g: Long,
                val name: String,
            )
            val top2 = HashMap<Int, MutableList<RingBest>>()
            // The cost cell of a ring carrying no AP / crit / rarity / tracked range: only there is a graw-≤-0 ring worthless.
            val zeroCostRingCk = ckOf(Raw(0, 0, 0, 0, 0, 0, 0))
            for ((nameKey, opts) in plainRingEquips) {
                var bestG = Long.MIN_VALUE
                // A negative-AP/crit ring packs to a NEGATIVE ck, so "no option" needs a real flag.
                var bestCk = 0
                var bestFound = false
                for (r in opts) {
                    if (r.ap > apCeil + apOff || r.crit > critItemHigh + critOff) continue
                    val g = grawOf(r)
                    if (g > bestG) {
                        bestG = g
                        bestCk = ckOf(r)
                        bestFound = true
                    }
                }
                // Skip only a ring worthless on EVERY axis, like [perCost]: crit / AP / an epic-relic carrier / tracked
                // RANGE (v52) are resources even at zero graw — a +1 AP ring whose only mastery is another element is how
                // a build reaches its AP cell. Before v52 every graw-≤-0 ring was dropped here, so such a cell's EXACT
                // value under-counted (to 0 on the `MaxDamageTargetAwareCertificateTest` zero-graw-ring repro; the fast
                // and tier-1.5 passes, whose rings are explicit options, always kept it).
                if (!bestFound || (bestG <= 0 && bestCk == zeroCostRingCk)) continue
                val lst = top2.getOrPut(bestCk) { mutableListOf() }
                val sameName = lst.indexOfFirst { it.name == nameKey }
                if (sameName >= 0) {
                    if (bestG > lst[sameName].g) lst[sameName] = RingBest(bestG, nameKey)
                } else {
                    lst += RingBest(bestG, nameKey)
                }
                lst.sortByDescending { it.g }
                while (lst.size > 2) lst.removeAt(2)
            }
            val cks = top2.keys.toList()
            val ringCells = HashMap<Int, Frontier>()

            // Cost cells carry deltas BIASED by (+apOff, +critOff) — see perCost — so plain
            // arithmetic decodes; un-bias on read, re-bias on re-encode. (The range digit sits below.)
            fun decodeAp(ck: Int) = ((ck / rangeDim) / 4) / critDim - apOff

            fun decodeCrit(ck: Int) = ((ck / rangeDim) / 4) % critDim - critOff

            fun decodeEpic(ck: Int) = ((ck / rangeDim) / 2) % 2

            fun decodeRelic(ck: Int) = (ck / rangeDim) % 2

            fun combineCells(
                a: Int,
                b: Int,
            ): Int? {
                val ap = decodeAp(a) + decodeAp(b)
                val crit = decodeCrit(a) + decodeCrit(b)
                val epic = decodeEpic(a) + decodeEpic(b)
                val relic = decodeRelic(a) + decodeRelic(b)
                if (ap > apCeil + apOff || crit > critItemHigh + critOff || epic > 1 || relic > 1) return null
                val rng = minOf(rangeNeed, ckRange(a) + ckRange(b))
                return ((((ap + apOff) * critDim + (crit + critOff)) * 2 + epic) * 2 + relic) * rangeDim + rng
            }
            for (i in cks.indices) {
                ringCells.getOrPut(cks[i]) { Frontier() }.add(0, top2.getValue(cks[i])[0].g) // one ring
                for (j in i until cks.size) {
                    val a = cks[i]
                    val b = cks[j]
                    val la = top2.getValue(a)
                    val lb = top2.getValue(b)
                    val graw =
                        if (a == b) {
                            // Same cell: the two entries are distinct names by construction.
                            (la.getOrNull(1) ?: continue).g + la[0].g
                        } else if (la[0].name != lb[0].name) {
                            la[0].g + lb[0].g
                        } else {
                            // Cross-cell name collision (Mythic vs Legendary of one ring): pair each
                            // best with the other cell's runner-up; skip if neither cell has one.
                            maxOf(
                                la.getOrNull(1)?.let { it.g + lb[0].g } ?: Long.MIN_VALUE,
                                lb.getOrNull(1)?.let { la[0].g + it.g } ?: Long.MIN_VALUE
                            ).takeIf { it != Long.MIN_VALUE } ?: continue
                        }
                    val ck = combineCells(a, b) ?: continue
                    ringCells.getOrPut(ck) { Frontier() }.add(0, graw)
                }
            }
            // MP rings: explicit options (few — their MP is why a build would wear them at all).
            val mpRingOpts =
                mpRingEquips.map { e ->
                    e.nameKey to e.options.filter { it.ap <= apCeil + apOff && it.crit <= critItemHigh + critOff }
                }
            for (i in mpRingOpts.indices) {
                val (nameI, optsI) = mpRingOpts[i]
                for (r in optsI) {
                    val ckR = ckOf(r)
                    val gR = grawOf(r)
                    ringCells.getOrPut(ckR) { Frontier() }.add(0, gR, r.mp) // mp ring alone
                    for (ckPlain in cks) {
                        val lst = top2.getValue(ckPlain)
                        // Same-name partner (the plain sibling of this MP ring) → the runner-up.
                        val partner = (if (lst[0].name != nameI) lst[0] else lst.getOrNull(1)) ?: continue
                        val ck = combineCells(ckR, ckPlain) ?: continue
                        ringCells.getOrPut(ck) { Frontier() }.add(0, gR + partner.g, r.mp)
                    }
                    for (j in i + 1 until mpRingOpts.size) {
                        val (nameJ, optsJ) = mpRingOpts[j]
                        if (nameJ == nameI) continue
                        for (r2 in optsJ) {
                            val ck2 = ckOf(r2)
                            val ck = combineCells(ckR, ck2) ?: continue
                            ringCells.getOrPut(ck) { Frontier() }.add(0, gR + grawOf(r2), r.mp + r2.mp)
                        }
                    }
                }
            }
            // Rings apply as ONE combined stage; both picks can be the most-negative ring, so the stage's
            // worst negative is twice the worst single ring — matching [apOff]/[critOff]'s `2 * worstAp`.
            // Never mandatory today: a forced RING bails above (its free second slot can't be pinned yet);
            // the flag is kept wired for the future two-pick ring rework.
            itemStages += ItemStage("slot:rings", ringCells, 2 * worstAp(allRingOptions), 2 * worstCrit(allRingOptions), mandatory = ItemType.RING in forcedSlots)
        }

        // Apply the item stages biggest-negative-capacity first, tightening the headroom as the summed
        // remaining negative shrinks. apNegLeft/critNegLeft start at the full offset (all stages pending)
        // and each apNeg (≤ 0) reduces them; after the last stage they are 0 ⇒ the exact band apCeil+apOff
        // / critItemHigh+critOff. A state above apCeil+apOff+apNegLeft can never be pulled back into the
        // harvest band by the remaining stages, so pruning it here is sound (byte-identical harvest).
        itemStages.sortBy { it.apNeg + it.critNeg }
        var apNegLeft = apOff
        var critNegLeft = critOff
        // v52 RANGE row: the range still obtainable from the stages not yet applied (items, then the skill
        // branches' range-carrying vars); 0 after the skills, when the dead states are dropped outright.
        val skillsMaxRange = if (rangeDim == 1) 0 else skillBranches.sumOf { (pool, infos) -> infos.filter { it.range > 0 }.sumOf { it.range * minOf(it.cap, pool) } }
        var rangeLeft = if (rangeDim == 1) Int.MAX_VALUE else itemStages.sumOf { it.maxRange } + skillsMaxRange
        // (The item stages are applied below, after [branchCells]: the dead-label filter needs the skill cells' AP / crit
        // reach before the first item stage runs. A pure move — the stage order is unchanged.)

        // Skill branches as pseudo-slots: enumerate the pool allocation between the single crit var
        // (→ crit dimension) and ap var (→ ap dimension), with the remaining points giving the best
        // (di, graw, mp) frontier — di vars on the frontier, mastery/critM filled greedily by graw-per-point.
        // This solves the skill allocation jointly with items/subs under the real per-branch pool cap.
        fun branchCells(
            infos: List<SkillVarInfo>,
            pool: Int,
        ): Map<Int, Frontier> {
            val critVar = infos.firstOrNull { it.crit != 0 }
            val apVar = infos.firstOrNull { it.ap != 0 }
            val diVars = infos.filter { it.di != 0L }.sortedByDescending { it.di }
            // Pure-MP skill points ride the frontier's mp axis so an MP-sourced ramp only sees them when the
            // pool actually spends the points. The Major "Movement Point and damage" point carries MP AND
            // mastery: it is neither pure MP nor a graw-fill var, so it gets its own split below (B1).
            val mpVars =
                infos
                    .filter { it.mp > 0L && it.di == 0L && it.m == 0L && it.critM == 0L && it.crit == 0 && it.ap == 0 }
                    .sortedByDescending { it.mp }
            val mpCapTotal = mpVars.sumOf { it.cap }
            // v52 RANGE row: range-carrying vars leave the graw fill and get their own exact split.
            val grawVars = infos.filter { it.di == 0L && it.crit == 0 && it.ap == 0 && it.mp == 0L && (rangeDim == 1 || it.range == 0) }
            val mpGrawSplitsX = mpGrawSplits(infos.filter { isMpGrawVar(it) }, pool, cEff.toLong())
            val rangeGrawSplitsX = if (rangeDim == 1) listOf(LongArray(3)) else rangeGrawSplits(infos.filter { it.range != 0 }, pool, cEff.toLong())

            fun fillGraw(points: Int): Long {
                var rem = points
                var g = 0L
                for (gv in grawVars.sortedByDescending { (400L + cEff) * it.m + 5L * cEff * it.critM }) {
                    if (rem <= 0) break
                    val per = (400L + cEff) * gv.m + 5L * cEff * gv.critM
                    if (per <= 0) continue
                    val take = minOf(rem, gv.cap)
                    g += take * per
                    rem -= take
                }
                return g
            }
            val diCapTotal = diVars.sumOf { it.cap }
            val cells = HashMap<Int, Frontier>()
            val critCap = critVar?.let { minOf(it.cap, pool) } ?: 0
            val apCap = apVar?.let { minOf(it.cap, pool) } ?: 0
            for (ccPts in 0..critCap) {
                val crit = ccPts * (critVar?.crit ?: 0)
                if (crit > critItemHigh + critOff) break
                for (apPts in 0..minOf(apCap, pool - ccPts)) {
                    val ap = apPts * (apVar?.ap ?: 0)
                    if (ap > apCeil + apOff) break
                    val rem0 = pool - ccPts - apPts
                    for (d in 0..minOf(rem0, diCapTotal)) {
                        var di = 0L
                        var left = d
                        for (dv in diVars) {
                            val take = minOf(left, dv.cap)
                            di += take * dv.di
                            left -= take
                            if (left <= 0) break
                        }
                        for (mpPts in 0..minOf(rem0 - d, mpCapTotal)) {
                            var mpv = 0L
                            var leftMp = mpPts
                            for (mv in mpVars) {
                                val take = minOf(leftMp, mv.cap)
                                mpv += take * mv.mp
                                leftMp -= take
                                if (leftMp <= 0) break
                            }
                            val ckBase = (((ap + apOff) * critDim + (crit + critOff)) * 2 * 2) * rangeDim
                            for (x in mpGrawSplitsX) {
                                for (y in rangeGrawSplitsX) {
                                    val fill = rem0 - d - mpPts - x[0].toInt() - y[0].toInt()
                                    if (fill < 0) continue
                                    val ck = ckBase + minOf(rangeNeed.toLong(), y[1]).toInt()
                                    cells.getOrPut(ck) { Frontier() }.add(di, fillGraw(fill) + x[2] + y[2], mpv + x[1])
                                }
                            }
                        }
                    }
                }
            }
            return cells
        }
        val branchCellsList = skillBranches.map { branchCells(it.second, it.first) }
        // Dead-label filter: this crit step's harvest reads a state only with `ap ∈ [apFloor, apCeil]` and
        // `crit ∈ [critLowBand, critItemHigh]` (critLowBand = −critOff at c = 0, the clamped step — the harvest's own
        // test). The AP / crit-moving stages are the item stages then the skill branches, in application order; after
        // stage i a state must sit in that band widened by what the stages after i can still add ([stageReach]) — on top
        // of the historical `apUpper` / `critUpper`, which stay as they were.
        val reach = if (deadFilter) stageReach(itemStages.map { it.cells } + branchCellsList, critDim) else null
        val critLowStored = (if (c == 0) -critOff else critItemLow) + critOff

        fun bandAfter(stage: Int): IntArray? =
            reach?.let { r ->
                intArrayOf(
                    apFloor + apOff - r.apMax[stage + 1],
                    apCeil + apOff - r.apMin[stage + 1],
                    critLowStored - r.critMax[stage + 1],
                    critItemHigh + critOff - r.critMin[stage + 1]
                )
            }
        var stageIndex = 0
        for (st in itemStages) {
            // B8 cooperative cancellation: poll once per DP stage (the coarsest place that still bounds latency
            // to one stage's work). A bail here returns a SOUND over-count — the fast pass turns it into a
            // shape-level bail, the exact pass keeps the cell's fast bound — so a cancelled run is never unsound,
            // only incomplete (the caller then declines to cache it and reports the badge as Unavailable).
            if (certifierCancelled()) return Long.MAX_VALUE
            // A MANDATORY (forced) stage with no in-band option would empty the DP into a 0 certificate —
            // an under-count. Keep-worthless makes a real forced item's stage non-empty; if it is still
            // empty (e.g. a worthless forced ring dropped by the graw-≤-0 prune), BAIL — sound, badge
            // honestly absent — rather than certify below a real build.
            if (st.mandatory && st.cells.isEmpty()) return Long.MAX_VALUE
            apNegLeft += st.apNeg
            critNegLeft += st.critNeg
            if (rangeDim > 1) rangeLeft -= st.maxRange
            applyCells(
                st.cells,
                apCeil + apOff + apNegLeft,
                critItemHigh + critOff + critNegLeft,
                mandatory = st.mandatory,
                rangeLeftAfter = rangeLeft,
                band = bandAfter(stageIndex)
            )
            stageIndex++
            snap(st.name)
        }
        // Skills add AP/crit only (no negative capacity), so they run at the exact band — a skill that
        // pushes AP above apCeil can never be pulled back down and is correctly dropped here.
        for ((bi, cellsB) in branchCellsList.withIndex()) {
            if (rangeDim > 1) rangeLeft -= maxRangeOf(cellsB)
            applyCells(cellsB, apCeil + apOff, critItemHigh + critOff, rangeLeftAfter = rangeLeft, band = bandAfter(stageIndex))
            stageIndex++
            snap("skills:$bi")
        }
        // v52 RANGE row: nothing after the skills adds tracked range, so every state short of [rangeNeed] is
        // dead — drop it now instead of carrying it through the sub stages to the harvest filter (same harvested set).
        if (rangeDim > 1) {
            val nd = if (dp === bufA) bufB else bufA
            nd.clear()
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                if (ckRange(k) < rangeNeed) {
                    rangePruned++
                    continue
                }
                nd.put(k, dp.slots[k] ?: continue)
            }
            dp = nd
            snap("range-filter")
        }
        // v49: MP beyond the ramps' saturation collapses here (see [mpSaturationClamp]) — every value unchanged. Its own
        // snapshot, so the provenance backtrack maps a clamped point back to its parent.
        if (mpSaturationClamp != Long.MAX_VALUE) {
            val nd = if (dp === bufA) bufB else bufA
            nd.clear()
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                nd.put(k, clampFrontierMp(dp.slots[k] ?: continue, mpSaturationClamp))
            }
            dp = nd
            snap("mp-clamp")
        }

        // Normal transition subs: j ∈ 0..mult each, count ≤ subCap (state's n field). crit==0 (pure-crit
        // subs are the budget, not transitions) so they never move the item-crit dimension. They
        // never consume the item epic/relic budget; mastery/critM (if any) fold into graw.
        // Ramps LAST: their per-point valuation reads the mp accumulated by every other normal
        // transition (Swiftness II's +1 MP now arrives only WITH its −10 DI, on the same point).
        val orderedNormalTransitions =
            stagedTransitions.sortedBy { (sub, _, _) -> if (sub.perStatStep?.source == Characteristic.MOVEMENT_POINT) 1 else 0 }
        for ((sub, r, mult) in orderedNormalTransitions) {
            if (r.ap > apCeil) continue
            val g = grawOf(r)
            // MP-sourced DI ramp: valued PER FRONTIER POINT from that point's own item MP (plus the
            // item-independent maximum) — the mastery↔MP slot competition is finally priced, because
            // a point that banked mastery did not bank MP and vice versa.
            val pssMp =
                if (mpRampEnabled) {
                    sub.perStatStep?.takeIf {
                        it.source == Characteristic.MOVEMENT_POINT && it.target == Characteristic.DAMAGE_INFLICTED
                    }
                } else {
                    null
                }
            // A ramp's per-copy DI reads the state's accumulated MP — never stacked (maxCopies > 1
            // demands perStatStep == null); defensive clamp so a future data drift stays sound.
            val stageMult = if (pssMp == null) mult else 1
            val nd = if (dp === bufA) bufB else bufA
            nd.clear()
            // Carry every state forward (the "skip this stage" option). The source frontier is already
            // non-dominated, so copy() reuses its points directly — byte-identical to re-adding them
            // through the O(n) dominance check, but without the per-point rescan.
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                nd.put(k, (dp.slots[k] ?: continue).copy())
            }
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                val fr = dp.slots[k] ?: continue
                val rng0 = k % rangeDim
                var rest = k / rangeDim
                val n0 = rest % (subCap + 1)
                if (n0 >= subCap) continue
                rest /= (subCap + 1)
                val relic0 = rest % 2
                rest /= 2
                val epic0 = rest % 2
                rest /= 2
                val crit0 = rest % critDim
                val ap0 = rest / critDim
                if (!subAllowedAt(sub, crit0 - critOff, ap0 - apOff, c)) continue
                val ap1 = ap0 + r.ap
                // Subs run after every item stage, so the AP axis is already at the exact band (no
                // negative capacity remains). Transition subs are ap==0 anyway, so this never fires.
                if (ap1 < 0 || ap1 > apCeil + apOff) continue
                for (j in 1..minOf(stageMult, subCap - n0)) {
                    val tgt = nd.getOrPut(key(ap1, crit0, epic0, relic0, n0 + j, rng0).toInt())
                    fr.forEachPoint { pd, pg, pm ->
                        val di1 =
                            if (pssMp == null) {
                                r.di
                            } else {
                                minOf(r.di, pssMp.contribution((mpFreeMax + pm).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()).toLong())
                            }
                        if (pssMp != null && System.getenv("WAKFU_MAX_DAMAGE_CERT_DEBUG") == "1" && di1 > 0) {
                            System.err.println("CERT_DEBUG_RAMP c=$c sub=${sub.name.en} stateMp=$pm di1=$di1 at ap=$ap0 crit=$crit0")
                        }
                        tgt.add(pd + j * di1, pg + j * g, pm + j * r.mp)
                    }
                }
            }
            dp = nd
            snap("sub:${sub.name.en}")
        }

        // Epic/relic sub slot: at most ONE, hosted on an equipped epic/relic ITEM (state rarity ≥1).
        // It does NOT increment the item rarity count (Σ subRarity ≤ Σ itemRarity, they coexist), and it
        // rides its DEDICATED slot — NOT the n dimension (which counts normal-slot consumers only): the
        // take merges into the SAME key (skip = the carried copy, take = the added points; one stage call
        // ⇒ at most one rarity sub per path). Per-state condition gate uses the state's item crit so
        // CRIT_AT_MOST is exact.
        fun applyRaritySub(
            options: List<Pair<Sublimation, Raw>>,
            epic: Boolean,
        ) {
            if (options.isEmpty()) return
            val nd = if (dp === bufA) bufB else bufA
            nd.clear()
            // Carry every state forward (the "skip this stage" option). The source frontier is already
            // non-dominated, so copy() reuses its points directly — byte-identical to re-adding them
            // through the O(n) dominance check, but without the per-point rescan.
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                nd.put(k, (dp.slots[k] ?: continue).copy())
            }
            for (i in 0 until dp.liveCount) {
                val k = dp.liveKeys[i]
                val fr = dp.slots[k] ?: continue
                val rng0 = k % rangeDim
                var rest = k / rangeDim
                val n0 = rest % (subCap + 1)
                rest /= (subCap + 1)
                val relic0 = rest % 2
                rest /= 2
                val epic0 = rest % 2
                rest /= 2
                val crit0 = rest % critDim
                val ap0 = rest / critDim
                if (epic && epic0 < 1) continue
                if (!epic && relic0 < 1) continue
                for ((sub, r) in options) {
                    if (!subAllowedAt(sub, crit0 - critOff, ap0 - apOff, c)) continue
                    val ap1 = ap0 + r.ap
                    // Exact band: subs run after all item stages (no negative capacity left); ap==0 here.
                    if (ap1 < 0 || ap1 > apCeil + apOff) continue
                    val tgt = nd.getOrPut(key(ap1, crit0, epic0, relic0, n0, rng0).toInt())
                    fr.forEachPoint { pd, pg, pm -> tgt.add(pd + r.di, pg + grawOf(r), pm) }
                }
            }
            dp = nd
        }
        // A force-taken epic/relic sub (conversion or Critical-Secret world) occupies THE ≤1
        // epic/relic sub slot for its rarity.
        if (convTaken?.rarity != SublimationRarity.EPIC && critSecret == null) {
            applyRaritySub(epicSubs, epic = true)
            snap("sub:epic-slot")
        }
        if (convTaken?.rarity != SublimationRarity.RELIC) {
            applyRaritySub(relicSubs, epic = false)
            snap("sub:relic-slot")
        }

        for (hi in 0 until dp.liveCount) {
            val k = dp.liveKeys[hi]
            val fr = dp.slots[k] ?: continue
            // v52 RANGE row: a state short of the need holds no targets-met build (dropped after the skills
            // already; kept here as the harvest-level statement of the filter).
            if (rangeDim > 1 && k % rangeDim < rangeNeed) continue
            var rest = k / rangeDim
            val n0 = rest % (subCap + 1)
            rest /= (subCap + 1)
            val relic = rest % 2
            rest /= 2
            val epic = rest % 2
            rest /= 2
            // Stored coordinates carry the negative-item offsets — translate back to REAL item
            // crit/AP (possibly negative) for the gap arithmetic and condition gates below.
            val crit = rest % critDim - critOff
            val ap = rest / critDim - apOff
            // Effective crit clamps at 0 (the scorer's coerceIn(0, 100)), so the c = 0 cell owns
            // EVERY state whose arithmetic total is ≤ 0 — a −10-crit item worn for its mastery
            // lands at total −7, is valued at c = 0, and must not be dropped by the exact-match
            // band (that would silently UNDER-count the c = 0 optimum).
            val critLowBand = if (c == 0) -critOff else critItemLow
            // apDim is PRE-sub AP; the sub-AP budget fills the gap to the pin ⇒ apDim ∈ [apFloor, apCeil].
            // Exact final band: intermediate stages ran with 2·off headroom, so states that
            // overshot and never came back (crit above this cell's arithmetic band) die here —
            // they belong to a higher c cell, which enumerates them with their own exact band.
            if (ap < apFloor || ap > apCeil || crit < critLowBand || crit > critItemHigh) continue
            // Slot coupling: the crit gap (c − const − items) and the AP gap to the pin are filled by
            // budget subs, each consuming a real sub slot next to the n transition subs. At c = 0 the
            // band above already guarantees the arithmetic total is ≤ 0 (clamped to an effective 0),
            // so no budget sub is needed — demanding subs to climb UP to zero would unreachable-skip
            // a build that qualifies as-is.
            // Forced start-of-combat crit is credited before counting gap subs (like the CS world's
            // crit): always present, its slot already charged — never one of the gap-covering subs.
            val critGapSubs =
                if (c == 0) 0 else minSubsToCover(c.toLong() - critConst - crit - csWorldCrit - forcedStartCritTotal, critBudgetSortedForCharge)
            val apGap = apHigh.toLong() - ap
            val apGapSubs =
                if (apGap >= 0) minSubsToCover(apGap, apPlusSorted) else minSubsToCover(-apGap, apMinusSorted)
            if (critGapSubs == Int.MAX_VALUE || apGapSubs == Int.MAX_VALUE) continue
            if (n0 + critGapSubs + apGapSubs > subCap) continue
            // Force-taken conversion sub: its rarity needs the matching equipped item, and its own
            // condition must hold at this state (same exact gate every other sub gets).
            if (convTaken != null) {
                if (convTaken.rarity == SublimationRarity.EPIC && epic == 0) continue
                if (convTaken.rarity == SublimationRarity.RELIC && relic == 0) continue
                if (!subAllowedAt(convTaken, crit, ap, c)) continue
            }
            // World C: Critical Secret is EPIC (wrapper-guaranteed) and its condition holds by
            // construction (every pre-combat critM source was zeroed) — only the item gate remains.
            if (critSecret != null && epic == 0) continue
            // P5.3: a forced plain EPIC/RELIC sub can only be socketed on an equipped item of its
            // rarity (Σ subRarity ≤ Σ itemRarity) — EXACT in the forced space: every real build hosts
            // the carrier, so no real build maps to a discarded state.
            if (forcedEpicPlain && epic == 0) continue
            if (forcedRelicPlain && relic == 0) continue
            // P5.3: a FORCED conditional sub credits its DI/mastery/critM at THIS state only when its
            // condition holds here (same exact pre-crit/pre-AP gate the choosable subs use). Its slot
            // is already charged (subCap) whether or not the condition holds — an equipped-but-inert
            // sub. Matches the model side: [appliesVar] gates a forced sub's effect on `subVar ∧
            // condHolds`. Credits are clamped ≥ 0 upstream (a negative at a maybe-holds state would
            // under-count its condition-broken builds).
            var forcedCondDiHere = 0L
            var forcedCondGrawHere = 0L
            for ((sub, credit) in forcedCondCredits) {
                if (subAllowedAt(sub, crit, ap, c)) {
                    forcedCondDiHere += credit.di
                    forcedCondGrawHere += grawOf(credit)
                }
            }
            val dConstHere = dConst + forcedCondDiHere
            val freeSlots = subCap - n0 - critGapSubs - apGapSubs
            for (i in 0 until fr.size) {
                val pd = fr.di(i)
                val pg = fr.graw(i)
                // v52 MP row: the point's mp plus every item-independent MP source (a sound over-estimate of
                // the build's actual MP) must reach the row — else no build of this point meets it.
                if (mpRowTarget > 0 && mpRowFree + fr.mp(i) < mpRowTarget) continue
                val prod = budgetMax(dConstHere + pd, grawConst + forcedCondGrawHere + pg, freeSlots, gpExact)
                if (perCObserver != null && prod > cStepMax) cStepMax = prod
                // The tie clause (`prod == best && c < bestC`) exists for the PRUNED order only: the seed
                // c runs first, so a smaller c tying its value must still win `bestC` — "smallest
                // max-achieving c", exactly the plain ascending loop's outcome (where the clause can
                // never fire, since any later tie has c ≥ bestC). bestC == -1 keeps it inert (c < -1).
                if (prod > best || (prod == best && c < bestC)) {
                    best = prod
                    bestC = c
                    bestKey = k.toLong()
                    bestPt = longArrayOf(pd, pg, fr.mp(i))
                    if (System.getenv("WAKFU_MAX_DAMAGE_CERT_DEBUG") == "1") {
                        bestDbg = "c=$c ap=$ap critDim$crit di=${dConstHere + pd} graw=${grawConst + forcedCondGrawHere + pg}"
                    }
                }
            }
        }

        perCObserver?.invoke(apTarget, c, cStepMax)

        // ---- Provenance backtrack (diagnostics only, explain mode) ----------------------------------
        // Walk the stage snapshots from the winning point backwards: at each stage find the (parent
        // point, option) whose application yields the current (state, point). Labels name the concrete
        // item / sub / skill allocation — turning the certificate VALUE into a candidate BUILD.
        if (snaps != null && explainOut != null && bestC == c) {
            val winPt = bestPt
            if (winPt == null) {
                explainOut.add("cell $apTarget: no harvested state (cell infeasible at c=$c)")
            } else {
                data class Opt(
                    val label: String,
                    val dAp: Int,
                    val dCrit: Int,
                    val dEpic: Int,
                    val dRelic: Int,
                    val dN: Int,
                    val di: Long,
                    val graw: Long,
                    val mp: Long,
                    val ramp: Sublimation? = null,
                    // E8 item A: the equipmentId(s) this option equips (empty for non-item stages — skills/subs/runes).
                    // Carried so the winning composition's ITEMS are recovered as typed ids, not parsed from [label].
                    val ids: List<Int> = emptyList(),
                )

                fun rawOpt(
                    label: String,
                    r: Raw,
                    ids: List<Int> = emptyList(),
                ) = Opt(label, r.ap, r.crit, r.epic, r.relic, 0, r.di, grawOf(r), r.mp, ids = ids)

                fun ringCk(r: Raw) = (((r.ap + apOff) * critDim + (r.crit + critOff)) * 2 + r.epic) * 2 + r.relic

                // Cost cells carry deltas BIASED by (+apOff, +critOff) — see the ring stage.
                fun ckAp(ck: Int) = (ck / 4) / critDim - apOff

                fun ckCrit(ck: Int) = (ck / 4) % critDim - critOff

                fun ckEpic(ck: Int) = (ck / 2) % 2

                fun ckRelic(ck: Int) = ck % 2

                fun stageOptions(name: String): List<Opt> =
                    when {
                        name == "slot:weapons" -> {
                            val res = mutableListOf<Opt>()
                            val none = Triple("(none)", Raw(0, 0, 0, 0, 0, 0, 0), emptyList<Int>())
                            val oneOpts =
                                listOf(none) +
                                    itemEquips
                                        .filter { it.itemType == ItemType.ONE_HANDED_WEAPONS && inWorldSlot(it) }
                                        .flatMap { e -> rawOptions(e).map { Triple(e.name.en, it, wornIds(e)) } }
                            val offOpts =
                                listOf(none) +
                                    (if (weaponsRestricted) emptyList() else itemEquips.filter { it.itemType == ItemType.OFF_HAND_WEAPONS && inWorldSlot(it) }).flatMap { e ->
                                        rawOptions(e).map { Triple(e.name.en, it, wornIds(e)) }
                                    }
                            for ((la, a, aIds) in oneOpts) {
                                for ((lb, b, bIds) in offOpts) {
                                    if (a.epic + b.epic > 1 || a.relic + b.relic > 1) continue
                                    res +=
                                        rawOpt(
                                            "$la + $lb",
                                            Raw(
                                                a.di + b.di,
                                                a.m + b.m,
                                                a.critM + b.critM,
                                                a.ap + b.ap,
                                                a.crit + b.crit,
                                                a.epic + b.epic,
                                                a.relic + b.relic,
                                                a.mp + b.mp
                                            ),
                                            aIds + bIds
                                        )
                                }
                            }
                            if (!weaponsRestricted) {
                                for (e in itemEquips.filter { it.itemType == ItemType.TWO_HANDED_WEAPONS && inWorldSlot(it) }) {
                                    for (r in rawOptions(e)) {
                                        res +=
                                            rawOpt(e.name.en, r, wornIds(e))
                                    }
                                }
                            }
                            res
                        }
                        name == "slot:rings" -> {
                            val res = mutableListOf<Opt>()
                            val rings = itemEquips.filter { it.itemType == ItemType.RING && inWorldSlot(it) } + bundleRings
                            val mpRings = rings.filter { e -> rawOptions(e).any { it.mp > 0L } }
                            val plain = rings - mpRings.toSet()

                            // Mirrors the ring stage exactly: distinct-NAME top-2 per cell, and no
                            // same-name pair anywhere (the model forbids two same-name rings).
                            data class BestRing(
                                val g: Long,
                                val ck: Int,
                                val label: String,
                                val name: String,
                                val id: Int,
                            )
                            val top2 = HashMap<Int, MutableList<BestRing>>()
                            for (e in plain) {
                                var b: BestRing? = null
                                for (r in rawOptions(e)) {
                                    if (r.ap > apCeil + apOff || r.crit > critItemHigh + critOff) continue
                                    val g = grawOf(r)
                                    if (b == null || g > b.g) b = BestRing(g, ringCk(r), e.name.en, ringKey(e), e.equipmentId)
                                }
                                // Mirrors the ring stage's v52 skip rule: worthless only at zero graw AND a zero cost cell.
                                if (b == null || (b.g <= 0 && b.ck == ringCk(Raw(0, 0, 0, 0, 0, 0, 0)))) continue
                                val lst = top2.getOrPut(b.ck) { mutableListOf() }
                                val sameName = lst.indexOfFirst { it.name == b.name }
                                if (sameName >= 0) {
                                    if (b.g > lst[sameName].g) lst[sameName] = b
                                } else {
                                    lst += b
                                }
                                lst.sortByDescending { it.g }
                                while (lst.size > 2) lst.removeAt(2)
                            }
                            for ((ck, lst) in top2) {
                                res += Opt(lst[0].label, ckAp(ck), ckCrit(ck), ckEpic(ck), ckRelic(ck), 0, 0, lst[0].g, 0, ids = listOf(lst[0].id))
                                for ((ck2, lst2) in top2) {
                                    val same = ck == ck2
                                    val g2 =
                                        if (same) {
                                            lst.getOrNull(1) ?: continue
                                        } else if (lst[0].name != lst2[0].name) {
                                            lst2[0]
                                        } else {
                                            lst2.getOrNull(1) ?: continue
                                        }
                                    res +=
                                        Opt(
                                            "${lst[0].label} + ${g2.label}",
                                            ckAp(ck) + ckAp(ck2),
                                            ckCrit(ck) + ckCrit(ck2),
                                            ckEpic(ck) + ckEpic(ck2),
                                            ckRelic(ck) + ckRelic(ck2),
                                            0,
                                            0,
                                            lst[0].g + g2.g,
                                            0,
                                            ids = listOf(lst[0].id, g2.id)
                                        )
                                }
                            }
                            for (i in mpRings.indices) {
                                val nameI = ringKey(mpRings[i])
                                for (r in rawOptions(mpRings[i])) {
                                    if (r.ap > apCeil + apOff || r.crit > critItemHigh + critOff) continue
                                    val g = grawOf(r)
                                    res += Opt(mpRings[i].name.en, r.ap, r.crit, r.epic, r.relic, 0, 0, g, r.mp, ids = listOf(mpRings[i].equipmentId))
                                    for ((ck2, lst2) in top2) {
                                        val partner = (if (lst2[0].name != nameI) lst2[0] else lst2.getOrNull(1)) ?: continue
                                        res +=
                                            Opt(
                                                "${mpRings[i].name.en} + ${partner.label}",
                                                r.ap + ckAp(ck2),
                                                r.crit + ckCrit(ck2),
                                                r.epic + ckEpic(ck2),
                                                r.relic + ckRelic(ck2),
                                                0,
                                                0,
                                                g + partner.g,
                                                r.mp,
                                                ids = listOf(mpRings[i].equipmentId, partner.id)
                                            )
                                    }
                                    for (j in i + 1 until mpRings.size) {
                                        if (ringKey(mpRings[j]) == nameI) continue
                                        for (r2 in rawOptions(mpRings[j])) {
                                            if (r2.ap > apCeil + apOff || r2.crit > critItemHigh + critOff) continue
                                            res +=
                                                Opt(
                                                    "${mpRings[i].name.en} + ${mpRings[j].name.en}",
                                                    r.ap + r2.ap,
                                                    r.crit + r2.crit,
                                                    r.epic + r2.epic,
                                                    r.relic + r2.relic,
                                                    0,
                                                    0,
                                                    g + grawOf(r2),
                                                    r.mp + r2.mp,
                                                    ids = listOf(mpRings[i].equipmentId, mpRings[j].equipmentId)
                                                )
                                        }
                                    }
                                }
                            }
                            res
                        }
                        name.startsWith("slot:") -> {
                            val slot = name.removePrefix("slot:")
                            itemEquips.filter { it.itemType.name == slot && inWorldSlot(it) }.flatMap { e -> rawOptions(e).map { r -> rawOpt(e.name.en, r, wornIds(e)) } }
                        }
                        name.startsWith("skills:") -> {
                            val bi = name.removePrefix("skills:").toInt()
                            val (pool, infos) = skillBranches[bi]
                            val res = mutableListOf<Opt>()
                            val critVar = infos.firstOrNull { it.crit != 0 }
                            val apVarI = infos.firstOrNull { it.ap != 0 }
                            val diVars = infos.filter { it.di != 0L }.sortedByDescending { it.di }
                            val mpVars =
                                infos
                                    .filter {
                                        it.mp > 0L && it.di == 0L && it.m == 0L && it.critM == 0L && it.crit == 0 && it.ap == 0
                                    }.sortedByDescending { it.mp }
                            val grawVars = infos.filter { it.di == 0L && it.crit == 0 && it.ap == 0 && it.mp == 0L }
                            // Mirrors [branchCells]' MP+graw split exactly (B1) — else the backtrack finds no parent.
                            val mpGrawSplitsE = mpGrawSplits(infos.filter { isMpGrawVar(it) }, pool, cEff.toLong())

                            fun fillG(points: Int): Long {
                                var rem = points
                                var g = 0L
                                for (gv in grawVars.sortedByDescending { (400L + cEff) * it.m + 5L * cEff * it.critM }) {
                                    if (rem <= 0) break
                                    val per = (400L + cEff) * gv.m + 5L * cEff * gv.critM
                                    if (per <= 0) continue
                                    val take = minOf(rem, gv.cap)
                                    g += take * per
                                    rem -= take
                                }
                                return g
                            }
                            val diCapTotal = diVars.sumOf { it.cap }
                            val mpCapTotal = mpVars.sumOf { it.cap }
                            for (ccPts in 0..(critVar?.let { minOf(it.cap, pool) } ?: 0)) {
                                for (apPts in 0..(apVarI?.let { minOf(it.cap, pool - ccPts) } ?: 0)) {
                                    val rem0 = pool - ccPts - apPts
                                    for (d in 0..minOf(rem0, diCapTotal)) {
                                        var di = 0L
                                        var left = d
                                        for (dv in diVars) {
                                            val take = minOf(left, dv.cap)
                                            di += take * dv.di
                                            left -= take
                                            if (left <= 0) break
                                        }
                                        for (mpPts in 0..minOf(rem0 - d, mpCapTotal)) {
                                            var mpv = 0L
                                            var leftMp = mpPts
                                            for (mv in mpVars) {
                                                val take = minOf(leftMp, mv.cap)
                                                mpv += take * mv.mp
                                                leftMp -= take
                                                if (leftMp <= 0) break
                                            }
                                            for (x in mpGrawSplitsE) {
                                                val fill = rem0 - d - mpPts - x[0].toInt()
                                                if (fill < 0) continue
                                                res +=
                                                    Opt(
                                                        "branch$bi cc=$ccPts ap=$apPts diPts=$d mpPts=$mpPts" + (if (x[0] > 0L) " mpGrawPts=${x[0]}" else ""),
                                                        apPts * (apVarI?.ap ?: 0),
                                                        ccPts * (critVar?.crit ?: 0),
                                                        0,
                                                        0,
                                                        0,
                                                        di,
                                                        fillG(fill) + x[2],
                                                        mpv + x[1]
                                                    )
                                            }
                                        }
                                    }
                                }
                            }
                            res
                        }
                        // A rarity sub occupies the epic/relic SUB slot without consuming the ITEM
                        // rarity budget (applyRaritySub) — the option must not carry dEpic/dRelic — and
                        // rides its dedicated slot, not the n dimension (dN = 0, mirroring the stage).
                        name == "sub:epic-slot" -> epicSubs.map { (sub, r) -> rawOpt(sub.name.en, r).copy(dN = 0, dAp = 0, dCrit = 0, dEpic = 0, dRelic = 0, mp = 0L) }
                        name == "sub:relic-slot" -> relicSubs.map { (sub, r) -> rawOpt(sub.name.en, r).copy(dN = 0, dAp = 0, dCrit = 0, dEpic = 0, dRelic = 0, mp = 0L) }
                        name.startsWith("sub:") -> {
                            val subName = name.removePrefix("sub:")
                            orderedNormalTransitions.filter { it.first.name.en == subName }.flatMap { (sub, r, mult) ->
                                val ramp =
                                    if (mpRampEnabled) {
                                        sub.perStatStep?.takeIf { it.source == Characteristic.MOVEMENT_POINT && it.target == Characteristic.DAMAGE_INFLICTED }?.let { sub }
                                    } else {
                                        null
                                    }
                                // Mirror the multiplicity stage: one option per copy count j (a mult > 1 sub is
                                // never a ramp, so the j-fold is linear). A dN=1-only option would break the
                                // backtrack on every stacked transition and kick E8 onto the full-pool fallback.
                                (1..(if (ramp == null) mult else 1)).map { j ->
                                    Opt(if (j == 1) sub.name.en else "${sub.name.en} ×$j", 0, 0, 0, 0, j, j * r.di, j * grawOf(r), j * r.mp, ramp)
                                }
                            }
                        }
                        else -> emptyList()
                    }

                var curKey = bestKey
                var curPt = winPt.copyOf()
                val lines = ArrayList<String>()
                for (si in snaps.indices.reversed()) {
                    if (si == 0) break
                    val stageName = snaps[si].first
                    val prev = snaps[si - 1].second
                    if (stageName == "mp-clamp") {
                        // v49: the clamp keeps the state and maps (di, graw, mp) → (di, graw, min(mp, clamp)).
                        val parent =
                            prev[curKey]?.toArrays()?.firstOrNull {
                                it[0] == curPt[0] && it[1] == curPt[1] && minOf(it[2], mpSaturationClamp) == curPt[2]
                            }
                        if (parent == null) {
                            lines += "$stageName: ??? no unclamped parent point (provenance broken here)"
                            break
                        }
                        curPt = parent.copyOf()
                        continue
                    }
                    var matched = false
                    val options = stageOptions(stageName)
                    outer@ for ((k0, fr0) in prev) {
                        val n0 = (k0 % (subCap + 1)).toInt()
                        var rest = k0 / (subCap + 1)
                        val relic0 = (rest % 2).toInt()
                        rest /= 2
                        val epic0 = (rest % 2).toInt()
                        rest /= 2
                        val crit0 = (rest % critDim).toInt()
                        val ap0 = (rest / critDim).toInt()
                        for (o in options) {
                            // ap0/crit0 are STORED (offset) coordinates; option deltas are real. This is a
                            // deliberately LOOSE pre-filter: the forward pass now prunes per-stage (tighter),
                            // but 2·off is ≥ any stage's headroom, so it still admits every real parent —
                            // the exact match is the key/point equality below, so a looser filter only
                            // skips impossible parents, never a real one. Explain output is unchanged.
                            if (ap0 + o.dAp > apCeil + 2 * apOff || crit0 + o.dCrit > critItemHigh + 2 * critOff) continue
                            if (epic0 + o.dEpic > 1 || relic0 + o.dRelic > 1 || n0 + o.dN > subCap) continue
                            if (key(ap0 + o.dAp, crit0 + o.dCrit, epic0 + o.dEpic, relic0 + o.dRelic, n0 + o.dN) != curKey) continue
                            for (p0 in fr0.toArrays()) {
                                val di1 =
                                    if (o.ramp != null) {
                                        val pss = o.ramp.perStatStep!!
                                        minOf(o.di, pss.contribution((mpFreeMax + p0[2]).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()).toLong())
                                    } else {
                                        o.di
                                    }
                                if (p0[0] + di1 == curPt[0] && p0[1] + o.graw == curPt[1] && p0[2] + o.mp == curPt[2]) {
                                    lines += "$stageName: ${o.label}  (di+$di1 graw+${o.graw} mp+${o.mp})"
                                    if (stageName.startsWith("slot:")) explainItemIds?.addAll(o.ids)
                                    curKey = k0
                                    curPt = p0.copyOf()
                                    matched = true
                                    break@outer
                                }
                            }
                        }
                    }
                    if (!matched) {
                        val skipFr = prev[curKey]
                        if (skipFr != null && skipFr.toArrays().any { it[0] == curPt[0] && it[1] == curPt[1] && it[2] == curPt[2] }) {
                            // silent skip — the stage contributed nothing to the winning point
                        } else {
                            lines += "$stageName: ??? no transition matched (provenance broken here)"
                            // Near-miss dump: decode the target state and show the closest parents.
                            var r0 = curKey / (subCap + 1)
                            val tRelic = (r0 % 2).toInt()
                            r0 /= 2
                            val tEpic = (r0 % 2).toInt()
                            r0 /= 2
                            lines +=
                                "  target key: ap=${(r0 / critDim).toInt() - apOff} crit=${(r0 % critDim).toInt() - critOff} epic=$tEpic relic=$tRelic n=${(curKey % (subCap + 1)).toInt()} pt=(${curPt[0]},${curPt[1]},${curPt[2]})"
                            lines += "  options: " + options.take(8).joinToString { "${it.label}[di${it.di},g${it.graw},mp${it.mp},dN${it.dN}]" }
                            // Exact-parent query: same (ap,crit,epic,relic) at each n — list the points.
                            var rq = curKey / (subCap + 1)
                            val qRelic = (rq % 2).toInt()
                            rq /= 2
                            val qEpic = (rq % 2).toInt()
                            rq /= 2
                            val qCrit = (rq % critDim).toInt()
                            val qAp = (rq / critDim).toInt()
                            for (nq in 0..subCap) {
                                val kq = key(qAp, qCrit, qEpic, qRelic, nq)
                                val fq = prev[kq] ?: continue
                                val near = fq.toArrays().filter { it[1] == curPt[1] }
                                lines += "  prev n=$nq sameGraw: ${near.joinToString { "(${it[0]},${it[1]},${it[2]})" }} (${fq.size} pts)"
                            }
                            for ((k0, fr0) in prev) {
                                for (p0 in fr0.toArrays()) {
                                    val dDi = curPt[0] - p0[0]
                                    val dG = curPt[1] - p0[1]
                                    val dMp = curPt[2] - p0[2]
                                    if (dDi in 0..40 && dMp in 0L..3L && k0 != curKey) {
                                        var rr = k0 / (subCap + 1)
                                        val pRelic = (rr % 2).toInt()
                                        rr /= 2
                                        val pEpic = (rr % 2).toInt()
                                        rr /= 2
                                        lines +=
                                            "  near parent: key(ap=${(rr / critDim).toInt() - apOff} crit=${(rr % critDim).toInt() - critOff} e=$pEpic r=$pRelic n=${(k0 % (subCap + 1)).toInt()}) delta=(di$dDi,g$dG,mp$dMp)"
                                        if (lines.size > 40) break
                                    }
                                }
                                if (lines.size > 40) break
                            }
                            break
                        }
                    }
                }
                lines.reverse()
                var rest = bestKey / (subCap + 1)
                rest /= 4
                val winCritDim = (rest % critDim).toInt() - critOff
                val critGap = c - critConst - winCritDim
                val cover = mutableListOf<String>()
                var covered = 0L
                for ((sub, r) in critBudgetSubs.sortedByDescending { it.second.crit }) {
                    if (covered >= critGap) break
                    covered += r.crit
                    cover += "${sub.name.en}(+${r.crit})"
                }
                explainOut.add(
                    "cell $apTarget world(conv=${convTaken?.name?.en ?: "-"} critSecret=${critSecret?.name?.en ?: "-"} weaponsRestricted=$weaponsRestricted) " +
                        "c=$c di=${100 + diConst + winPt[0]} graw=${grawConst + winPt[1]} mp=${winPt[2]} perHit=$best"
                )
                explainOut.add("crit budget cover for gap $critGap: ${cover.joinToString()}")
                explainOut.addAll(lines)
            }
        }
    }
    winningCOut?.set(0, bestC)
    if (rangePruned > 0L) CertifierTuning.targetAwareRangePrunedForTest.addAndGet(rangePruned)
    if (deadRefused > 0L) CertifierTuning.deadLabelsRefusedForTest.addAndGet(deadRefused)
    if (System.getenv("WAKFU_MAX_DAMAGE_CERT_DEBUG") == "1") System.err.println("CERT_DEBUG_BEST $bestDbg")
    if (statsEnabled) {
        System.err.println(
            "CERT_STATS ap=$apTarget conv=${convTaken?.name?.en ?: "-"} " +
                "critSecret=${critSecret?.name?.en ?: "-"} weaponsRestricted=$weaponsRestricted " +
                "stages=$statStages states=$statStates points=$statPoints addCalls=${Frontier.statsAddCalls}"
        )
    }
    return best
}

/**
 * The most a sublimation BUDGET adds with k units, for every k ≤ [cap]: `best[k]` = max of Σ_f P_f(j_f) over Σ_f j_f ≤ k, where
 * each family f (its marginal unit values in shard order) is socketed as an ordered prefix of length j_f and P_f is its prefix sum.
 * Non-decreasing in k (every family may stay out), so the harvest's endpoint argument (`budgetMax`) still holds. Sized
 * `min(total units, cap) + 1`. With non-increasing marginals in every family it equals the old sorted prefix exactly; otherwise it
 * is lower, and still covers every real build (a build's family loadout IS such a choice of prefixes).
 */
internal fun familyPrefixBudget(
    families: List<List<Long>>,
    cap: Int,
): LongArray {
    val size = minOf(families.sumOf { it.size }, maxOf(cap, 0)) + 1
    var best = LongArray(size)
    for (family in families) {
        if (family.isEmpty()) continue
        val prefix = LongArray(family.size + 1)
        for (i in family.indices) prefix[i + 1] = prefix[i] + family[i]
        val next = best.copyOf()
        for (k in 1 until size) {
            for (j in 1..minOf(family.size, k)) {
                val v = best[k - j] + prefix[j]
                if (v > next[k]) next[k] = v
            }
        }
        best = next
    }
    return best
}

internal data class LinearTermSum(
    val terms: MutableList<Term>,
    val constant: Long,
)
