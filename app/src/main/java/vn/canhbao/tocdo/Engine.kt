package vn.canhbao.tocdo

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.*

/** Bảng tốc độ khai thác tối đa — Điều 6, 7, 8 Thông tư 38/2024/TT-BGTVT.
 *  t = [trong KĐDC đường đôi, trong KĐDC 2 chiều, ngoài KĐDC đường đôi, ngoài KĐDC 2 chiều] */
class Veh(val id: String, val name: String, val t: IntArray)

object Law {
    val VEH = listOf(
        Veh("mc", "Xe mô tô (xe máy)", intArrayOf(60, 50, 70, 60)),
        Veh("car", "Ô tô con, xe ≤28 chỗ, tải ≤3,5 tấn", intArrayOf(60, 50, 90, 80)),
        Veh("big", "Xe >28 chỗ, xe tải >3,5 tấn", intArrayOf(60, 50, 80, 70)),
        Veh("bus", "Xe buýt, đầu kéo, ô tô chuyên dùng", intArrayOf(60, 50, 70, 60)),
        Veh("tow", "Kéo rơ moóc, xi téc, trộn bê tông", intArrayOf(60, 50, 60, 50)),
        Veh("moped", "Xe gắn máy, xe máy chuyên dùng", intArrayOf(40, 40, 40, 40)),
    )
}

class Road(val id: Long, val tags: Map<String, String>, val g: List<DoubleArray>) {
    val hw: String get() = tags["highway"] ?: ""
    val key: String get() = tags["ref"] ?: tags["name"] ?: "way$id"
}

class Cell(val roads: List<Road>, val land: List<List<DoubleArray>>, val bld: Int, val ward: String, val signs: List<Sign>)

/** Biển báo: kind = max | kdc_in | kdc_out | end. heading = hướng xe đi khi gặp biển (độ), null nếu không rõ */
data class Sign(val id: String, val lat: Double, val lon: Double, val heading: Double?, val kind: String, val value: Int, val src: String)

class Result(
    val lim: Int, val src: String, val name: String, val spoken: String, val kind: String,
    val urban: Boolean, val why: String, val cao: Boolean, val noMoto: Boolean
)

object Geo {
    private const val R = 6371000.0
    private const val RAD = PI / 180
    fun dist(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dl = (bLat - aLat) * RAD; val dn = (bLon - aLon) * RAD
        val x = sin(dl / 2).pow(2) + cos(aLat * RAD) * cos(bLat * RAD) * sin(dn / 2).pow(2)
        return 2 * R * asin(sqrt(x))
    }
    fun bearing(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val y = sin((bLon - aLon) * RAD) * cos(bLat * RAD)
        val x = cos(aLat * RAD) * sin(bLat * RAD) - sin(aLat * RAD) * cos(bLat * RAD) * cos((bLon - aLon) * RAD)
        return (atan2(y, x) / RAD + 360) % 360
    }
    fun angDiff(a: Double, b: Double): Double { val d = abs(a - b) % 360; return if (d > 180) 360 - d else d }
    fun segDist(pLat: Double, pLon: Double, a: DoubleArray, b: DoubleArray): Double {
        val k = cos(pLat * RAD) * R * RAD; val m = R * RAD
        val px = pLon * k; val py = pLat * m
        val ax = a[1] * k; val ay = a[0] * m; val bx = b[1] * k; val by = b[0] * m
        val dx = bx - ax; val dy = by - ay; val l = dx * dx + dy * dy
        var t = if (l > 0) ((px - ax) * dx + (py - ay) * dy) / l else 0.0
        t = t.coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }
    fun inPoly(lat: Double, lon: Double, g: List<DoubleArray>): Boolean {
        var ins = false; var j = g.size - 1
        for (i in g.indices) {
            val yi = g[i][0]; val xi = g[i][1]; val yj = g[j][0]; val xj = g[j][1]
            if ((yi > lat) != (yj > lat) && lon < (xj - xi) * (lat - yi) / (yj - yi) + xi) ins = !ins
            j = i
        }
        return ins
    }
}

