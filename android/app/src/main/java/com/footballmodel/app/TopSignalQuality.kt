package com.footballmodel.app

/**
 * Single source of truth for TOP signal quality thresholds.
 * Edge is expressed in percentage points; EV is expressed as a fraction.
 */
internal object TopSignalQuality {
    data class Preset(
        val key: String,
        val label: String,
        val probability: Double,
        val edgePp: Double,
        val ev: Double
    )

    val presets = listOf(
        Preset("basic", "Базовый", 0.60, 5.0, 0.06),
        Preset("enhanced", "Усиленный", 0.65, 7.0, 0.07),
        Preset("strict", "Строгий", 0.70, 8.0, 0.08)
    )

    fun selectedKey(raw: String?): String =
        raw?.takeIf { key -> presets.any { it.key == key } } ?: "basic"

    fun preset(key: String): Preset = presets.first { it.key == selectedKey(key) }

    fun passes(
        probability: Double,
        edgePp: Double,
        ev: Double,
        odds: Double,
        key: String?
    ): Boolean {
        val selected = preset(selectedKey(key))
        return probability.isFinite() && probability in selected.probability..1.0 &&
            edgePp.isFinite() && edgePp >= selected.edgePp &&
            ev.isFinite() && ev >= selected.ev &&
            odds.isFinite() && odds >= 1.50
    }

    /**
     * Historical bets were already accepted as TOP when they were created.
     * The Basic analytics view must not re-qualify them using today's thresholds:
     * legacy records may not contain all quality fields. Stronger presets remain
     * explicit quality filters; every preset still enforces the minimum odds.
     */
    fun passesAnalytics(
        probability: Double,
        edgePp: Double,
        ev: Double,
        odds: Double,
        key: String?
    ): Boolean {
        if (!odds.isFinite() || odds < 1.50) return false
        return when (selectedKey(key)) {
            "basic" -> true
            else -> passes(probability, edgePp, ev, odds, key)
        }
    }
}
