// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.engine

import dev.vibeboard.engine.decode.TapMode
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Release guards for the key decision (docs/engine-decoder.md, "Release guards for the key decision"). The published 0.3.1-rc2 showed a distorted keyboard
 * at an empty field on a fresh install: three changes that had each been checked alone (the touch term with a tail, a higher starting context weight,
 * key shapes shown) met for the first time on phones, and nothing looked at the keyboard at rest with the shipped defaults. These properties do, over
 * the real decision function ([KeyPriors.buildFieldWith]) with the shipped fresh-install configuration read from the keyboard's own constants (a changed
 * default changes what is measured here) and over a grid: every mode with context x both touch terms x context weights over the learner's whole range x
 * five contexts (empty field, sentence start, word start, mid-word with a near-certain next letter, inside a number) x printed and learned centers ([AtRest]).
 *
 * Every bound is set under what the build that fixed the number row (0.3.1-rc4 and later) measures, with the headroom said at each constant; the measured
 * values are printed (lines "ATREST"). A failure names the key, the mode, the touch term, the weight, the centers and the context.
 */
class AtRestGuardTest {
    @Test fun everyTypedKeyOwnsOneRegionHoldingItsPrintedCenter() = check(R.violations("center") + R.violations("pieces"))

    @Test fun atAWordStartNoKeyIsSqueezedOrBloated() = check(R.violations("rest"))

    @Test fun everyDigitKeepsTheShareTheNumberRowFixGuarantees() = check(R.violations("digits"))

    @Test fun functionKeysAndTheSpaceBarKeepTheirArea() = check(R.violations("function"))

    @Test fun balancedWithTheShippedDefaultsStaysCloseToThePrintedLayoutAtRest() = check(R.violations("drift"))

    @Test fun theDrawnShapesAreTheDecisionAtRestWithTheShippedDefaults() = check(R.violations("drawn"))

    @Test fun theEmptyFieldTapPointsGetTheirPrintedKeysInBalancedAndFree() {
        // a fresh install at an empty field, each mode at its start: the printed center and 0.3 key left / right and 0.3 row up / down of every digit and of q, z, x
        // (the 65 points of the device test of 0.3.1-rc4) all give the printed key. The starts of Balanced and Free are the largest that keep this (docs section 127).
        val g = AtRest.geo; val p = g.pitch
        val rh = g.byCode['a'.code]!!.cy - g.byCode['q'.code]!!.cy
        val bad = ArrayList<String>()
        for (m in listOf(TapMode.BALANCED, TapMode.FREE)) {
            val f = AtRest.field(AtRest.Config(m, AtRest.shippedTail, AtRest.shippedGamma(m)), AtRest.EMPTY_FIELD)!!
            for (c in "1234567890qzx") {
                val k = g.byCode[c.code]!!
                for ((n, d) in listOf("center" to (0.0 to 0.0), "left" to (-0.3 * p to 0.0), "right" to (0.3 * p to 0.0), "up" to (0.0 to -0.3 * rh), "down" to (0.0 to 0.3 * rh))) {
                    val x = k.cx + d.first; val y = k.cy + d.second
                    val got = f.decide(x, y, g.printedKey(x, y).code)
                    if (got != c.code) bad += "$m weight ${AtRest.shippedGamma(m)}: '$c' $n gave '${got.toChar()}'"
                }
            }
        }
        check(bad)
    }