/** Biển báo do người dùng tự lưu khi đi qua — lưu vĩnh viễn trong máy */
class UserSigns(ctx: Context) {
    private val f = File(ctx.filesDir, "user_signs.json")
    val list = mutableListOf<Sign>()
    init {
        try {
            if (f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    list.add(Sign(o.getString("id"), o.getDouble("lat"), o.getDouble("lon"),
                        if (o.has("h")) o.getDouble("h") else null, o.getString("k"), o.optInt("v"), "user"))
                }
            }
        } catch (_: Exception) {}
    }
    @Synchronized fun add(s: Sign) { list.add(s); save() }
    @Synchronized fun removeNear(lat: Double, lon: Double, r: Double): Int {
        val n = list.size; list.removeAll { Geo.dist(lat, lon, it.lat, it.lon) < r }; save(); return n - list.size
    }
    private fun save() {
        val a = JSONArray()
        for (s in list) a.put(JSONObject().apply {
            put("id", s.id); put("lat", s.lat); put("lon", s.lon); s.heading?.let { put("h", it) }; put("k", s.kind); put("v", s.value)
        })
        try { f.writeText(a.toString()) } catch (_: Exception) {}
    }
    fun near(lat: Double, lon: Double, r: Double) = list.filter { Geo.dist(lat, lon, it.lat, it.lon) < r }
}

/** Tải và lưu đệm dữ liệu đường (OpenStreetMap) + biển báo (Mapillary) theo ô lưới ~550 m */
class MapData(private val ctx: Context, private val token: () -> String) {
    companion object {
        const val CELL = 0.005; const val PAD = 0.0009
        val EP = listOf(
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
            "https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter"
        )
        const val HW = "^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|service|road|track|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link)$"
        val KEEP = listOf("highway", "name", "ref", "maxspeed", "maxspeed:forward", "maxspeed:backward", "maxspeed:hgv", "maxspeed:bus",
            "maxspeed:motorcycle", "oneway", "lanes", "dual_carriageway", "motorroad", "junction")
    }
    private val dir = File(ctx.filesDir, "cells").apply { mkdirs() }
    private val mem = ConcurrentHashMap<String, Cell>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val pool = Executors.newFixedThreadPool(2)
    @Volatile var lastFail = 0L

    fun cellOf(lat: Double, lon: Double) = Pair(floor(lat / CELL).toInt(), floor(lon / CELL).toInt())
    fun key(c: Pair<Int, Int>) = "${c.first}_${c.second}"
    fun get(c: Pair<Int, Int>): Cell? = mem[key(c)]
    fun inject(c: Pair<Int, Int>, cell: Cell) { mem[key(c)] = cell }
    fun cacheCount(): Int = dir.listFiles()?.size ?: 0
    fun clear() { mem.clear(); dir.listFiles()?.forEach { it.delete() } }

    /** Bảo đảm ô đã được nạp; nếu chưa thì nạp nền (từ file hoặc mạng). onReady gọi khi xong. */
    fun ensure(c: Pair<Int, Int>, onReady: () -> Unit) {
        val k = key(c)
        if (mem.containsKey(k) || !pending.add(k)) return
        pool.execute {
            try {
                val f = File(dir, "$k.json")
                var raw: String? = null
                if (f.exists() && System.currentTimeMillis() - f.lastModified() < 45L * 86400000) raw = f.readText()
                if (raw == null) {
                    raw = download(c)
                    if (raw != null) f.writeText(raw)
                }
                if (raw != null) { mem[k] = parse(JSONObject(raw)); onReady() } else lastFail = System.currentTimeMillis()
            } catch (_: Exception) { lastFail = System.currentTimeMillis() }
            finally { pending.remove(k) }
        }
    }

    private fun box(c: Pair<Int, Int>): DoubleArray {
        val s = c.first * CELL; val w = c.second * CELL
        return doubleArrayOf(s - PAD, w - PAD, s + CELL + PAD, w + CELL + PAD)
    }

