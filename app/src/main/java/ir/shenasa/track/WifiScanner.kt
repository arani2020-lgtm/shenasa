package ir.shenasa.track

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import kotlin.math.log10
import kotlin.math.pow

data class WifiAp(
    val ssid: String,
    val bssid: String,
    val freqMhz: Int,
    val rssi: Int,
    val security: String,
) {
    val band: String get() = when {
        freqMhz >= 5925 -> "6 GHz"
        freqMhz >= 4900 -> "5 GHz"
        freqMhz >= 2400 -> "2.4 GHz"
        else -> "other"
    }
    val channel: Int get() = when {
        freqMhz in 2400..2500 -> (freqMhz - 2407) / 5 + 1
        freqMhz in 4900..5100 -> (freqMhz - 4000) / 5
        freqMhz in 5100..6000 -> (freqMhz - 5000) / 5
        freqMhz >= 5925 -> (freqMhz - 5950) / 5 + 1
        else -> 0
    }
    // Free-space path loss inverse: meters
    val estDistanceM: Double
        get() = 10.0.pow((27.55 - 20.0 * log10(freqMhz.toDouble()) - rssi) / 20.0)
}

class WifiScanner(private val ctx: Context, private val onUpdate: (List<WifiAp>) -> Unit) {

    private val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var last: List<WifiAp> = emptyList()

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            ctx.registerReceiver(receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        } catch (e: Exception) { }
        scan()
    }

    fun stop() {
        try { ctx.unregisterReceiver(receiver) } catch (e: Exception) { }
    }

    @SuppressLint("MissingPermission")
    fun scan() {
        try {
            wm.startScan()
        } catch (e: Exception) { }
        postResults()
    }

    @SuppressLint("MissingPermission")
    private fun postResults() {
        try {
            val res = wm.scanResults
            last = res.map { r ->
                WifiAp(
                    ssid = r.SSID.ifBlank { "(مخفی)" },
                    bssid = r.BSSID,
                    freqMhz = r.frequency,
                    rssi = r.level,
                    security = when {
                        r.capabilities.contains("WPA3") -> "WPA3"
                        r.capabilities.contains("SAE") -> "WPA3"
                        r.capabilities.contains("WPA2") || r.capabilities.contains("RSN") -> "WPA2"
                        r.capabilities.contains("WPA") -> "WPA"
                        r.capabilities.contains("WEP") -> "WEP"
                        else -> "بدون رمز"
                    },
                )
            }.sortedByDescending { it.rssi }
            onUpdate(last)
        } catch (e: Exception) { }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { postResults() }
    }
}
