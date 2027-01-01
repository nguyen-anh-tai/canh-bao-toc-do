package vn.canhbao.tocdo

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.*
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.math.*

/** Dữ liệu dùng chung giữa dịch vụ nền và màn hình */
object Core {
    lateinit var prefs: SharedPreferences
    lateinit var map: MapData
    lateinit var user: UserSigns
    lateinit var engine: Engine
    fun init(ctx: Context) {
        if (::engine.isInitialized) return
        val a = ctx.applicationContext
        prefs = a.getSharedPreferences("settings", Context.MODE_PRIVATE)
        user = UserSigns(a)
        map = MapData(a) { prefs.getString("mly", "") ?: "" }
        engine = Engine(map, user)
    }
    fun veh() = prefs.getInt("veh", 1)
    fun tol() = prefs.getInt("tol", 3)
    fun rep() = prefs.getInt("rep", 8)
    fun manual() = prefs.getBoolean("manual", false)
    fun manualLim() = prefs.getInt("manualLim", 50)
    fun urb() = prefs.getString("urb", "auto") ?: "auto"
    fun flag(k: String, d: Boolean = true) = prefs.getBoolean(k, d)
}

object Live {
    @Volatile var running = false
    var kmh = 0.0; var maxK = 0.0; var dist = 0.0; var t0 = 0L
    var lim: Int? = null; var res: Result? = null; var src = ""
    var over = false; var overCount = 0; var acc = 0f; var hasFix = false
    var lat = 0.0; var lon = 0.0; var heading: Double? = null
    var note = ""
    var listener: (() -> Unit)? = null
}

class SpeedService : Service(), LocationListener, TextToSpeech.OnInitListener {
    companion object {
        const val CH = "speed"; const val NID = 7
        const val ACT_STOP = "stop"; const val ACT_SIGN = "sign"
        fun start(ctx: Context) {
            val i = Intent(ctx, SpeedService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun sign(ctx: Context, kind: String, value: Int) {
            ctx.startService(Intent(ctx, SpeedService::class.java).setAction(ACT_SIGN).putExtra("k", kind).putExtra("v", value))
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var lm: LocationManager
    private var tts: TextToSpeech? = null
    private var ttsOk = false
    private var tone: ToneGenerator? = null
    private var wake: PowerManager.WakeLock? = null
    private var last: Location? = null
    private var cand: Int? = null; private var candN = 0
    private var overHits = 0; private var lastAlert = 0L; private var lastAnn = 0L; private var lastNotif = 0L
    private var warnedMoto = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Core.init(this)
        lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Cảnh báo tốc độ", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        tts = TextToSpeech(this, this)
        try { tone = ToneGenerator(AudioManager.STREAM_MUSIC, 100) } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status == TextToSpeech.SUCCESS) {
            val r = t.setLanguage(Locale("vi", "VN"))
            ttsOk = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            if (!ttsOk) { t.setLanguage(Locale.getDefault()); ttsOk = true; Live.note = "Máy chưa có giọng đọc tiếng Việt" }
            t.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            t.setSpeechRate(1.05f)
            if (Live.running) say(if (Core.manual()) "Bắt đầu theo dõi. Giới hạn ${Core.manualLim()}." else "Bắt đầu cảnh báo tốc độ theo từng đoạn đường.", true)
        }
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_STOP -> { stopAll(); return START_NOT_STICKY }
            ACT_SIGN -> {
                val k = intent!!.getStringExtra("k") ?: return START_STICKY
                val v = intent!!.getIntExtra("v", 0)
                if (k == "del") {
                    val n = Core.user.removeNear(Live.lat, Live.lon, 60.0)
                    say(if (n > 0) "Đã xoá $n biển đã lưu gần đây" else "Không có biển đã lưu ở gần", true)
                } else if (Live.hasFix) {
                    Core.engine.userSet(k, v, Live.lat, Live.lon, Live.heading, Core.engine.lastRoadKey)
                    say(when (k) { "max" -> "Đã lưu biển giới hạn $v"; "kdc_in" -> "Đã lưu: vào khu đông dân cư"; "kdc_out" -> "Đã lưu: hết khu đông dân cư"; else -> "Đã lưu: hết hạn chế tốc độ" }, true)
                    cand = null; recalc(true)
                } else say("Chưa có tín hiệu GPS, chưa lưu được", true)
                if (!Live.running) return START_NOT_STICKY
                return START_STICKY
            }
        }
        if (!Live.running) begin()
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun begin() {
        val n = buildNotif("Đang tìm GPS…", "Cảnh báo tốc độ đang chạy nền")
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(NID, n)
        Live.running = true; Live.kmh = 0.0; Live.maxK = 0.0; Live.dist = 0.0; Live.overCount = 0; Live.over = false
        Live.lim = null; Live.res = null; Live.hasFix = false; Live.t0 = System.currentTimeMillis()
        Core.engine.reset(); last = null; warnedMoto = false
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tocdo:gps").apply { acquire(12 * 3600 * 1000L) }
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper()) }
        catch (e: Exception) { Live.note = "Không bật được GPS: ${e.message}" }
        if (ttsOk) say(if (Core.manual()) "Bắt đầu theo dõi. Giới hạn ${Core.manualLim()}." else "Bắt đầu cảnh báo tốc độ theo từng đoạn đường.", true)
        push()
    }