    private fun http(url: String, body: String?, auth: String? = null): String? {
        var con: HttpURLConnection? = null
        return try {
            con = URL(url).openConnection() as HttpURLConnection
            con.connectTimeout = 15000; con.readTimeout = 30000
            con.setRequestProperty("User-Agent", "CanhBaoTocDo/2.0 (Android)")
            if (auth != null) con.setRequestProperty("Authorization", auth)
            if (body != null) {
                con.requestMethod = "POST"; con.doOutput = true
                con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                con.outputStream.use { it.write(body.toByteArray()) }
            }
            if (con.responseCode != 200) null else con.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) { null } finally { con?.disconnect() }
    }

    /** Tải một ô: trả về JSON gọn {roads, land, bld, ward, signs} */
    private fun download(c: Pair<Int, Int>): String? {
        val b = box(c)
        val bb = "(%.5f,%.5f,%.5f,%.5f)".format(java.util.Locale.US, b[0], b[1], b[2], b[3])
        val cl = "%.5f".format(java.util.Locale.US, (c.first + .5) * CELL)
        val cn = "%.5f".format(java.util.Locale.US, (c.second + .5) * CELL)
        val q = "[out:json][timeout:25];\n" +
            "way[\"highway\"~\"$HW\"]$bb;out tags geom;\n" +
            "way[\"building\"]$bb;out count;\n" +
            "way[\"landuse\"~\"^(residential|commercial|retail)$\"]$bb;out geom;\n" +
            "is_in($cl,$cn)->.a;area.a[\"boundary\"=\"administrative\"][\"name\"~\"^(Phường|Thị trấn|Quận)\"];out tags;"
        var osm: JSONObject? = null
        for (ep in EP) {
            val r = http(ep, "data=" + URLEncoder.encode(q, "UTF-8")) ?: continue
            try { osm = JSONObject(r); break } catch (_: Exception) {}
        }
        if (osm == null) return null
        val out = JSONObject(); val roads = JSONArray(); val land = JSONArray(); var bld = 0; var ward = ""
        val els = osm.optJSONArray("elements") ?: JSONArray()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            val type = e.optString("type"); val tags = e.optJSONObject("tags")
            when {
                type == "count" -> bld = tags?.optString("ways")?.toIntOrNull() ?: tags?.optString("total")?.toIntOrNull() ?: 0
                type == "area" -> if (ward.isEmpty()) ward = tags?.optString("name") ?: ""
                type == "way" && e.has("geometry") && tags != null -> {
                    val geo = e.getJSONArray("geometry"); val g = JSONArray()
                    for (j in 0 until geo.length()) { val p = geo.getJSONObject(j); g.put(JSONArray().put(p.getDouble("lat")).put(p.getDouble("lon"))) }
                    if (tags.has("highway")) {
                        val t = JSONObject(); for (k in KEEP) if (tags.has(k)) t.put(k, tags.getString(k))
                        roads.put(JSONObject().put("id", e.optLong("id")).put("t", t).put("g", g))
                    } else if (tags.has("landuse")) land.put(g)
                }
            }
        }
        out.put("roads", roads).put("land", land).put("bld", bld).put("ward", ward)
        out.put("signs", mapillary(b))
        return out.toString()
    }

    /** Biển báo tốc độ & khu dân cư nhận diện từ ảnh đường phố Mapillary (cần mã truy cập miễn phí) */
    private fun mapillary(b: DoubleArray): JSONArray {
        val arr = JSONArray(); val tk = token().trim(); if (tk.isEmpty()) return arr
        val url = "https://graph.mapillary.com/map_features?fields=id,object_value,geometry,aligned_direction&limit=2000" +
            "&object_values=" + URLEncoder.encode("regulatory--maximum-speed-limit-*,*built-up-area*,regulatory--end-of-maximum-speed-limit-*,information--living-zone*,information--end-of-living-zone*", "UTF-8") +
            "&bbox=%.5f,%.5f,%.5f,%.5f".format(java.util.Locale.US, b[1], b[0], b[3], b[2])
        val r = http(url, null, "OAuth $tk") ?: return arr
        try {
            val data = JSONObject(r).optJSONArray("data") ?: return arr
            for (i in 0 until data.length()) {
                val o = data.getJSONObject(i); val v = o.optString("object_value")
                val co = o.getJSONObject("geometry").getJSONArray("coordinates")
                var kind = ""; var value = 0
                when {
                    v.startsWith("regulatory--maximum-speed-limit-") -> {
                        value = Regex("limit-(\\d+)").find(v)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        if (value in 5..130) kind = "max"
                    }
                    v.startsWith("regulatory--end-of-maximum-speed-limit") -> kind = "end"
                    v.contains("end-of-built-up-area") || v.contains("end-of-living-zone") -> kind = "kdc_out"
                    v.contains("built-up-area") || v.contains("living-zone") -> kind = "kdc_in"
                }
                if (kind.isEmpty()) continue
                val s = JSONObject().put("id", "m" + o.optString("id")).put("lat", co.getDouble(1)).put("lon", co.getDouble(0)).put("k", kind).put("v", value)
                // aligned_direction = hướng mặt biển nhìn về; xe gặp biển đi theo hướng ngược lại
                if (o.has("aligned_direction")) s.put("h", (o.getDouble("aligned_direction") + 180) % 360)
                arr.put(s)
            }
        } catch (_: Exception) {}
        return arr
    }

    private fun parse(o: JSONObject): Cell {
        fun geom(a: JSONArray) = (0 until a.length()).map { val p = a.getJSONArray(it); doubleArrayOf(p.getDouble(0), p.getDouble(1)) }
        val roads = mutableListOf<Road>()
        val ra = o.optJSONArray("roads") ?: JSONArray()
        for (i in 0 until ra.length()) {
            val r = ra.getJSONObject(i); val t = r.getJSONObject("t"); val m = HashMap<String, String>()
            t.keys().forEach { m[it] = t.getString(it) }
            roads.add(Road(r.optLong("id"), m, geom(r.getJSONArray("g"))))
        }
        val la = o.optJSONArray("land") ?: JSONArray()
        val land = (0 until la.length()).map { geom(la.getJSONArray(it)) }
        val sa = o.optJSONArray("signs") ?: JSONArray()
        val signs = (0 until sa.length()).map {
            val s = sa.getJSONObject(it)
            Sign(s.getString("id"), s.getDouble("lat"), s.getDouble("lon"), if (s.has("h")) s.getDouble("h") else null, s.getString("k"), s.optInt("v"), "mapillary")
        }
        return Cell(roads, land, o.optInt("bld"), o.optString("ward"), signs)
    }
}

