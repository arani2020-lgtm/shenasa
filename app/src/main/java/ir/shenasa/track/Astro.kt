package ir.shenasa.track

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Constants
object Astro {
    const val MU = 398600.4418           // km^3/s^2
    const val RE = 6378.137              // km (WGS-84 equatorial radius)
    const val J2 = 1.08262668e-3
    const val F = 1.0 / 298.257223563
    const val E2 = F * (2 - F)           // first eccentricity squared

    // Greenwich mean sidereal time (radians) — same formula as satellite.js gstime
    fun gmst(ms: Long): Double {
        val d = ms / 86400000.0 - 10957.5   // days since J2000
        val t = d / 36525.0
        var g = (280.46061837 + 360.98564736629 * d + t * t * (0.000387933 - t / 38710000.0))
        g = ((g % 360.0) + 360.0) % 360.0
        return Math.toRadians(g)
    }

    // TEME (ECI) position km -> ECEF km (rotation about Z by GMST)
    fun eciToEcef(x: Double, y: Double, z: Double, gmst: Double): DoubleArray {
        val th = atan2(y, x) - gmst
        val rxy = sqrt(x * x + y * y)
        return doubleArrayOf(rxy * cos(th), rxy * sin(th), z)
    }

    // TEME (ECI) position km -> geodetic (lat/lon deg, altitude km)
    fun eciToGeodetic(x: Double, y: Double, z: Double, gmst: Double): DoubleArray {
        val ecef = eciToEcef(x, y, z, gmst)
        val lonR = atan2(ecef[1], ecef[0])
        val rxy = sqrt(ecef[0] * ecef[0] + ecef[1] * ecef[1])
        var lat = atan2(ecef[2], rxy)
        var h = 0.0
        repeat(2) {
            val n = RE / sqrt(1 - E2 * sin(lat).pow(2))
            h = rxy / cos(lat) - n
            lat = atan2(ecef[2] + E2 * n * sin(lat), rxy)
        }
        return doubleArrayOf(Math.toDegrees(lat), Math.toDegrees(lonR), h)
    }

    // geodetic lat/lon deg -> ECEF km
    fun geodeticToEcef(latDeg: Double, lonDeg: Double, altKm: Double): DoubleArray {
        val la = Math.toRadians(latDeg)
        val lo = Math.toRadians(lonDeg)
        val n = RE / sqrt(1 - E2 * sin(la).pow(2))
        val x = (n + altKm) * cos(la) * cos(lo)
        val y = (n + altKm) * cos(la) * sin(lo)
        val z = (n * (1 - E2) + altKm) * sin(la)
        return doubleArrayOf(x, y, z)
    }

    // topocentric azimuth/elevation/range from observer to target (both ECEF km)
    fun lookAngles(obsEcef: DoubleArray, tgtEcef: DoubleArray): DoubleArray {
        val obsLat = atan2(obsEcef[2], sqrt(obsEcef[0] * obsEcef[0] + obsEcef[1] * obsEcef[1]))
        val cosLat = cos(obsLat)
        val sinLat = sin(obsLat)
        val dx = tgtEcef[0] - obsEcef[0]
        val dy = tgtEcef[1] - obsEcef[1]
        val dz = tgtEcef[2] - obsEcef[2]
        val lon = atan2(obsEcef[1], obsEcef[0])
        val rx = dx * cos(lon) + dy * sin(lon)   // north-south meridian component
        val ry = -dx * sin(lon) + dy * cos(lon)  // east component
        val e = ry
        val n = -sinLat * rx + cosLat * dz
        val u = cosLat * rx + sinLat * dz
        val range = sqrt(rx * rx + ry * ry + dz * dz)
        val az = ((Math.toDegrees(atan2(e, n)) % 360.0) + 360.0) % 360.0
        val el = Math.toDegrees(atan2(u, sqrt(e * e + n * n)))
        return doubleArrayOf(az, el, range)
    }
}

data class Tle(
    val name: String,
    val l1: String,
    val l2: String,
    val satnum: Long,
    val epochMs: Long,
    val incDeg: Double,
    val raanDeg: Double,
    val ecc: Double,
    val argpDeg: Double,
    val meanAnomDeg: Double,
    val meanMotion: Double, // revs per day
) {
    companion object {
        fun parseTriple(name: String, l1: String, l2: String): Tle? {
            if (l1.length < 68 || l2.length < 68) return null
            if (!l1.startsWith("1 ") || !l2.startsWith("2 ")) return null
            return try {
                val satnum = l1.substring(2, 7).trim().toLong()
                val yy = l1.substring(18, 20).trim().toInt()
                val doy = l1.substring(20, 32).trim().toDouble()
                val year = if (yy < 57) 2000 + yy else 1900 + yy
                val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
                cal.clear()
                cal.set(year, 0, 1, 0, 0, 0)
                val epochMs = cal.timeInMillis + ((doy - 1.0) * 86400000.0).toLong()
                Tle(
                    name = name.trim(),
                    l1 = l1, l2 = l2, satnum = satnum, epochMs = epochMs,
                    incDeg = l2.substring(8, 16).trim().toDouble(),
                    raanDeg = l2.substring(17, 25).trim().toDouble(),
                    ecc = ("0." + l2.substring(26, 33).trim()).toDouble(),
                    argpDeg = l2.substring(34, 42).trim().toDouble(),
                    meanAnomDeg = l2.substring(43, 51).trim().toDouble(),
                    meanMotion = l2.substring(52, 63).trim().toDouble(),
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}

// Fast approximate propagation (Kepler + J2 secular rates) for the whole
// constellation — used for the map; precise SGP4 (satellite.js) is used for
// the nearest/selected satellites.
object QuickOrbit {
    private val RAD = Math.PI / 180.0

    // returns geodetic doubleArrayOf(latDeg, lonDeg, altKm)
    fun propagate(t: Tle, atMs: Long): DoubleArray {
        val dtSec = (atMs - t.epochMs) / 1000.0
        val n0 = t.meanMotion * 2 * Math.PI / 86400.0        // rad/s
        val a0 = Math.cbrt(Astro.MU / (n0 * n0))
        val inc = t.incDeg * RAD
        val cosI = cos(inc)
        val p = a0 * (1 - t.ecc * t.ecc)
        val fJ2 = 1.5 * Astro.J2 * (Astro.RE / p) * (Astro.RE / p)
        val raan = t.raanDeg * RAD + fJ2 * n0 * cosI * dtSec * -1.0
        val argp = t.argpDeg * RAD + 0.5 * fJ2 * n0 * (5 * cosI * cosI - 1) * dtSec
        val m0 = t.meanAnomDeg * RAD
        val mdot = n0 * (1 + 0.5 * fJ2 * (3 * cosI * cosI - 1) * sqrt(1 - t.ecc * t.ecc))
        var m = m0 + mdot * dtSec
        // Kepler: solve E from M
        var e = m
        repeat(6) {
            e = e - (e - t.ecc * sin(e) - m) / (1 - t.ecc * cos(e))
        }
        val nu = atan2(sqrt(1 - t.ecc * t.ecc) * sin(e), cos(e) - t.ecc)
        val r = a0 * (1 - t.ecc * cos(e))
        val cO = cos(raan); val sO = sin(raan)
        val u = argp + nu
        val cu = cos(u); val su = sin(u)
        val ci = cos(inc); val si = sin(inc)
        val x = r * (cO * cu - sO * su * ci)
        val y = r * (sO * cu + cO * su * ci)
        val z = r * (su * si)
        val gmst = Astro.gmst(atMs)
        return Astro.eciToGeodetic(x, y, z, gmst)
    }
}
