package com.vigidrive.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** E9 trip logging: one CSV row per classified frame, in app external storage.
 *  Pull it with Android Studio Device Explorer or a file manager after a run. */
class TripLogger(context: Context) {
    private val file: File
    init {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        file = File(dir, "vigidrive_log_$stamp.csv")
        file.writeText(
            "timestamp_ms,label,confidence,radar_active,mode,speed_kmh,lat,lon," +
                "stopping_distance_m,sim_distance_m,sim_closing_ms,ttc_s,alert\n"
        )
    }

    @Synchronized
    fun log(
        result: FogResult, radarActive: Boolean, mode: DrivingMode,
        speedKmh: Double, lat: Double, lon: Double, stoppingM: Double,
        simDistanceM: Double, simClosingMs: Double, ttc: Double?, alert: String
    ) {
        file.appendText(
            "${System.currentTimeMillis()},${result.label},${"%.3f".format(result.confidence)}," +
                "$radarActive,${mode.wireName},${"%.1f".format(speedKmh)},$lat,$lon," +
                "${"%.1f".format(stoppingM)},$simDistanceM,$simClosingMs," +
                "${ttc?.let { "%.2f".format(it) } ?: ""},$alert\n"
        )
    }

    fun path(): String = file.absolutePath
}