/**
 * Bộ tính giới hạn tốc độ. Thứ tự ưu tiên:
 * 1) Biển báo đã đi qua trên cùng tuyến đường (bạn tự lưu, hoặc Mapillary)
 * 2) Biển tốc độ ghi trên bản đồ OSM
 * 3) Luật (TT 38/2024) theo loại đường + trong/ngoài khu đông dân cư
 *    (khu đông dân cư: theo biển "Bắt đầu/Hết KĐDC" đã đi qua; nếu chưa gặp biển thì đoán theo bản đồ)
 */
class Engine(val map: MapData, val user: UserSigns) {
    private val MAJOR = setOf("motorway", "trunk", "primary", "secondary", "tertiary")
    var signLimit: Int? = null; var signRoad: String? = null; var signSrc = ""
    var zoneUrban: Boolean? = null; var zoneSrc = ""; private var zoneAt = 0L
    private val fired = HashMap<String, Long>()
    var lastRoadKey: String? = null

    class Hit(val r: Road, val d: Double, val fwd: Boolean)

    fun nearest(lat: Double, lon: Double, heading: Double?, roads: List<Road>, acc: Float): Hit? {
        val maxD = max(25.0, min(60.0, acc + 15.0))
        var best: Hit? = null; var bestSc = Double.MAX_VALUE
        for (r in roads) {
            val t = r.tags
            val ow = t["oneway"] in setOf("yes", "1", "-1") || t["junction"] == "roundabout" || r.hw.startsWith("motorway")
            for (i in 1 until r.g.size) {
                val d = Geo.segDist(lat, lon, r.g[i - 1], r.g[i]); if (d > maxD) continue
                var br = Geo.bearing(r.g[i - 1][0], r.g[i - 1][1], r.g[i][0], r.g[i][1])
                if (t["oneway"] == "-1") br = (br + 180) % 360
                var pen = 0.0; var fwd = true
                if (heading != null) {
                    val df = Geo.angDiff(heading, br); fwd = df <= 90
                    pen = if (ow) (if (df > 100) 60.0 else df * 0.25) else min(df, 180 - df) * 0.25
                }
                val sc = d + pen
                if (sc < bestSc) { bestSc = sc; best = Hit(r, d, fwd) }
            }
        }
        return best
    }

