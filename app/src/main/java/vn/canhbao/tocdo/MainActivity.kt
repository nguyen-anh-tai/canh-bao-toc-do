package vn.canhbao.tocdo

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.*
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val BG = Color.parseColor("#14161B"); private val CARD = Color.parseColor("#1E2128")
    private val DIM = Color.parseColor("#9AA0AB"); private val RED = Color.parseColor("#E10600")
    private val OK = Color.parseColor("#27C26C"); private val AMB = Color.parseColor("#F5A623")
    private lateinit var root: LinearLayout
    private lateinit var tvSpd: TextView; private lateinit var tvSign: TextView; private lateinit var tvSrc: TextView
    private lateinit var tvRoad: TextView; private lateinit var tvInfo: TextView; private lateinit var tvStatus: TextView
    private lateinit var tvGps: TextView; private lateinit var btnGo: Button; private lateinit var tvStats: TextView
    private lateinit var tvCache: TextView; private lateinit var tvLaw: TextView; private lateinit var tvNote: TextView
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { render(); h.postDelayed(this, 1000) } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun text(s: String, size: Float = 16f, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        this.text = s; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply { setColor(CARD); cornerRadius = dp(16).toFloat() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) }
    }
    private fun btn(s: String, bg: Int = Color.parseColor("#2A2E37"), fg: Int = Color.WHITE, onClick: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 16f; setTextColor(fg)
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(12).toFloat() }
        minHeight = dp(48); setOnClickListener { onClick() }
    }
    private fun row(vararg v: View, weight: Boolean = true): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        for (x in v) addView(x, if (weight) LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) } else LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }
    private fun spinner(items: List<String>, sel: Int, onSel: (Int) -> Unit) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(sel.coerceIn(0, items.size - 1))
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = onSel(pos)
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }
    private fun check(label: String, key: String) = CheckBox(this).apply {
        text = label; textSize = 16f; setTextColor(Color.WHITE); isChecked = Core.flag(key)
        setOnCheckedChangeListener { _, c -> Core.prefs.edit().putBoolean(key, c).apply() }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Core.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        val sv = ScrollView(this).apply { setBackgroundColor(BG) }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(24)) }
        sv.addView(root)
        setContentView(sv)

        tvGps = text("GPS tắt", 13f, DIM)
        root.addView(row(text("Cảnh báo tốc độ", 19f, bold = true), tvGps, weight = true))

        // Tốc độ + biển
        tvSpd = text("0", 96f, bold = true).apply { gravity = Gravity.CENTER; includeFontPadding = false }
        tvSign = text("--", 44f, Color.parseColor("#111111"), true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(13), RED) }
        }
        val dash = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val sp = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(tvSpd); addView(text("km/h", 15f, DIM).apply { gravity = Gravity.CENTER }) }
        dash.addView(sp, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        dash.addView(tvSign, LinearLayout.LayoutParams(dp(130), dp(130)))
        root.addView(dash)
        tvSrc = text("", 13f, DIM).apply { gravity = Gravity.END }
        root.addView(tvSrc)

        val rc = card(); tvRoad = text("Chưa xác định đường", 17f, bold = true); tvInfo = text("Bấm Bắt đầu để dò đường", 13f, DIM)
        rc.addView(tvRoad); rc.addView(tvInfo); root.addView(rc)
        tvStatus = text("", 18f, OK, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(6)) }
        root.addView(tvStatus)
        tvNote = text("", 14f, AMB); root.addView(tvNote)

        btnGo = btn("Bắt đầu", OK, Color.parseColor("#06240F")) { toggle() }.apply { textSize = 20f; minHeight = dp(62) }
        root.addView(btnGo, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        tvStats = text("", 14f, DIM).apply { setPadding(0, dp(8), 0, 0) }
        root.addView(tvStats)

        // Lưu biển báo khi đi qua
        val sc = card()
        sc.addView(text("Gặp biển báo? Bấm ngay khi vừa qua biển để máy nhớ cho lần sau", 15f, DIM))
        val lims = listOf(30, 40, 50, 60, 70, 80, 90, 100)
        for (chunk in lims.chunked(4)) sc.addView(row(*chunk.map { v -> btn("$v") { saveSign("max", v) } }.toTypedArray()))
        sc.addView(row(btn("Vào KĐDC") { saveSign("kdc_in", 0) }, btn("Hết KĐDC") { saveSign("kdc_out", 0) }))
        sc.addView(row(btn("Hết hạn chế tốc độ") { saveSign("end", 0) }, btn("Xoá biển lưu sai ở đây") { saveSign("del", 0) }))
        sc.addView(text("Biển lưu có hướng đi: chỉ áp dụng khi bạn đi đúng chiều đó. Đã lưu: ${Core.user.list.size} biển.", 12f, DIM).apply { setPadding(0, dp(6), 0, 0); id = View.generateViewId(); tag = "ucount" })
        root.addView(sc)

        // Loại xe
        val vc = card()
        vc.addView(text("Loại xe của bạn", 15f, DIM))
        tvLaw = text("", 14f)
        vc.addView(spinner(Law.VEH.map { it.name }, Core.veh()) { Core.prefs.edit().putInt("veh", it).apply(); drawLaw() })
        vc.addView(tvLaw); drawLaw()
        vc.addView(text("Theo Thông tư 38/2024/TT-BGTVT. Cao tốc: theo biển, tối đa 120 km/h.", 12f, DIM))
        root.addView(vc)

        // Cách lấy giới hạn
        val mc = card()
        mc.addView(text("Cách lấy giới hạn tốc độ", 15f, DIM))
        mc.addView(spinner(listOf("Tự động theo đường", "Chỉnh tay (mức cố định)"), if (Core.manual()) 1 else 0) { Core.prefs.edit().putBoolean("manual", it == 1).apply() })
        val manualVals = listOf(30, 40, 50, 60, 70, 80, 90, 100, 120)
        mc.addView(row(text("Mức chỉnh tay / dự phòng"), spinner(manualVals.map { "$it km/h" }, manualVals.indexOf(Core.manualLim()).coerceAtLeast(0)) {
            Core.prefs.edit().putInt("manualLim", manualVals[it]).apply() }))
        val urbs = listOf("auto", "in", "out")
        mc.addView(row(text("Khu đông dân cư"), spinner(listOf("Theo biển / tự đoán", "Luôn tính trong", "Luôn tính ngoài"), urbs.indexOf(Core.urb()).coerceAtLeast(0)) {
            Core.prefs.edit().putString("urb", urbs[it]).apply() }))
        root.addView(mc)

        // Cảnh báo
        val ac = card()
        ac.addView(text("Cài đặt cảnh báo", 15f, DIM))
        val tols = listOf(0, 2, 3, 5)
        ac.addView(row(text("Cho phép vượt thêm"), spinner(tols.map { "$it km/h" }, tols.indexOf(Core.tol()).coerceAtLeast(0)) { Core.prefs.edit().putInt("tol", tols[it]).apply() }))
        val reps = listOf(5, 8, 15, 30)
        ac.addView(row(text("Nhắc lại sau"), spinner(reps.map { "$it giây" }, reps.indexOf(Core.rep()).coerceAtLeast(0)) { Core.prefs.edit().putInt("rep", reps[it]).apply() }))
        ac.addView(check("Đọc cảnh báo bằng giọng nói", "voice"))
        ac.addView(check("Kèm tiếng bíp", "beep"))
        ac.addView(check("Đọc giới hạn mới khi sang đoạn khác", "chg"))
        ac.addView(check("Báo khi về tốc độ an toàn", "back"))
        root.addView(ac)

        // Chạy nền & dữ liệu
        val bc = card()
        bc.addView(text("Chạy nền khi tắt màn hình", 15f, DIM))
        bc.addView(text("Ứng dụng chạy nền với thông báo cố định. Để điện thoại không tự tắt ứng dụng, bấm nút dưới và chọn Cho phép / Không hạn chế.", 13f))
        bc.addView(row(btn("Bỏ tối ưu pin cho ứng dụng") { askBattery() }))
        bc.addView(text("\nBiển báo từ ảnh đường phố Mapillary (tuỳ chọn, miễn phí)", 15f, DIM))
        bc.addView(text("Dán mã truy cập (Client Token) lấy tại mapillary.com/dashboard/developers. Có mã, ứng dụng dùng thêm các biển tốc độ và biển khu dân cư đã được nhận diện từ ảnh.", 13f))
        val et = EditText(this).apply {
            setText(Core.prefs.getString("mly", "")); hint = "MLY|..."; setTextColor(Color.WHITE); setHintTextColor(DIM)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; textSize = 15f
        }
        bc.addView(et)
        bc.addView(row(btn("Lưu mã") { Core.prefs.edit().putString("mly", et.text.toString().trim()).apply(); Core.map.clear(); toast("Đã lưu mã, bản đồ sẽ tải lại"); render() },
            btn("Xoá bộ nhớ bản đồ") { Core.map.clear(); toast("Đã xoá"); render() }))
        tvCache = text("", 12f, DIM); bc.addView(tvCache)
        root.addView(bc)

        val nc = card()
        nc.addView(text("Lưu ý", 15f, DIM))
        nc.addView(text("• Thứ tự ưu tiên: biển đã đi qua (bạn lưu hoặc Mapillary) → biển ghi trên bản đồ OpenStreetMap → luật theo loại đường và khu đông dân cư.\n" +
            "• Biển tốc độ chỉ có hiệu lực trên tuyến đường gặp biển; sang tuyến khác máy tự tính lại.\n" +
            "• Dữ liệu bản đồ miễn phí còn thiếu nhiều biển. Đi lần đầu nên bấm lưu biển, các lần sau máy báo đúng.\n" +
            "• Biển báo thực tế trên đường luôn được ưu tiên.", 13f))
        root.addView(nc)
        render()
    }

    private fun drawLaw() {
        val t = Law.VEH[Core.veh()].t
        tvLaw.text = "Trong khu đông dân cư: đường đôi ${t[0]} · hai chiều ${t[1]}\nNgoài khu đông dân cư: đường đôi ${t[2]} · hai chiều ${t[3]}"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun saveSign(kind: String, v: Int) {
        if (!Live.running) { toast("Bấm Bắt đầu trước"); return }
        SpeedService.sign(this, kind, v)
        h.postDelayed({ root.findViewWithTag<TextView>("ucount")?.text = "Biển lưu có hướng đi: chỉ áp dụng khi bạn đi đúng chiều đó. Đã lưu: ${Core.user.list.size} biển." }, 400)
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) { toast("Đã bỏ tối ưu pin"); return }
        try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    private fun toggle() {
        if (Live.running) { startService(Intent(this, SpeedService::class.java).setAction(SpeedService.ACT_STOP)); h.postDelayed({ render() }, 300); return }
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.ACCESS_FINE_LOCATION; need += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else go()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) go()
        else toast("Cần cho phép truy cập Vị trí để đo tốc độ")
    }

    private fun go() { SpeedService.start(this); h.postDelayed({ render() }, 500) }

    override fun onResume() { super.onResume(); Live.listener = { render() }; h.post(tick) }
    override fun onPause() { super.onPause(); Live.listener = null; h.removeCallbacks(tick) }

    private fun render() {
        val run = Live.running
        btnGo.text = if (run) "Dừng" else "Bắt đầu"
        btnGo.setTextColor(if (run) Color.WHITE else Color.parseColor("#06240F"))
        (btnGo.background as? GradientDrawable)?.setColor(if (run) Color.parseColor("#3A3F4A") else OK)
        tvSpd.text = if (run) Live.kmh.roundToInt().toString() else "0"
        tvSign.text = Live.lim?.toString() ?: (if (Core.manual()) Core.manualLim().toString() else "--")
        tvSrc.text = if (run) Live.src else ""
        tvGps.text = when { !run -> "GPS tắt"; !Live.hasFix -> "Đang tìm GPS…"; else -> "GPS ±${Live.acc.roundToInt()} m" }
        tvGps.setTextColor(if (run && Live.hasFix) (if (Live.acc <= 20) OK else AMB) else DIM)
        val r = Live.res
        if (run && r != null) {
            tvRoad.text = r.name.ifBlank { "Đường không tên" }
            tvInfo.text = "${r.kind} · ${if (r.urban) "Trong" else "Ngoài"} khu đông dân cư (${r.why})"
        } else if (run) { tvRoad.text = if (Core.manual()) "Chế độ chỉnh tay" else "Chưa xác định đường"; tvInfo.text = if (Live.hasFix) "Đang tải bản đồ hoặc không thấy đường gần" else "Đang chờ tín hiệu GPS" }
        val lim = Live.lim
        when {
            !run -> { tvStatus.text = "Đã dừng"; tvStatus.setTextColor(DIM) }
            Live.over -> { tvStatus.text = "VƯỢT TỐC ĐỘ! Giới hạn $lim km/h"; tvStatus.setTextColor(Color.WHITE) }
            lim != null && Live.kmh > lim - 5 -> { tvStatus.text = "Sắp chạm giới hạn"; tvStatus.setTextColor(AMB) }
            else -> { tvStatus.text = if (Live.kmh > 0) "Tốc độ an toàn" else "Đang đứng yên"; tvStatus.setTextColor(OK) }
        }
        (findViewById<View>(android.R.id.content) as View).rootView.setBackgroundColor(if (run && Live.over) Color.parseColor("#7A0000") else BG)
        (root.parent as? View)?.setBackgroundColor(if (run && Live.over) Color.parseColor("#7A0000") else BG)
        val s = if (Live.t0 > 0 && run) (System.currentTimeMillis() - Live.t0) / 1000 else 0
        tvStats.text = "Tối đa ${Live.maxK.roundToInt()} km/h  ·  ${"%.2f".format(Live.dist / 1000)} km  ·  ${s / 60}:${"%02d".format(s % 60)}  ·  Vượt ${Live.overCount} lần"
        tvNote.text = Live.note; tvNote.visibility = if (Live.note.isEmpty()) View.GONE else View.VISIBLE
        tvCache.text = "Bản đồ đã lưu: ${Core.map.cacheCount()} ô (~550 m mỗi ô) · Biển bạn lưu: ${Core.user.list.size}"
    }
}
