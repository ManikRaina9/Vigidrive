package com.vigidrive.app

/** Existing backend logic: radar ON after 3 consecutive dense frames
 *  (conf >= 0.6, matching MIN_CONF in Manik's FastAPI code; SRS v0.2 says
 *  0.4 and must be updated/justified), OFF after 8 non-dense frames. */
class FogStateMachine(
    private val denseThreshold: Float = 0.6f,
    private val framesToActivate: Int = 3,
    private val framesToDeactivate: Int = 8
) {
    private var autoRadarActive: Boolean = false
    /** Manual override from Customize page: null = Auto (fog decides),
     *  true = radar forced ON, false = radar forced OFF. Wins over auto. */
    var forcedRadar: Boolean? = null
        private set
    val radarActive: Boolean get() = forcedRadar ?: autoRadarActive

    /** Set manual override; returns true if effective radar state changed. */
    fun setForced(value: Boolean?): Boolean {
        val before = radarActive
        forcedRadar = value
        return radarActive != before
    }
    private var denseStreak = 0
    private var nonDenseStreak = 0

    /** Clear radar state and both streaks when the user switches OFF. */
    fun reset() {
        autoRadarActive = false
        forcedRadar = null
        denseStreak = 0
        nonDenseStreak = 0
    }

    /** Returns true only on the frame where the state changes. */
    fun update(result: FogResult): Boolean {
        val isDense = result.label == "dense_fog" && result.confidence >= denseThreshold
        if (isDense) {
            denseStreak++
            nonDenseStreak = 0
            if (!autoRadarActive && denseStreak >= framesToActivate) {
                autoRadarActive = true
                return true
            }
        } else {
            nonDenseStreak++
            denseStreak = 0
            if (autoRadarActive && nonDenseStreak >= framesToDeactivate) {
                autoRadarActive = false
                return true
            }
        }
        return false
    }
}

enum class DrivingMode(val wireName: String, val legacyRangeCm: Int) {
    HIGHWAY("highway", 200),
    AUTOMATIC("automatic", 150),
    MOUNTAIN("mountain", 100)
}

object SafetyMath {
    /** E3 stopping distance: d = v*tr + v^2/(2*mu*g). mu is an assumption to
     *  state openly: 0.25 dense fog (wet/slippery), 0.40 otherwise. */
    fun stoppingDistanceM(speedKmh: Double, denseFog: Boolean): Double {
        val v = speedKmh / 3.6
        val mu = if (denseFog) 0.25 else 0.40
        return v * 1.5 + (v * v) / (2 * mu * 9.81)
    }

    /** E4 time-to-collision. Null when not closing. */
    fun ttcSeconds(distanceM: Double, closingSpeedMs: Double): Double? =
        if (closingSpeedMs > 0.1) distanceM / closingSpeedMs else null

    fun alertLevel(ttc: Double?): String = when {
        ttc == null -> "SAFE"
        ttc < 2.0 -> "CRITICAL"
        ttc < 4.0 -> "WARNING"
        ttc < 7.0 -> "CAUTION"
        else -> "SAFE"
    }
}