    private fun parseMax(v: String?): Pair<Int?, Boolean?>? {
        if (v.isNullOrBlank()) return null
        if (v.contains("VN:urban", true)) return Pair(null, true)
        if (v.contains("VN:rural", true)) return Pair(null, false)
        val m = Regex("(\\d+)\\s*(mph)?").find(v) ?: return null
        val n = m.groupValues[1].toInt()
        return Pair(if (m.groupValues[2].isNotEmpty()) (n * 1.609).roundToInt() else n, null)
    }

    /** Xét các biển ở gần: biển nằm trong 30 m, cùng hướng đi → kích hoạt. Trả về biển vừa kích hoạt (để đọc thông báo). */
    fun passSigns(lat: Double, lon: Double, heading: Double?, cell: Cell?, roadKey: String?): Sign? {
        val now = System.currentTimeMillis()
        val cands = user.near(lat, lon, 30.0) + (cell?.signs?.filter { Geo.dist(lat, lon, it.lat, it.lon) < 30 } ?: emptyList())
        var hit: Sign? = null
        for (s in cands) {
            if (now - (fired[s.id] ?: 0L) < 120000) continue
            if (s.heading != null) { if (heading == null || Geo.angDiff(heading, s.heading) > 50) continue }
            fired[s.id] = now
            when (s.kind) {
                "max" -> { signLimit = s.value; signRoad = roadKey; signSrc = if (s.src == "user") "biển bạn đã lưu" else "biển báo (Mapillary)" }
                "end" -> { signLimit = null; signRoad = null }
                "kdc_in" -> { zoneUrban = true; zoneSrc = "biển vào KĐDC"; zoneAt = now }
                "kdc_out" -> { zoneUrban = false; zoneSrc = "biển hết KĐDC"; zoneAt = now; if (signLimit != null && signLimit!! <= 60) { signLimit = null; signRoad = null } }
            }
            hit = s
        }
        return hit
    }

    fun userSet(kind: String, value: Int, lat: Double, lon: Double, heading: Double?, roadKey: String?) {
        val s = Sign("u" + System.currentTimeMillis(), lat, lon, heading, kind, value, "user")
        user.add(s); fired[s.id] = System.currentTimeMillis()
        when (kind) {
            "max" -> { signLimit = value; signRoad = roadKey; signSrc = "biển bạn đã lưu" }
            "end" -> { signLimit = null; signRoad = null }
            "kdc_in" -> { zoneUrban = true; zoneSrc = "biển vào KĐDC"; zoneAt = System.currentTimeMillis() }
            "kdc_out" -> { zoneUrban = false; zoneSrc = "biển hết KĐDC"; zoneAt = System.currentTimeMillis() }
        }
    }

    fun reset() { signLimit = null; signRoad = null; zoneUrban = null; fired.clear(); lastRoadKey = null }

