package com.vigidrive.app

import java.net.HttpURLConnection
import java.net.URL

/**
 * Phone -> ESP32 unit over the unit's own Wi-Fi hotspot (E7).
 * ESP32 AP: SSID "VigiDrive", gateway 192.168.4.1.
 * Plain key=value responses, no JSON library needed.
 * Call these only from a background thread.
 */
object Esp32Client {
    private const val BASE = "http://192.168.4.1"

    fun sendFogState(active: Boolean, mode: DrivingMode): String =
        get("/fog?state=${if (active) "on" else "off"}&mode=${mode.wireName}")

    fun sendSimulatedTarget(distanceM: Double, closingSpeedMs: Double): String =
        get("/sim?dist=$distanceM&speed=$closingSpeedMs")

    fun status(): String = get("/status")

    private fun get(path: String): String {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 1500
        conn.readTimeout = 1500
        conn.requestMethod = "GET"
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