    private fun stopAll() {
        try { lm.removeUpdates(this) } catch (_: Exception) {}
        Live.running = false; Live.over = false
        try { wake?.release() } catch (_: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        push(); stopSelf()
    }

    override fun onDestroy() {
        try { lm.removeUpdates(this) } catch (_: Exception) {}
        Live.running = false
        tts?.shutdown(); tone?.release()
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) {}
        push()
        super.onDestroy()
    }

    override fun onLocationChanged(loc: Location) {
        val p = last
        var v: Double? = if (loc.hasSpeed()) loc.speed * 3.6 else null
        if (p != null) {
            val d = loc.distanceTo(p).toDouble(); val dt = (loc.time - p.time) / 1000.0
            if (dt > 0 && loc.accuracy < 40) {
                if (v == null) v = d / dt * 3.6
                if (d > loc.accuracy * 0.5 || (v ?: 0.0) > 3) Live.dist += d
            }
            if (d > 6 && loc.accuracy < 40) Live.heading = p.bearingTo(loc).toDouble().let { (it + 360) % 360 }
        }
        if (loc.hasBearing() && (v ?: 0.0) > 8) Live.heading = loc.bearing.toDouble()
        last = loc
        Live.lat = loc.latitude; Live.lon = loc.longitude; Live.acc = loc.accuracy; Live.hasFix = true
        if (v != null) { Live.kmh = if (Live.kmh > 0) Live.kmh * 0.4 + v * 0.6 else v; if (Live.kmh < 3 || v < 1) Live.kmh = 0.0 }
        if (loc.accuracy < 60) Live.maxK = max(Live.maxK, Live.kmh)
        recalc(false)
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) { Live.note = "GPS đang tắt — hãy bật Vị trí" ; push() }

    /** Tính giới hạn hiện tại rồi đánh giá có vượt hay không */
    private fun recalc(force: Boolean) {
        if (!Live.hasFix) return
        val e = Core.engine; val map = Core.map
        var res: Result? = null; val lim: Int; val src: String
        if (!Core.manual()) {
            val c = map.cellOf(Live.lat, Live.lon)
            if (map.get(c) == null && (force || System.currentTimeMillis() - map.lastFail > 15000)) map.ensure(c) { ui.post { recalc(false) } }
            prefetch()
            val hd = if (Live.kmh > 5) Live.heading else null
            res = e.compute(Live.lat, Live.lon, hd, Live.acc, Core.veh(), Core.urb())
            val passed = e.passSigns(Live.lat, Live.lon, hd, map.get(c), e.lastRoadKey)
            if (passed != null) {
                res = e.compute(Live.lat, Live.lon, hd, Live.acc, Core.veh(), Core.urb())
                cand = null; candN = 5 // biển vừa gặp: đổi giới hạn ngay
            }
        }
        if (res != null) { lim = res.lim; src = res.src }
        else if (!Core.manual()) {
            lim = if (Live.res != null && Live.lim != null) Live.lim!! else Core.manualLim()
            src = if (map.get(map.cellOf(Live.lat, Live.lon)) == null) "đang tải bản đồ / mất mạng — dùng mức chỉnh tay" else "không thấy đường gần — giữ mức trước"
        } else { lim = Core.manualLim(); src = "chỉnh tay" }

        val cur = Live.lim
        if (force || cur == null) accept(lim, res, src)
        else if (lim != cur) {
            if (candN >= 5) accept(lim, res, src)
            else if (cand == lim) { if (++candN >= 2) accept(lim, res, src) } else { cand = lim; candN = 1 }
        }
        else { cand = null; candN = 0; if (res != null) Live.res = res; Live.src = src }
        evaluate()
    }