    fun compute(lat: Double, lon: Double, heading: Double?, acc: Float, vehIdx: Int, urbanMode: String): Result? {
        val cell = map.get(map.cellOf(lat, lon)) ?: return null
        val hit = nearest(lat, lon, heading, cell.roads, acc) ?: return null
        val t = hit.r.tags; val veh = Law.VEH.getOrElse(vehIdx) { Law.VEH[1] }
        val hw = hit.r.hw.replace("_link", ""); val isLink = hit.r.hw.endsWith("_link")
        val oneway = t["oneway"] in setOf("yes", "1", "-1") || t["junction"] == "roundabout"
        val lanes = t["lanes"]?.toIntOrNull()
        val cao = hw == "motorway" || (hw == "trunk" && t["motorroad"] == "yes")
        val dual = when {
            t["dual_carriageway"] == "yes" -> true
            oneway -> if (lanes != null) lanes >= 2 else (hw in MAJOR && !isLink && t["junction"] != "roundabout")
            else -> false
        }
        val roadKey = hit.r.key
        // Biển tốc độ chỉ có hiệu lực trên tuyến đường đã gặp biển
        if (roadKey != lastRoadKey) { if (signRoad != null && signRoad != roadKey) { signLimit = null; signRoad = null }; lastRoadKey = roadKey }
        // Vùng KĐDC lấy từ biển hết hiệu lực sau 40 phút không gặp biển mới (tránh nhớ sai khi đổi tuyến xa)
        if (zoneUrban != null && System.currentTimeMillis() - zoneAt > 40 * 60000L) zoneUrban = null

        val dirTag = if (hit.fwd) t["maxspeed:forward"] else t["maxspeed:backward"]
        val tagRaw = dirTag ?: (if (veh.id in setOf("big", "bus", "tow")) t["maxspeed:hgv"] ?: (if (veh.id == "bus") t["maxspeed:bus"] else null) else null)
            ?: (if (veh.id == "mc") t["maxspeed:motorcycle"] else null) ?: t["maxspeed"]
        val sign = parseMax(tagRaw)

        val urban: Boolean; val why: String
        when {
            urbanMode == "in" -> { urban = true; why = "chỉnh tay" }
            urbanMode == "out" -> { urban = false; why = "chỉnh tay" }
            zoneUrban != null -> { urban = zoneUrban!!; why = zoneSrc }
            sign != null && sign.second != null -> { urban = sign.second!!; why = "bản đồ" }
            cell.ward.isNotEmpty() -> { urban = true; why = "đoán: ${cell.ward}" }
            cell.land.any { Geo.inPoly(lat, lon, it) } -> { urban = true; why = "đoán: khu dân cư trên bản đồ" }
            cell.bld >= 150 -> { urban = true; why = "đoán: nhà cửa dày" }
            (hw == "residential" || hw == "living_street") && cell.bld >= 40 -> { urban = true; why = "đoán: đường khu dân cư" }
            else -> { urban = false; why = "đoán: ít nhà cửa" }
        }
        val law = veh.t[(if (urban) 0 else 2) + (if (dual) 0 else 1)]
        var lim: Int; val src: String
        when {
            signLimit != null -> { lim = if (cao) min(signLimit!!, 120) else min(signLimit!!, veh.t[2]); src = signSrc }
            cao && sign != null && sign.first != null -> { lim = min(sign.first!!, 120); src = "biển cao tốc (bản đồ)" }
            cao -> { lim = 90; src = "cao tốc chưa có biển, tạm tính" }
            sign != null && sign.first != null -> { lim = min(sign.first!!, veh.t[2]); src = "biển báo (bản đồ)" }
            else -> { lim = law; src = "theo luật" }
        }
        if (veh.id == "moped") lim = min(lim, 40)
        val ref = t["ref"]?.split(";")?.first()?.let {
            it.replace(Regex("^QL\\.?\\s*", RegexOption.IGNORE_CASE), "Quốc lộ ")
                .replace(Regex("^ĐT\\.?\\s*", RegexOption.IGNORE_CASE), "Tỉnh lộ ")
                .replace(Regex("^CT\\.?\\s*", RegexOption.IGNORE_CASE), "Cao tốc ")
        } ?: ""
        val name = listOfNotNull(t["name"], t["ref"]?.replace(";", ", ")).joinToString(" · ")
        val kind = when {
            cao -> "Đường cao tốc"
            dual -> if (oneway && t["dual_carriageway"] == null && (lanes ?: 0) >= 2) "Đường 1 chiều ≥2 làn" else "Đường đôi (có dải phân cách)"
            oneway -> "Đường 1 chiều 1 làn"
            else -> "Đường hai chiều"
        }
        return Result(lim, src, name, t["name"] ?: ref, kind, urban, why, cao, cao && (veh.id == "mc" || veh.id == "moped"))
    }
}