    @Test fun theShippedConfigurationKeepsItsMeasuredShape() {
        // tighter bounds for what a fresh install does (Balanced, the plain touch term since 0.3.1-rc7, its starting weight (0.55 since 0.3.2), printed centers), set under the
        // values it measures (ATREST "shipped config"): a change of a default that reshapes the keyboard at rest fails here even when it stays inside the grid's bounds
        val s = R.rows.filter { shipped(it.c) }
        assertTrue(s.isNotEmpty(), "the shipped configuration was not measured")
        val v = ArrayList<String>()
        for (r in s) {
            val w = "${AtRest.label(r.key)}; ${r.c}, context '${r.x}'"
            if (r.key in AtRest.digits && r.own < SHIPPED_MIN_DIGIT) v += "digit keeps %.3f (bound $SHIPPED_MIN_DIGIT): $w".format(r.own)
            if (r.x.atRest && r.key in AtRest.typed && r.own < SHIPPED_REST_MIN_OWN) v += "keeps %.3f at rest (bound $SHIPPED_REST_MIN_OWN): $w".format(r.own)
            if (r.x.atRest && r.key in AtRest.typed && r.area > SHIPPED_REST_MAX_AREA) v += "owns %.3f cells at rest (bound $SHIPPED_REST_MAX_AREA): $w".format(r.area)
            if (r.key in AtRest.typed && r.detached > SHIPPED_MAX_DETACHED) v += "a detached piece of %.3f (bound $SHIPPED_MAX_DETACHED): $w".format(r.detached)
        }
        for (m in R.maps.filter { shipped(it.c) && it.x.atRest }) if (m.drift > SHIPPED_MAX_DRIFT) v += "letters' area decided as another key %.3f (bound $SHIPPED_MAX_DRIFT): ${m.c}, context '${m.x}'".format(m.drift)
        check(v)
    }

    @Test fun theShippedConfigurationIsWhatTheGuardsMeasure() {
        // the guards are about what a fresh install does: the grid must contain the shipped mode, touch term and weight
        assertTrue(R.configs.any { it.mode == AtRest.shippedMode && it.tail == AtRest.shippedTail && it.gamma == AtRest.shippedGamma() && it.offsets == "none" },
            "the shipped configuration (${AtRest.shippedMode}, tail ${AtRest.shippedTail}, weight ${AtRest.shippedGamma()}) is not in the grid")
    }

    private fun check(v: List<String>) {
        assertTrue(v.isEmpty(), "${v.size} violation(s); the first ones:\n" + v.take(25).joinToString("\n"))
    }

