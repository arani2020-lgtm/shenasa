package ir.shenasa.track

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import kotlin.math.*

class MainActivity : AppCompatActivity() {

    private lateinit var engine: OrbitalEngine
    private lateinit var radarView: RadarView
    private lateinit var nearList: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var map: MapView
    private lateinit var mapStatus: TextView
    private lateinit var wifiList: LinearLayout
    private lateinit var wifiStatus: TextView
    private lateinit var updater: Updater

    private val main = Handler(Looper.getMainLooper())
    private var obsLat: Double? = null
    private var obsLon: Double? = null
    private var obsAltKm: Double = 0.0
    private var aps: List<WifiAp> = emptyList()
    private var wifiScanner: WifiScanner? = null
    private var satMarkers: MutableList<Marker> = mutableListOf()
    private var userMarker: Marker? = null
    private var radarTab: View? = null
    private var mapTab: View? = null
    private var wifiTab: View? = null
    private var tleLoading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // crash diagnostics: record the last crash so it can be shown on screen
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                java.io.File(filesDir, "crash.txt").writeText(
                    "${java.util.Date()} thread=${t.name}\n$sw"
                )
            } catch (ignore: Exception) { }
            prevHandler?.uncaughtException(t, e)
        }
        super.onCreate(savedInstanceState)
        try {
            Configuration.getInstance().apply {
                userAgentValue = packageName
                osmdroidBasePath = cacheDir
                osmdroidTileCache = cacheDir
            }
        } catch (e: Exception) { }
        setContentView(R.layout.activity_main)

        engine = OrbitalEngine(this)
        updater = Updater(this)

        val nav = findViewById<BottomNavigationView>(R.id.nav)
        val container = findViewById<FrameLayout>(R.id.container)
        val inf = LayoutInflater.from(this)
        radarTab = inf.inflate(R.layout.tab_radar, container, false)
        mapTab = inf.inflate(R.layout.tab_map, container, false)
        wifiTab = inf.inflate(R.layout.tab_wifi, container, false)
        container.addView(radarTab)

        nav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_radar -> show(radarTab, container)
                R.id.nav_map -> { show(mapTab, container); refreshMap() }
                R.id.nav_wifi -> show(wifiTab, container)
            }
            true
        }

        radarView = radarTab!!.findViewById(R.id.radar)
        nearList = radarTab!!.findViewById(R.id.nearList)
        statusText = radarTab!!.findViewById(R.id.statusText)
        map = mapTab!!.findViewById(R.id.map)
        mapStatus = mapTab!!.findViewById(R.id.mapStatus)
        wifiList = wifiTab!!.findViewById(R.id.wifiList)
        wifiStatus = wifiTab!!.findViewById(R.id.wifiStatus)
        val btnScan = wifiTab!!.findViewById<Button>(R.id.btnScan)
        val btnTle = radarTab!!.findViewById<Button>(R.id.btnTle)
        val btnUpdate = radarTab!!.findViewById(R.id.btnUpdate) as Button

        setupMap()
        btnScan.setOnClickListener { wifiScanner?.scan() }
        btnTle.setOnClickListener { loadTle(forceNet = true) }
        btnUpdate.setOnClickListener {
            updater.check { hasUpdate, latest, url, msg ->
                Toast.makeText(this, "$msg ($latest)", Toast.LENGTH_LONG).show()
                if (hasUpdate && url != null) updater.downloadAndInstall(url, { }, { })
            }
        }

        requestPerms()
        startLocation()
        wifiScanner = WifiScanner(this) { list ->
            aps = list
            main.post { renderWifi() }
        }
        wifiScanner!!.start()
        main.post { tick() }
        loadTle(forceNet = false)
    }

    private fun show(v: View?, container: FrameLayout) {
        container.removeAllViews()
        container.addView(v)
    }

    private fun requestPerms() {
        val need = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) ActivityCompat.requestPermissions(this, need.toTypedArray(), 10)
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val listener = LocationListener { loc -> onLocation(loc) }
        try {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.allProviders.contains(p)) {
                    lm.requestLocationUpdates(p, 1000, 0f, listener)
                    lm.getLastKnownLocation(p)?.let { onLocation(it) }
                }
            }
        } catch (e: SecurityException) { }
    }

    private fun onLocation(loc: Location) {
        obsLat = loc.latitude
        obsLon = loc.longitude
        obsAltKm = loc.altitude / 1000.0
    }

    // ---------- TLE ----------
    private fun loadTle(forceNet: Boolean) {
        if (tleLoading) return
        tleLoading = true
        Thread {
            try {
                var text: String? = null
                if (forceNet || OrbitalEngine.loadCache(this) == null) {
                    text = OrbitalEngine.fetchText()
                    if (text != null) OrbitalEngine.saveCache(this, text)
                }
                if (text == null) text = OrbitalEngine.loadCache(this)
                if (text == null) text = try {
                    java.util.zip.GZIPInputStream(assets.open("tle-fallback.txt.gz"))
                        .bufferedReader().use { it.readText() }
                } catch (e: Exception) {
                    try {
                        assets.open("tle-fallback.txt").bufferedReader().use { it.readText() }
                    } catch (e2: Exception) { null }
                }
                val tles = text?.let { OrbitalEngine.parseAll(it) } ?: emptyList()
                if (tles.isNotEmpty()) engine.setTles(tles)
                engine.propagateAll(System.currentTimeMillis())
                initSgp4Subset()
                main.post {
                    tleLoading = false
                    statusText.text = if (tles.isEmpty()) getString(R.string.tle_error)
                    else "ماهواره‌ها: ${tles.size} — رادار و نقشه فعال"
                    mapStatus.text = statusText.text
                    showLastCrashIfAny()
                }
            } catch (e: Exception) {
                main.post {
                    tleLoading = false
                    statusText.text = "خطای بارگذاری: ${e.javaClass.simpleName}: ${e.message ?: ""}"
                }
            }
        }.start()
    }

    private fun showLastCrashIfAny() {
        try {
            val f = java.io.File(filesDir, "crash.txt")
            if (f.exists() && f.length() > 0) {
                val head = f.readText().lineSequence().take(6).joinToString("\n")
                nearList.addView(TextView(this).apply {
                    setTextColor(0xFFFFB454.toInt()); textSize = 12f
                    text = "گزارش کرش قبلی:\n$head"
                    setPadding(8, 8, 8, 8)
                })
            }
        } catch (e: Exception) { }
    }

    private fun initSgp4Subset() {
        // initialize precise (SGP4) recs for satellites closest to the observer
        val lat = obsLat; val lon = obsLon
        val list = if (lat != null && lon != null && engine.quick.isNotEmpty()) {
            val obs = Astro.geodeticToEcef(lat, lon, obsAltKm)
            engine.quick.mapNotNull { si ->
                val tgt = Astro.geodeticToEcef(si.lat, si.lon, si.altKm)
                val la = Astro.lookAngles(obs, tgt)
                if (la[1] > -15) Pair(si, la[2]) else null
            }.sortedBy { it.second }.take(120).map { it.first.tle }
        } else engine.quick.take(120).map { it.tle }
        val now = System.currentTimeMillis()
        for (t in list) { try { engine.precise(t, now, obsLat, obsLon, obsAltKm) } catch (e: Exception) { } }
    }

    // ---------- radar ----------
    private fun tick() {
        val now = System.currentTimeMillis()
        Thread {
            try {
                engine.propagateAll(now)
                val infos = ArrayList<OrbitalEngine.SatInfo>()
                if (obsLat != null && engine.quick.isNotEmpty()) {
                    val obs = Astro.geodeticToEcef(obsLat!!, obsLon!!, obsAltKm)
                    for (si in engine.quick) {
                        val tgt = Astro.geodeticToEcef(si.lat, si.lon, si.altKm)
                        val la = Astro.lookAngles(obs, tgt)
                        infos.add(OrbitalEngine.SatInfo(si.tle, si.lat, si.lon, si.altKm, la[0], la[1], la[2]))
                    }
                } else infos.addAll(engine.quick)
                val visible = infos.filter { it.el > 0 && it.el <= 90 && it.rangeKm > 0 }.sortedBy { it.rangeKm }
                main.post {
                    radarView.setData(visible, aps)
                    if (radarTab?.parent != null) renderNear(visible)
                }
            } catch (e: Exception) { /* keep the radar loop alive */ }
        }.start()
        main.postDelayed({ tick() }, 2000)
    }

    private fun renderNear(visible: List<OrbitalEngine.SatInfo>) {
        nearList.removeAllViews()
        val head = TextView(this).apply {
            setTextColor(ContextCompat.getColor(context, R.color.accent2)); textSize = 14f
            text = "ماهواره‌های در دید (SGP4/Kepler): ${visible.size}"
            setPadding(8, 8, 8, 8)
        }
        nearList.addView(head)
        for (s in visible.take(12)) {
            val row = TextView(this).apply {
                setTextColor(ContextCompat.getColor(context, R.color.text)); textSize = 13f
                text = "${s.tle.name} — ارتفاع ${"%.0f".format(s.el)}° · سمت ${"%.0f".format(s.az)}° · فاصله ${"%.0f".format(s.rangeKm)} km · زیرماهواره ${"%.2f".format(s.lat)}, ${"%.2f".format(s.lon)}"
                setPadding(8, 4, 8, 4)
            }
            nearList.addView(row)
        }
    }

    // ---------- map ----------
    private fun setupMap() {
        val src = object : OnlineTileSourceBase(
            "EsriImagery", 1, 19, 256, ".png",
            arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/")
        ) {
            override fun getTileURLString(pMapTileIndex: Long): String {
                val z = org.osmdroid.util.MapTileIndex.getZoom(pMapTileIndex)
                val x = org.osmdroid.util.MapTileIndex.getX(pMapTileIndex)
                val y = org.osmdroid.util.MapTileIndex.getY(pMapTileIndex)
                return "$baseUrl$z/$y/$x.png"
            }
        }
        map.setTileSource(src)
        map.setMultiTouchControls(true)
        map.controller.setZoom(6.0)
        map.controller.setCenter(GeoPoint(35.7, 51.4))
    }

    private fun refreshMap() {
        if (engine.quick.isEmpty()) return
        main.post {
            // user marker
            obsLat?.let { la ->
                if (userMarker == null) {
                    userMarker = Marker(map).apply {
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                        title = "موقعیت من (GPS)"
                    }
                    map.overlays.add(userMarker)
                }
                userMarker?.position = GeoPoint(la, obsLon!!)
            }
            // satellite markers within current bbox
            val bb: BoundingBox = try { map.boundingBox } catch (e: Exception) { return@post }
            map.overlays.removeAll(satMarkers)
            satMarkers.clear()
            var count = 0
            for (si in engine.quick) {
                if (count >= 800) break
                if (si.lat >= bb.latSouth - 2 && si.lat <= bb.latNorth + 2 &&
                    si.lon >= bb.lonWest - 2 && si.lon <= bb.lonEast + 2
                ) {
                    val m = Marker(map).apply {
                        position = GeoPoint(si.lat, si.lon)
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        title = si.tle.name
                        snippet = "ارتفاع مداری ≈ ${"%.0f".format(si.altKm)} km"
                        icon = ContextCompat.getDrawable(map.context, R.drawable.sat_dot)
                    }
                    map.overlays.add(m)
                    satMarkers.add(m)
                    count++
                }
            }
            map.invalidate()
            mapStatus.text = "نمایش ${satMarkers.size} ماهواره در محدودهٔ نقشه (تخمین Kepler) — کل: ${engine.quick.size}"
        }
    }

    // ---------- wifi ----------
    private fun renderWifi() {
        wifiList.removeAllViews()
        wifiStatus.text = "نقاط دسترسی: ${aps.size}"
        for (ap in aps.take(60)) {
            val row = TextView(this).apply {
                setTextColor(ContextCompat.getColor(context, R.color.text)); textSize = 13f
                text = "${ap.ssid} · ${ap.freqMhz}MHz کانال ${ap.channel} (${ap.band}) · ${ap.rssi}dBm · ≈${"%.0f".format(ap.estDistanceM)} متر · ${ap.security}\nBSSID: ${ap.bssid}"
                setPadding(8, 6, 8, 6)
            }
            wifiList.addView(row)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.any { it == PackageManager.PERMISSION_DENIED }) {
            Toast.makeText(this, getString(R.string.no_location), Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        wifiScanner?.stop()
        engine.closeJs()
        main.removeCallbacksAndMessages(null)
    }
}
