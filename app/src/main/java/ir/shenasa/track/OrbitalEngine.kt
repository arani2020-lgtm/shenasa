package ir.shenasa.track

import android.content.Context
import org.mozilla.javascript.Context as JsContext
import org.mozilla.javascript.Function
import org.mozilla.javascript.Scriptable
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// Holds TLEs; fast Kepler propagation for the whole constellation (Kotlin) and
// precise SGP4 via satellite.js running in Rhino (JS engine) for the subset of
// nearby/selected satellites.
class OrbitalEngine(private val ctx: Context) {

    class SatInfo(
        val tle: Tle,
        val lat: Double, val lon: Double, val altKm: Double,
        val az: Double = -1.0, val el: Double = -1.0, val rangeKm: Double = -1.0,
    )

    var tles: List<Tle> = emptyList(); private set
    var quick: List<SatInfo> = emptyList(); private set   // full constellation at lastAtMs
    private var lastAtMs = 0L
    private var recCacheFile: File? = null

    // --- Rhino/satellite.js ---
    private var jsCx: JsContext? = null
    private var jsScope: Scriptable? = null
    private var jsInitF: Function? = null
    private var jsPropF: Function? = null
    private var satrecs: MutableMap<Long, Any> = mutableMapOf()

    private fun ensureJs() {
        if (jsScope != null) return
        val cx = JsContext.enter()
        cx.optimizationLevel = -1   // interpret mode — required on Android (no JVM bytecode)
        cx.languageVersion = JsContext.VERSION_ES6
        val scope = cx.initStandardObjects()
        val asset = ctx.assets.open("satellite.min.js").bufferedReader().use { it.readText() }
        cx.evaluateString(scope, asset, "satellite.min.js", 1, null)
        jsInitF = cx.evaluateString(scope,
            "new Function('l1','l2','return satellite.twoline2satrec(l1,l2)')", "f", 1, null) as Function
        jsPropF = cx.evaluateString(scope,
            "new Function('r','ms','var p=satellite.propagate(r, new Date(ms)); return p.position ? [p.position.x,p.position.y,p.position.z] : null')",
            "f2", 1, null) as Function
        jsCx = cx; jsScope = scope
    }

    fun closeJs() {
        jsCx?.let { JsContext.exit() }
        jsCx = null; jsScope = null; jsInitF = null; jsPropF = null; satrecs.clear()
    }

    fun setTles(list: List<Tle>) {
        tles = list
        satrecs.clear()
    }

    /** Recompute the whole constellation (fast, Kepler+J2). */
    fun propagateAll(atMs: Long) {
        val out = ArrayList<SatInfo>(tles.size)
        for (t in tles) {
            val g = QuickOrbit.propagate(t, atMs)
            out.add(SatInfo(t, g[0], g[1], g[2]))
        }
        quick = out; lastAtMs = atMs
    }

    private fun recFor(t: Tle): Any? {
        satrecs[t.satnum]?.let { return it }
        val cx = jsCx ?: return null
        val rec = jsInitF!!.call(cx, jsScope, jsScope, arrayOf(t.l1, t.l2)) ?: return null
        satrecs[t.satnum] = rec
        return rec
    }

    /** Precise ECI position + geodetic + look angles for one satellite. */
    fun precise(t: Tle, atMs: Long, obsLat: Double?, obsLon: Double?, obsAltKm: Double): SatInfo? {
        ensureJs()
        val cx = jsCx ?: return null
        val rec = recFor(t) ?: return null
        val raw = jsPropF!!.call(cx, jsScope, jsScope, arrayOf(rec, atMs.toDouble()))
        if (raw == null || raw == org.mozilla.javascript.Undefined.instance) return null
        val nat = raw as? org.mozilla.javascript.NativeArray ?: return null
        fun comp(i: Int) = org.mozilla.javascript.ScriptRuntime.toNumber(nat.get(i, nat))
        val x = comp(0); val y = comp(1); val z = comp(2)
        val g = Astro.gmst(atMs)
        val geo = Astro.eciToGeodetic(x, y, z, g)
        if (obsLat != null && obsLon != null) {
            val ecef = Astro.eciToEcef(x, y, z, g)
            val obs = Astro.geodeticToEcef(obsLat, obsLon, obsAltKm)
            val la = Astro.lookAngles(obs, ecef)
            return SatInfo(t, geo[0], geo[1], geo[2], la[0], la[1], la[2])
        }
        return SatInfo(t, geo[0], geo[1], geo[2])
    }

    companion object {
        val FETCH_URLS = arrayOf(
            "https://celestrak.org/NORAD/elements/gp.php?GROUP=starlink&FORMAT=tle",
            "https://celestrak.org/NORAD/elements/gp.php?GROUP=stations&FORMAT=tle",
        )

        /** Download TLE text (multiple URLs combined). Returns null on total failure. */
        fun fetchText(timeoutMs: Int = 20000): String? {
            val sb = StringBuilder()
            for (u in FETCH_URLS) {
                try {
                    val c = URL(u).openConnection() as HttpURLConnection
                    c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
                    c.setRequestProperty("User-Agent", "Shenasa/1.0")
                    val code = c.responseCode
                    if (code == 200) {
                        val text = c.inputStream.bufferedReader().use { it.readText() }
                        if (text.contains("1 ")) sb.append(text).append('\n')
                    }
                    c.disconnect()
                } catch (e: Exception) { /* try next */ }
            }
            return if (sb.contains("1 ")) sb.toString() else null
        }

        fun parseAll(text: String): List<Tle> {
            val lines = text.lines()
            val out = ArrayList<Tle>()
            var i = 0
            while (i < lines.size - 2) {
                if (lines[i].startsWith("1 ") && lines[i + 1].startsWith("2 ")) {
                    var name = if (i > 0 && !lines[i - 1].startsWith("1 ") && !lines[i - 1].startsWith("2 "))
                        lines[i - 1] else "NORAD " + lines[i].substring(2, 7).trim()
                    name = name.trim().removePrefix("0 ")
                    val t = Tle.parseTriple(name, lines[i], lines[i + 1])
                    if (t != null) { out.add(t); i += 2; continue }
                }
                i++
            }
            return out
        }

        fun cacheFile(ctx: Context): File = File(ctx.filesDir, "tle-cache.txt")

        fun saveCache(ctx: Context, text: String) {
            try { cacheFile(ctx).writeText(text) } catch (e: Exception) { }
        }

        fun loadCache(ctx: Context): String? =
            try { cacheFile(ctx).takeIf { it.exists() && it.length() > 0 }?.readText() } catch (e: Exception) { null }
    }
}