    companion object {
        // ---- the bounds. Measured on the build that fixed the number row (main after 0.3.1-rc4, the ATREST lines; docs section "Release guards for the key
        // decision"); each bound sits under (or over) the measured extreme with the headroom said. Three classes of centers: printed, typical learned centers,
        // far learned centers (the edges of what public typists show: a cell then belongs partly to the neighbor the finger lands on, by touch alone).
        /**
         * Smallest share of its printed cell a typed key keeps at a word start (empty field, sentence start, word start), every mode, weight (0.2 to 2) and
         * touch term. Balanced's smooth core keeps the middle 40 % of a key's width and height whatever the context, Protected's core half the cell, and
         * Free takes Balanced's limits at a word start. Measured: 0.258 printed, 0.251 typical ('r' beside a sure 't' after "i want", weight 1 or more:
         * Balanced's cap of 6 nats is reached there), 0.242 far.
         */
        const val REST_MIN_OWN = 0.22
        const val REST_MIN_OWN_FAR = 0.20
        /** Largest area a typed key owns at a word start, as a multiple of its printed cell. Measured: Protected and Balanced 3.64 printed, 3.61 typical
         *  ('t' after "i want" at weight 2); Free 4.04 (its reach is smooth beyond one pitch); far centers 4.13 */
        const val REST_MAX_AREA = 4.0
        const val REST_MAX_AREA_FREE = 4.5
        const val REST_MAX_AREA_FAR = 4.6
        /** the number row fix (0.3.1-rc4, NumberRowTest.MIN_DIGIT_SHARE): with printed or typical centers every digit keeps 80 % of its cell, in every mode, weight, touch term and context (measured 0.914) */
        const val MIN_DIGIT_SHARE = 0.80
        /**
         * With any centers the context costs a digit at most this much of its cell against the decision without context (the touch term alone, the same
         * centers): the number row is decided by touch and a key that is not a digit gains at most TapFieldParams.DIGIT_LEAD (2 nats) over it. Measured 0.138.
         */
        const val MAX_DIGIT_CONTEXT_LOSS = 0.18
        /** the space bar's share of its cell kept: its floor (2 % in Balanced and Free) and its width keep it. Measured: 0.965 printed (Protected, no floor),
         *  0.928 typical (the letters' learned centers 0.1 pitch lower take the bar's top edge by touch), 0.851 far */
        const val SPACE_MIN_OWN = 0.95
        const val SPACE_MIN_OWN_TYPICAL = 0.90
        const val SPACE_MIN_OWN_FAR = 0.80
        /**
         * A detached piece of a key's region (not the piece holding its printed center), as a share of a letter cell, in Protected and Balanced (any context)
         * and in Free at a word start. 0.05 is a square of 0.22 key widths, inside the touch spread (sd 0.30 key): a piece that small is not aimed at. Measured:
         * Protected 0.000 (0.002 far); Balanced with the single Gaussian 0.000; Balanced with the tail 0.000 up to weight 1.5 with printed centers and 0.035 at
         * weight 2 ('y' after "i want"), 0.037 typical at weight 1 ('j' in a number), 0.095 typical at weight 2, 0.324 far. The tail's wide part makes regions
         * non-convex (TapFieldTailTest bounds its second pieces); the bound for printed centers holds that to the measured size, the others are reported.
         */
        const val MAX_DETACHED = 0.05
        const val MAX_DETACHED_TYPICAL = 0.12
        const val MAX_DETACHED_FAR = 0.40
        /** Free at a word start (Balanced's cap and core, but Free's smooth reach): measured 0.146 printed ('f' after "i want", weight 1, the tail), 0.204 typical, 0.436 far */
        const val MAX_DETACHED_FREE_REST = 0.20
        const val MAX_DETACHED_FREE_REST_LEARNED = 0.50
        /** Balanced at its starting weight in any combination of the changed defaults (the tail on: weight 1.0) at a word start: the share of the letters' area decided as another key. Measured 0.153 at an empty field, 0.189 after "i want" (the tail on); the shipped plain term: SHIPPED_MAX_DRIFT */
        const val MAX_LETTER_DRIFT = 0.22

        /**
         * The shipped configuration alone (Balanced, the plain touch term, its starting weight KeyPriors.GAMMA_PLAIN_BALANCED = 0.55 since 0.3.2; printed centers), measured:
         * digits keep >= 0.914; at a word start the typed keys keep >= 0.660 of their cells and own <= 1.75 cells, no detached piece, letters decided as another key 0.099 at
         * most. The bounds sit a little outside (0.04 of a cell, 0.1 cell of area, 0.03 of drift): a change of a default that reshapes the keyboard at rest fails here. HISTORY:
         * set at weight 0.5 (0.3.1-rc8: own 0.696, area 1.68, drift 0.090, bounds 0.65 / 1.75 / 0.12); the owner's plain starts of 0.3.2 tripped it as designed (at 1.0:
         * own 0.269, area 2.89, drift 0.186, while the grid's properties held at every weight); the empty-field tap test then limited Balanced to 0.55, and the bounds follow it.
         */
        const val SHIPPED_MIN_DIGIT = 0.88
        const val SHIPPED_REST_MIN_OWN = 0.62
        const val SHIPPED_REST_MAX_AREA = 1.85
        const val SHIPPED_MAX_DETACHED = 0.01
        const val SHIPPED_MAX_DRIFT = 0.13

        fun far(c: AtRest.Config) = c.offsets.startsWith("far")
        fun typical(c: AtRest.Config) = c.offsets == "typical"
        fun detachedBound(c: AtRest.Config): Double = if (c.mode == TapMode.FREE) (if (c.offsets == "none") MAX_DETACHED_FREE_REST else MAX_DETACHED_FREE_REST_LEARNED)
            else if (far(c)) MAX_DETACHED_FAR else if (typical(c)) MAX_DETACHED_TYPICAL else MAX_DETACHED
        fun spaceBound(c: AtRest.Config): Double = if (far(c)) SPACE_MIN_OWN_FAR else if (typical(c)) SPACE_MIN_OWN_TYPICAL else SPACE_MIN_OWN
        fun restMinOwn(c: AtRest.Config): Double = if (far(c)) REST_MIN_OWN_FAR else REST_MIN_OWN
        fun restMaxArea(c: AtRest.Config): Double = if (far(c)) REST_MAX_AREA_FAR else if (c.mode == TapMode.FREE) REST_MAX_AREA_FREE else REST_MAX_AREA

        class Row(val c: AtRest.Config, val x: AtRest.Ctx, val key: Int, val own: Double, val area: Double, val detached: Double, val centerOwned: Boolean, val ownNoContext: Double)
        class MapRow(val c: AtRest.Config, val x: AtRest.Ctx, val drift: Double, val drawnBad: Int)

        class Results(val configs: List<AtRest.Config>, val rows: List<Row>, val maps: List<MapRow>) {
            private fun f2(v: Double) = String.format(java.util.Locale.ROOT, "%.3f", v)
            private fun where(r: Row) = "${AtRest.label(r.key)}; ${r.c}, context '${r.x}'"
            fun violations(p: String): List<String> = when (p) {
                "center" -> rows.filter { it.key in AtRest.typed && !it.centerOwned && !freeInWord(it) }.map { "does not own its printed center: ${where(it)}" }
                "pieces" -> rows.filter { it.key in AtRest.typed && !freeInWord(it) && it.detached > detachedBound(it.c) }
                    .map { "a detached piece of ${f2(it.detached)} of a key cell (bound ${detachedBound(it.c)}): ${where(it)}" }
                "rest" -> rows.filter { it.x.atRest && it.key in AtRest.typed && !freeInWord(it) }.flatMap { r ->
                    val lo = restMinOwn(r.c); val hi = restMaxArea(r.c)
                    listOfNotNull(if (r.own < lo) "keeps only ${f2(r.own)} of its cell at rest (bound $lo): ${where(r)}" else null,
                        if (r.area > hi) "owns ${f2(r.area)} times its cell at rest (bound $hi): ${where(r)}" else null) }
                "digits" -> rows.filter { it.key in AtRest.digits }.flatMap { r ->
                    listOfNotNull(if (!far(r.c) && r.own < MIN_DIGIT_SHARE) "keeps only ${f2(r.own)} of its cell (bound $MIN_DIGIT_SHARE): ${where(r)}" else null,
                        if (r.ownNoContext - r.own > MAX_DIGIT_CONTEXT_LOSS) "loses ${f2(r.ownNoContext - r.own)} of its cell to the context (${f2(r.ownNoContext)} without, ${f2(r.own)} with; bound $MAX_DIGIT_CONTEXT_LOSS): ${where(r)}" else null) }
                "function" -> rows.filter { it.key < 0 && (it.own < 1.0 || it.area > 1.0) }.map { "keeps ${f2(it.own)} of its cell and owns ${f2(it.area)} (want exactly its cell): ${where(it)}" } +
                    rows.filter { it.key == AtRest.SPACE && !freeInWord(it) && it.own < spaceBound(it.c) }.map { "keeps only ${f2(it.own)} of its cell (bound ${spaceBound(it.c)}): ${where(it)}" }
                "drift" -> maps.filter { (shipped(it.c) || it.c.checkDrift) && it.x.atRest && it.drift > MAX_LETTER_DRIFT }.map { "the letters' area decided as another key: ${f2(it.drift)} (bound $MAX_LETTER_DRIFT): ${it.c}, context '${it.x}'" }
                "drawn" -> maps.filter { it.x.atRest && it.drawnBad > 0 }.map { "${it.drawnBad} drawn border segments disagree with the decision: ${it.c}, context '${it.x}'" }
                else -> error(p)
            }
            /**
             * Free lets a sure key cover its neighbors (TapMode.FREE, by design; since 0.3.1-rc7 also at a word start: Balanced's limits there are off by default):
             * in Free only the number row's share, the function keys and the picture equal to the decision are bounded, letters may be covered
             */
            fun freeInWord(r: Row) = r.c.mode == TapMode.FREE

            /** the measured extremes, per mode, touch term and class of centers (the ATREST lines) */
            fun table(): List<String> {
                val out = ArrayList<String>()
                val groups = rows.groupBy { Triple(it.c.mode, it.c.tail, if (far(it.c)) "far" else if (it.c.offsets == "none") "printed" else "typical") }
                for ((g, rs) in groups.toSortedMap(compareBy({ it.first }, { it.second }, { it.third }))) {
                    val rest = rs.filter { it.x.atRest && it.key in AtRest.typed }
                    val mn = rest.minByOrNull { it.own }!!; val mx = rest.maxByOrNull { it.area }!!
                    val dg = rs.filter { it.key in AtRest.digits }; val dmin = dg.minByOrNull { it.own }!!; val dloss = dg.maxByOrNull { it.ownNoContext - it.own }!!
                    val det = rs.filter { it.key in AtRest.typed }.maxByOrNull { it.detached }!!   // Free: reported, not bounded
                    val sp = rs.filter { it.key == AtRest.SPACE }.minByOrNull { it.own }!!
                    val lost = rs.count { it.key in AtRest.typed && !it.centerOwned && !freeInWord(it) }
                    out += "ATREST table ${g.first} tail=${g.second} centers=${g.third}: rest min own ${f2(mn.own)} (${AtRest.label(mn.key)} w${mn.c.gamma} '${mn.x}') | rest max area ${f2(mx.area)} (${AtRest.label(mx.key)} w${mx.c.gamma} '${mx.x}') | digit min own ${f2(dmin.own)} (${AtRest.label(dmin.key)} w${dmin.c.gamma} '${dmin.x}') | digit context loss ${f2(dloss.ownNoContext - dloss.own)} | detached ${f2(det.detached)} (${AtRest.label(det.key)} w${det.c.gamma} ${det.c.offsets} '${det.x}') | space min ${f2(sp.own)} | centers lost $lost"
                }
                val bd = maps.filter { it.c.mode == TapMode.BALANCED && it.x.atRest }.groupBy { it.c.offsets }
                for ((o, ms) in bd) { val m = ms.maxByOrNull { it.drift }!!; out += "ATREST drift Balanced centers=$o: max ${f2(m.drift)} (w${m.c.gamma} tail=${m.c.tail} '${m.x}')" }
                for (m in maps.filter { shipped(it.c) && it.x.atRest }) out += "ATREST shipped '${m.x}': drift ${f2(m.drift)}, drawn mismatches ${m.drawnBad}"
                // the shipped configuration alone (printed centers): what a fresh install does
                rows.filter { shipped(it.c) }.let { s ->
                    val d = s.filter { it.key in AtRest.digits }.minByOrNull { it.own }!!; val rest = s.filter { it.x.atRest && it.key in AtRest.typed }
                    val mn = rest.minByOrNull { it.own }!!; val mx = rest.maxByOrNull { it.area }!!; val det = s.filter { it.key in AtRest.typed }.maxByOrNull { it.detached }!!
                    out += "ATREST shipped config: digit min own ${f2(d.own)} (${AtRest.label(d.key)} '${d.x}') | rest min own ${f2(mn.own)} (${AtRest.label(mn.key)} '${mn.x}') | rest max area ${f2(mx.area)} (${AtRest.label(mx.key)} '${mx.x}') | detached ${f2(det.detached)} (${AtRest.label(det.key)} '${det.x}')"
                    out += "ATREST violations by property (whole grid): " + listOf("center", "pieces", "rest", "digits", "function", "drift", "drawn").joinToString(" ") { "$it=${violations(it).size}" }
                }
                // per weight, Protected and Balanced: the largest detached piece, the smallest share kept at rest, the largest area at rest
                for ((g, rs) in rows.filter { it.c.mode != TapMode.FREE && it.key in AtRest.typed }.groupBy { "${it.c.mode} tail=${it.c.tail} centers=${it.c.offsets} w=${it.c.gamma}" }.toSortedMap()) {
                    val d = rs.maxByOrNull { it.detached }!!; val rest = rs.filter { it.x.atRest }
                    out += "ATREST weight $g: detached ${f2(d.detached)} (${AtRest.label(d.key)} '${d.x}') rest min own ${f2(rest.minOf { it.own })} rest max area ${f2(rest.maxOf { it.area })}"
                }
                return out
            }
        }

        /** a mode at its own starting weight with printed centers (what a fresh install shows when that mode is chosen) */
        fun startOf(c: AtRest.Config) = c.offsets == "none" && c.gamma == AtRest.shippedGamma(c.mode, c.tail) && c.layout === AtRest.standard && c.params == null
        fun shipped(c: AtRest.Config) = c.mode == AtRest.shippedMode && c.tail == AtRest.shippedTail && c.gamma == AtRest.shippedGamma() && c.offsets == "none"

        /** the grid: modes x touch terms x weights (the learner's bounds, the defaults, 0.5 ... 1.5) x centers */
        fun grid(): List<AtRest.Config> {
            val out = ArrayList<AtRest.Config>()
            for (m in listOf(TapMode.PROTECTED, TapMode.BALANCED, TapMode.FREE)) for (tail in listOf(false, true)) {
                val gs = (listOf(AtRest.gammaLo, 0.5, 1.0, 1.5, AtRest.gammaHi, AtRest.shippedGamma(m, tail))).distinct().sorted()
                for (g in gs) for (o in AtRest.OFFSETS) out += AtRest.Config(m, tail, g, o)
            }
            return out
        }

        /** measures [configs] in [contexts]: one row per key and map */
        fun measure(configs: List<AtRest.Config>, contexts: List<AtRest.Ctx>, drawn: (AtRest.Config, AtRest.Ctx) -> Boolean = { c, x -> x.atRest && (shipped(c) || startOf(c)) }): Pair<List<Row>, List<MapRow>> {
            contexts.forEach { AtRest.prior(it) }   // the decoder is not shared across threads: every prior first
            // the decision without context for each touch term and set of centers (what a digit keeps by touch alone)
            val noCtx = java.util.concurrent.ConcurrentHashMap<String, AtRest.Regions>()
            val rows = java.util.concurrent.ConcurrentLinkedQueue<Row>(); val maps = java.util.concurrent.ConcurrentLinkedQueue<MapRow>()
            configs.flatMap { c -> contexts.map { c to it } }.parallelStream().forEach { (c, x) ->
                val f = AtRest.field(c, x)
                val r = AtRest.regions(f, c.layout)
                val z = noCtx.computeIfAbsent("${c.tail} ${c.offsets} ${c.layout}") { AtRest.regions(AtRest.fieldWithoutContext(c), c.layout) }
                for (k in c.layout.geo.keys.map { it.code }) rows += Row(c, x, k, r.ownShare(k), r.areaShare(k), r.largestDetached(k), r.main[k] != 0, z.ownShare(k))
                maps += MapRow(c, x, r.lettersChanged(), if (f != null && drawn(c, x)) AtRest.drawnMismatches(f, c.layout) else 0)
            }
            return rows.toList() to maps.toList()
        }

        val R: Results by lazy {
            val configs = grid()
            val (rows, maps) = measure(configs, AtRest.CONTEXTS)
            val res = Results(configs, rows, maps)
            res.table().forEach { println(it) }
            println("ATREST grid: ${configs.size} configurations x ${AtRest.CONTEXTS.size} contexts; shipped ${AtRest.shippedMode} tail ${AtRest.shippedTail} weight ${AtRest.shippedGamma()}; learner range ${AtRest.gammaLo}..${AtRest.gammaHi}")
            for (x in AtRest.CONTEXTS) { val p = AtRest.prior(x); println("ATREST prior '$x': " + dev.vibeboard.engine.decode.KeyPrior.CODES.sortedByDescending { p.prob(it) }.take(6).joinToString(" ") { "${AtRest.label(it)}=${String.format(java.util.Locale.ROOT, "%.3f", p.prob(it))}" } + " digit 5=${String.format(java.util.Locale.ROOT, "%.1e", p.prob('5'.code))} touches=${p.touches}") }
            res
        }
    }
}
