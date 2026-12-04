package com.dubber.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.view.View
import android.widget.*
import java.io.File
import java.util.zip.*

val FILES = linkedMapOf("Original SRT" to "original.srt", "Arabic SRT" to "arabic.srt", "Original TXT" to "original.txt", "Arabic TXT" to "arabic.txt", "Dubbed video" to "dubbed.mp4")

class MainActivity : Activity() {
    var video: Uri? = null
    val cbs = LinkedHashMap<String, CheckBox>()
    lateinit var tvF: TextView; lateinit var bar: ProgressBar; lateinit var tvLog: TextView
    lateinit var go: Button; lateinit var ex: Button; lateinit var spk: Spinner; lateinit var sw: Switch; lateinit var sk: SeekBar
    val h = Handler(Looper.getMainLooper())
    val tick = object : Runnable { override fun run() {
        bar.progress = DubService.prog; tvLog.text = DubService.log.toString()
        go.isEnabled = !DubService.running; ex.isEnabled = !DubService.running && DubService.out != null
        h.postDelayed(this, 500) } }

    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    fun bgd(fill: Int, stroke: Int, r: Int) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
    fun btn(t: String, white: Boolean, f: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 15f; setTextColor(if (white) Color.BLACK else Color.WHITE)
        background = bgd(if (white) Color.WHITE else 0xFF111111.toInt(), Color.WHITE, 14); setOnClickListener { f() } }
    fun lp() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
    fun lbl(t: String, col: Int = 0xFFAAAAAA.toInt()) = TextView(this).apply { text = t; setTextColor(col) }
    fun card(p: LinearLayout) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)); background = bgd(0xFF0D0D0D.toInt(), 0xFF2A2A2A.toInt(), 18); p.addView(this, lp()) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(36), dp(20), dp(24)) }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) })
        root.addView(lbl("Dubber", Color.WHITE).apply { textSize = 32f; setTypeface(null, Typeface.BOLD) })
        root.addView(lbl("English → Arabic dubbing, on your phone"))
        var c = card(root)
        tvF = lbl("No video selected"); c.addView(tvF)
        c.addView(btn("Choose video", true) { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 1) }, lp())
        c = card(root)
        c.addView(lbl("Speakers"))
        spk = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Auto", "1", "2", "3", "4", "5", "6")) }; c.addView(spk)
        c.addView(lbl("Original audio under dub"))
        sk = SeekBar(this).apply { max = 40; progress = 10 }; c.addView(sk)
        sw = Switch(this).apply { text = "Run in background"; setTextColor(Color.WHITE) }; c.addView(sw, lp())
        c = card(root)
        c.addView(lbl("Outputs to export", Color.WHITE))
        for (k in FILES.keys) { val cb = CheckBox(this).apply { text = k; isChecked = true; setTextColor(Color.WHITE) }; cbs[k] = cb; c.addView(cb) }
        go = btn("Start dubbing", true) { start() }; root.addView(go, lp())
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }; root.addView(bar, lp())
        c = card(root)
        tvLog = lbl("", 0xFFBBBBBB.toInt()).apply { textSize = 12f; typeface = Typeface.MONOSPACE }; c.addView(tvLog)
        ex = btn("Export selected as ZIP", false) {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, "dubbing_output.zip"), 2) }
        root.addView(ex, lp())
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }

    override fun onActivityResult(rq: Int, rs: Int, d: Intent?) {
        val u = d?.data ?: return
        if (rs != RESULT_OK) return
        if (rq == 1) { video = u; tvF.text = u.lastPathSegment; tvF.setTextColor(Color.WHITE) }
        if (rq == 2) ZipOutputStream(contentResolver.openOutputStream(u)).use { z ->
            for ((k, cb) in cbs) { val f = File(DubService.out ?: return, FILES[k]!!); if (cb.isChecked && f.exists()) { z.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() } }
            Toast.makeText(this, "ZIP saved", Toast.LENGTH_SHORT).show() }
    }

    fun start() {
        val v = video ?: return Toast.makeText(this, "Choose a video first", Toast.LENGTH_SHORT).show()
        fun run(bg: Boolean) {
            val i = Intent(this, DubService::class.java).setData(v).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("bg", bg).putExtra("spk", spk.selectedItemPosition).putExtra("video", cbs["Dubbed video"]!!.isChecked).putExtra("level", sk.progress / 100f)
            if (bg) startForegroundService(i) else startService(i)
        }
        if (sw.isChecked) AlertDialog.Builder(this).setTitle("Background mode")
            .setMessage("Allow Dubber to keep working in the background (with a progress notification) while you use other apps? You'll be notified when it finishes.")
            .setPositiveButton("Allow") { _, _ -> if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1); run(true) }
            .setNegativeButton("Not now") { _, _ -> run(false) }.show()
        else run(false)
    }
}

class DubService : Service() {
    companion object { @Volatile var running = false; @Volatile var prog = 0; val log = StringBuffer(); @Volatile var out: File? = null }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null || running) return START_NOT_STICKY
        running = true; prog = 0; out = null; log.setLength(0)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("d", "Dubbing", NotificationManager.IMPORTANCE_LOW))
        fun nf(t: String, p: Int, on: Boolean) = Notification.Builder(this, "d").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(t).setOngoing(on)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .apply { if (on) setProgress(100, p, false) }.build()
        val bg = i.getBooleanExtra("bg", false)
        if (bg) { if (Build.VERSION.SDK_INT >= 29) startForeground(1, nf("Dubbing...", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, nf("Dubbing...", 0, true)) }
        Thread {
            try {
                out = Pipeline(this, i.data!!, i.getIntExtra("spk", 0), i.getBooleanExtra("video", true), i.getFloatExtra("level", .1f),
                    { log.append(it).append('\n') }, { prog = it; if (bg) nm.notify(1, nf("Dubbing... $it%", it, true)) }).run()
                log.append("Done.\n"); if (bg) nm.notify(2, nf("Dubbing finished", 100, false))
            } catch (e: Throwable) { log.append("ERROR: $e\n"); if (bg) nm.notify(2, nf("Dubbing failed", 0, false)) }
            finally { running = false; if (bg) stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }.start()
        return START_NOT_STICKY
    }
}