    private fun accept(lim: Int, res: Result?, src: String) {
        val changed = Live.lim != null && lim != Live.lim
        Live.lim = lim; Live.res = res ?: Live.res; Live.src = src; cand = null; candN = 0
        if (changed && Core.flag("chg") && System.currentTimeMillis() - lastAnn > 4000) {
            lastAnn = System.currentTimeMillis(); beep(1)
            val nm = res?.spoken?.takeIf { it.isNotBlank() }?.let { "$it. " } ?: ""
            ui.postDelayed({ say("${nm}Giới hạn $lim") }, 250)
        }
        if (res?.noMoto == true && !warnedMoto) { warnedMoto = true; say("Chú ý. Đây là đường cao tốc, xe máy không được đi vào.") }
    }

    private var lastPre = ""
    private fun prefetch() {
        val h = Live.heading ?: return; if (Live.kmh < 20) return
        val d = 0.004
        val c = Core.map.cellOf(Live.lat + d * cos(Math.toRadians(h)), Live.lon + d * sin(Math.toRadians(h)))
        val k = Core.map.key(c)
        if (k != lastPre && Core.map.get(c) == null) { lastPre = k; Core.map.ensure(c) {} }
    }

    private fun evaluate() {
        val lim = Live.lim ?: return push()
        val overNow = Live.kmh > lim + Core.tol()
        overHits = if (overNow) overHits + 1 else 0
        val now = System.currentTimeMillis()
        if (overHits >= 2 && !Live.over) { Live.over = true; Live.overCount++; alert() }
        else if (Live.over && overNow && now - lastAlert >= Core.rep() * 1000L) alert()
        else if (Live.over && Live.kmh <= lim) { Live.over = false; if (Core.flag("back")) say("Đã về tốc độ an toàn") }
        push()
    }

    private fun alert() {
        lastAlert = System.currentTimeMillis()
        beep(2)
        try {
            val vib: Vibrator = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
                else getSystemService(VIBRATOR_SERVICE) as Vibrator
            vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 200, 100, 200), -1))
        } catch (_: Exception) {}
        val txt = "Vượt tốc độ. Bạn đang chạy ${Live.kmh.roundToInt()}, giới hạn ${Live.lim}."
        ui.postDelayed({ say(txt) }, if (Core.flag("beep")) 550L else 0L)
    }

    private fun beep(n: Int) {
        if (!Core.flag("beep")) return
        for (i in 0 until n) ui.postDelayed({ try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 180) } catch (_: Exception) {} }, i * 280L)
    }

    private fun say(s: String, force: Boolean = false) {
        if (!force && !Core.flag("voice")) return
        if (ttsOk) tts?.speak(s, TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime())
    }

    private fun push() {
        ui.post { Live.listener?.invoke() }
        val now = System.currentTimeMillis()
        if (!Live.running || now - lastNotif < 1000) return
        lastNotif = now
        val title = if (Live.hasFix) "${Live.kmh.roundToInt()} km/h · Giới hạn ${Live.lim ?: "--"}" + (if (Live.over) " · VƯỢT!" else "") else "Đang tìm GPS…"
        val text = listOfNotNull(Live.res?.name?.takeIf { it.isNotBlank() }, Live.src.takeIf { it.isNotBlank() }).joinToString(" · ")
        getSystemService(NotificationManager::class.java).notify(NID, buildNotif(title, text))
    }

    private fun buildNotif(title: String, text: String): Notification {
        val flagsI = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flagsI)
        fun act(code: Int, label: String, i: Intent) = Notification.Action.Builder(null, label, PendingIntent.getService(this, code, i, flagsI)).build()
        val si = { k: String -> Intent(this, SpeedService::class.java).setAction(ACT_SIGN).putExtra("k", k).putExtra("v", 0) }
        return Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .setCategory(Notification.CATEGORY_NAVIGATION)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(act(1, "Vào KĐDC", si("kdc_in")))
            .addAction(act(2, "Hết KĐDC", si("kdc_out")))
            .addAction(act(3, "Dừng", Intent(this, SpeedService::class.java).setAction(ACT_STOP)))
            .build()
    }
}
