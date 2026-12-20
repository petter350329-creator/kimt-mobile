package kr.re.kimt.mobile

// ================================================================
//  CtCameraActivity — CT 화면 녹화용 카메라 (2026-12-16)
//
//  · 서류 스캔처럼 '모니터 테두리'를 실시간으로 찾아 초록 테두리로 보여준다.
//    (찾는 규칙은 PC 의 mod_ctvideo.find_screen 과 같다: 곧은 선분을 직선으로 묶어 네 변이 모두
//     실제 직선 위에 놓인 사각형 중 가장 크고 선이 잘 이어진 것 — 12-17 바꿈)
//  · 녹화는 원본 그대로(소리 포함) 저장 → 각도 펴기는 PC 가 한다.
//  · 받은 파일 경로(EXTRA_PATH)에 녹화하고 RESULT_OK 로 돌아간다 → MainActivity 가 보내기 목록에 올림
// ================================================================

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class CtCameraActivity : ComponentActivity() {

    companion object {
        const val EXTRA_PATH = "path"
    }

    private lateinit var preview: PreviewView
    private lateinit var overlay: QuadView
    private lateinit var hint: TextView
    private lateinit var recBtn: Button
    private lateinit var analysisExec: ExecutorService
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var recStart = 0L
    private var cvOk = false
    private lateinit var out: File

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true) startCamera()
        else { Toast.makeText(this, "카메라 권한이 있어야 녹화할 수 있어요", Toast.LENGTH_LONG).show(); finish() }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        out = File(intent.getStringExtra(EXTRA_PATH) ?: run { finish(); return })
        cvOk = try { OpenCVLoader.initLocal() } catch (e: Throwable) { false }
        analysisExec = Executors.newSingleThreadExecutor()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        overlay = QuadView(this)
        hint = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#99000000")) }
            text = if (cvOk) "모니터 네 모서리가 다 보이게 비춰 주세요" else "테두리 표시를 못 켰어요 — 녹화는 돼요"
        }
        recBtn = Button(this).apply {
            text = "● 녹화 시작"
            isAllCaps = false
            textSize = 17f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(Color.parseColor("#E8251A")) }
            setPadding(dp(26), dp(12), dp(26), dp(12))
            setOnClickListener { toggleRecord() }
        }
        root.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(16) })
        root.addView(recBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(20) })
        setContentView(root)

        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (need.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera()
        else askPerms.launch(need)
    }

    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            val provider = fut.get()
            val ratio = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build()
            val pv = Preview.Builder().setResolutionSelector(ratio).build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
                .setAspectRatio(AspectRatio.RATIO_16_9)
                .build()
            val vc = VideoCapture.withOutput(recorder)
            val an = ImageAnalysis.Builder()
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(Size(640, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            an.setAnalyzer(analysisExec) { img -> analyze(img) }
            try {
                provider.unbindAll()
                try {
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc, an)
                } catch (e: Exception) {
                    // 세 가지를 같이 못 하는 폰 — 테두리 표시 없이 녹화만
                    provider.unbindAll()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc)
                    runOnUiThread { hint.text = "이 폰은 테두리 표시를 못 해요 — 녹화는 돼요" }
                }
                videoCapture = vc
            } catch (e: Exception) {
                Toast.makeText(this, "카메라를 열지 못했어요: ${e.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ── 실시간 테두리 찾기 ─────────────────────────────────────────
    private var lastSeen = 0L

    private fun analyze(img: ImageProxy) {
        try {
            if (!cvOk) return
            val rot = img.imageInfo.rotationDegrees
            val plane = img.planes[0]
            val w = img.width
            val h = img.height
            val buf = plane.buffer
            val rs = plane.rowStride
            val bytes = ByteArray(w * h)
            for (y in 0 until h) {
                buf.position(y * rs)
                buf.get(bytes, y * w, w)
            }
            val g = Mat(h, w, CvType.CV_8UC1)
            //  찾다가 오류가 나도 네이티브 메모리(Mat)는 꼭 풀기 — 초당 수십 장이라 새면 금방 쌓인다
            val q = try {
                g.put(0, 0, bytes)
                when (rot) {
                    90 -> Core.rotate(g, g, Core.ROTATE_90_CLOCKWISE)
                    180 -> Core.rotate(g, g, Core.ROTATE_180)
                    270 -> Core.rotate(g, g, Core.ROTATE_90_COUNTERCLOCKWISE)
                }
                ScreenFinder.find(g)
            } finally {
                g.release()
            }
            val fw = if (rot == 90 || rot == 270) h else w
            val fh = if (rot == 90 || rot == 270) w else h
            val now = SystemClock.elapsedRealtime()
            if (q != null) lastSeen = now
            runOnUiThread {
                if (q != null) overlay.setQuad(q, fw, fh)
                else if (now - lastSeen > 600) overlay.setQuad(null, fw, fh)
                if (recording == null) hint.text = if (q != null) "모니터를 찾았어요 — 녹화를 시작하세요" else "모니터 네 모서리가 다 보이게 비춰 주세요"
            }
        } catch (e: Throwable) {
            // 한 장 실패는 무시 (다음 장)
        } finally {
            img.close()
        }
    }

    // ── 녹화 ──────────────────────────────────────────────────────
    @SuppressLint("MissingPermission")
    private fun toggleRecord() {
        val vc = videoCapture ?: return
        val r = recording
        if (r != null) { r.stop(); recBtn.isEnabled = false; return }
        val opts = FileOutputOptions.Builder(out).build()
        var pending = vc.output.prepareRecording(this, opts)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> {
                    recStart = SystemClock.elapsedRealtime()
                    recBtn.text = "■ 녹화 끝"
                    recBtn.background = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(Color.parseColor("#333333")) }
                }
                is VideoRecordEvent.Status -> {
                    val s = (SystemClock.elapsedRealtime() - recStart) / 1000
                    hint.text = "● 녹화 중 %d:%02d".format(s / 60, s % 60)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    if (ev.hasError() && out.length() == 0L) {
                        Toast.makeText(this, "녹화가 저장되지 않았어요 (${ev.error})", Toast.LENGTH_LONG).show()
                        setResult(RESULT_CANCELED)
                    } else {
                        setResult(RESULT_OK)
                    }
                    finish()
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val r = recording
        if (r != null) { r.stop(); return }   // 녹화 중 뒤로 = 녹화 끝내고 저장
        setResult(RESULT_CANCELED)
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        recording?.stop()
        analysisExec.shutdown()
    }

    // ── 초록 테두리 그리기 (PreviewView FIT_CENTER 와 같은 배치) ──────
    class QuadView(ctx: Context) : View(ctx) {
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 8f; color = Color.parseColor("#33E07A")
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2233E07A") }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private var q: FloatArray? = null
        private var fw = 1
        private var fh = 1

        fun setQuad(p: FloatArray?, w: Int, h: Int) {
            fw = w; fh = h
            val old = q
            q = if (p == null) null else if (old == null) p.copyOf()
                else FloatArray(8) { i -> old[i] * 0.5f + p[i] * 0.5f }   // 떨림 줄이기
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val p = q ?: return
            val s = minOf(width.toFloat() / fw, height.toFloat() / fh)
            val ox = (width - fw * s) / 2
            val oy = (height - fh * s) / 2
            val path = Path()
            for (i in 0 until 4) {
                val x = ox + p[i * 2] * s
                val y = oy + p[i * 2 + 1] * s
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            c.drawPath(path, fill)
            c.drawPath(path, line)
            for (i in 0 until 4) c.drawCircle(ox + p[i * 2] * s, oy + p[i * 2 + 1] * s, 12f, dot)
        }
    }
}

/** 화면(모니터) 사각형 찾기 — PC mod_ctvideo.find_screen 과 같은 규칙 (숫자도 같게). 결과 [tl,tr,br,bl] x,y 8개
 *  (12-17) 예전 '가장 큰 볼록 사각형' 은 물건 많은 장면에서 윤곽이 이어져 화면 전체를 잡았다 →
 *  곧은 선분(LSD)을 직선으로 묶고, 네 변이 모두 실제 직선 위에 놓인 사각형만 인정한다. */
object ScreenFinder {
    private class Seg(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val len: Double)
    private class Line(val px: Double, val py: Double, val ux: Double, val uy: Double, val iv: List<DoubleArray>, val len: Double)
    private class Cand(val score: Double, val area: Double, val q: Array<Point>)

    private fun segments(g: Mat, minLen: Double): List<Seg> {
        val out = ArrayList<Seg>()
        val m = Mat()
        try {
            Imgproc.createLineSegmentDetector().detect(g, m)
        } catch (e: Throwable) {
            m.release()
        }
        var src = m
        if (src.empty()) {
            val b = Mat(); val e = Mat(); val h = Mat()
            Imgproc.GaussianBlur(g, b, org.opencv.core.Size(5.0, 5.0), 0.0)
            Imgproc.Canny(b, e, 30.0, 100.0)
            Imgproc.HoughLinesP(e, h, 1.0, Math.PI / 180, 30, minLen, 4.0)
            b.release(); e.release()
            src = h
        }
        for (i in 0 until src.rows()) {
            val v = src.get(i, 0) ?: continue
            if (v.size < 4) continue
            val len = hypot(v[2] - v[0], v[3] - v[1])
            if (len >= minLen) out.add(Seg(v[0], v[1], v[2], v[3], len))
        }
        src.release()
        if (src !== m) m.release()
        return out
    }

    /** 같은 직선 위 선분 묶기 (방향 5° 이내, 두 끝이 3px 안) → 길이 가중으로 직선 다시 맞춤 */
    private fun group(segs: List<Seg>, horiz: Boolean, keep: Int = 14): List<Line> {
        class G(var cx: Double, var cy: Double, var ux: Double, var uy: Double, val ss: ArrayList<Seg>, var len: Double)
        val groups = ArrayList<G>()
        for (s in segs.sortedByDescending { it.len }) {
            val dx = s.x2 - s.x1; val dy = s.y2 - s.y1
            var ang = Math.toDegrees(atan2(dy, dx)) % 180.0
            if (ang < 0) ang += 180.0
            if (horiz && !(ang < 30 || ang > 150)) continue
            if (!horiz && !(ang > 60 && ang < 120)) continue
            var put = false
            for (gr in groups) {
                if (abs(gr.ux * dx + gr.uy * dy) / s.len < 0.996) continue
                if (abs(-gr.uy * (s.x1 - gr.cx) + gr.ux * (s.y1 - gr.cy)) > 3 || abs(-gr.uy * (s.x2 - gr.cx) + gr.ux * (s.y2 - gr.cy)) > 3) continue
                gr.ss.add(s); gr.len += s.len
                var sw = 0.0; var mx = 0.0; var my = 0.0
                for (t in gr.ss) { sw += t.len; mx += (t.x1 + t.x2) / 2 * t.len; my += (t.y1 + t.y2) / 2 * t.len }
                mx /= sw; my /= sw
                var sxx = 0.0; var syy = 0.0; var sxy = 0.0
                for (t in gr.ss) {
                    for ((px, py) in listOf(t.x1 to t.y1, t.x2 to t.y2)) {
                        sxx += t.len * (px - mx) * (px - mx); syy += t.len * (py - my) * (py - my); sxy += t.len * (px - mx) * (py - my)
                    }
                }
                val th = 0.5 * atan2(2 * sxy, sxx - syy)
                var nx = cos(th); var ny = sin(th)
                if (nx * gr.ux + ny * gr.uy < 0) { nx = -nx; ny = -ny }
                gr.cx = mx; gr.cy = my; gr.ux = nx; gr.uy = ny
                put = true
                break
            }
            if (!put) {
                var ux = dx / s.len; var uy = dy / s.len
                if ((horiz && ux < 0) || (!horiz && uy < 0)) { ux = -ux; uy = -uy }
                groups.add(G((s.x1 + s.x2) / 2, (s.y1 + s.y2) / 2, ux, uy, arrayListOf(s), s.len))
            }
        }
        groups.sortByDescending { it.len }
        return groups.take(keep).map { gr ->
            val iv = gr.ss.map { t ->
                val t0 = gr.ux * (t.x1 - gr.cx) + gr.uy * (t.y1 - gr.cy)
                val t1 = gr.ux * (t.x2 - gr.cx) + gr.uy * (t.y2 - gr.cy)
                doubleArrayOf(minOf(t0, t1), maxOf(t0, t1))
            }.sortedBy { it[0] }
            Line(gr.cx, gr.cy, gr.ux, gr.uy, iv, gr.len)
        }
    }

    /** 직선 위 a~b 중 실제 선분이 덮는 비율 */
    private fun cover(ln: Line, a0: Double, b0: Double): Double {
        val a = minOf(a0, b0); val b = maxOf(a0, b0)
        if (b - a < 1) return 0.0
        var tot = 0.0; var c0 = 0.0; var c1 = 0.0; var open = false
        for (s in ln.iv) {
            val s0 = maxOf(s[0] - 2, a); val s1 = minOf(s[1] + 2, b)
            if (s1 <= s0) continue
            if (!open || s0 > c1) {
                if (open) tot += c1 - c0
                c0 = s0; c1 = s1; open = true
            } else c1 = maxOf(c1, s1)
        }
        if (open) tot += c1 - c0
        return tot / (b - a)
    }

    private fun cross(a: Line, b: Line): Point? {
        val den = a.ux * b.uy - a.uy * b.ux
        if (abs(den) < 1e-6) return null
        val t = ((b.px - a.px) * b.uy - (b.py - a.py) * b.ux) / den
        return Point(a.px + a.ux * t, a.py + a.uy * t)
    }

    private fun tOf(ln: Line, p: Point) = ln.ux * (p.x - ln.px) + ln.uy * (p.y - ln.py)

    private fun quadArea(q: Array<Point>): Double {
        var s = 0.0
        for (i in 0 until 4) { val a = q[i]; val b = q[(i + 1) % 4]; s += a.x * b.y - b.x * a.y }
        return abs(s) / 2
    }

    private fun convex(q: Array<Point>): Boolean {
        var sign = 0
        for (i in 0 until 4) {
            val a = q[i]; val b = q[(i + 1) % 4]; val c = q[(i + 2) % 4]
            val z = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            val sg = if (z > 0) 1 else if (z < 0) -1 else 0
            if (sg == 0) return false
            if (sign == 0) sign = sg else if (sg != sign) return false
        }
        return true
    }

    private fun inside(poly: Array<Point>, p: Point): Boolean {
        var sign = 0
        for (i in 0 until 4) {
            val a = poly[i]; val b = poly[(i + 1) % 4]
            val z = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
            val sg = if (z > 0) 1 else if (z < 0) -1 else 0
            if (sg == 0) continue
            if (sign == 0) sign = sg else if (sg != sign) return false
        }
        return true
    }

    fun find(gray: Mat): FloatArray? {
        val w = gray.cols()
        val h = gray.rows()
        val area = (w * h).toDouble()
        val segs = segments(gray, 0.05 * maxOf(w, h))
        val H = group(segs, true)
        val V = group(segs, false)
        if (H.size < 2 || V.size < 2) return null
        val X = Array(H.size) { i -> Array(V.size) { k -> cross(H[i], V[k]) } }
        val cands = ArrayList<Cand>()
        for (i in H.indices) for (j in i + 1 until H.size) for (k in V.indices) for (l in k + 1 until V.size) {
            var p = arrayOf(X[i][k] ?: continue, X[i][l] ?: continue, X[j][l] ?: continue, X[j][k] ?: continue)
            if (p.any { it.x < -2 || it.x > w + 1 || it.y < -2 || it.y > h + 1 }) continue
            var hi = i; var hj = j; var vk = k; var vl = l
            if (p[0].y + p[1].y > p[3].y + p[2].y) { p = arrayOf(p[3], p[2], p[1], p[0]); hi = j; hj = i }
            if (p[0].x + p[3].x > p[1].x + p[2].x) { p = arrayOf(p[1], p[0], p[3], p[2]); vk = l; vl = k }
            val qa = quadArea(p)
            if (qa < 0.15 * area || qa > 0.95 * area || !convex(p)) continue
            val wt = dist(p[0], p[1]); val wb = dist(p[3], p[2])
            val hl = dist(p[0], p[3]); val hr = dist(p[1], p[2])
            if (minOf(minOf(wt, wb), minOf(hl, hr)) < 20) continue
            if (maxOf(wt, wb) / minOf(wt, wb) > 2 || maxOf(hl, hr) / minOf(hl, hr) > 2) continue
            val r = (wt + wb) / (hl + hr)
            if (r <= 0.6 || r >= 3.5) continue
            val sides = arrayOf(Triple(H[hi], p[0], p[1]), Triple(V[vl], p[1], p[2]), Triple(H[hj], p[3], p[2]), Triple(V[vk], p[0], p[3]))
            val cv = DoubleArray(4)
            var thru = false
            for ((n, sd) in sides.withIndex()) {
                val ln = sd.first
                val t0 = minOf(tOf(ln, sd.second), tOf(ln, sd.third)); val t1 = maxOf(tOf(ln, sd.second), tOf(ln, sd.third))
                cv[n] = cover(ln, t0, t1)
                // 변이 모서리 너머로도 길게 이어지면(화면 안 칸막이 선) 화면 테두리가 아님
                val ls = t1 - t0
                if (cover(ln, t0 - 0.2 * ls, t0 - 0.04 * ls) > 0.5 && cover(ln, t1 + 0.04 * ls, t1 + 0.2 * ls) > 0.5) thru = true
            }
            if (thru) continue
            val m = cv.sum() / 4
            if (cv.minOrNull()!! < 0.55 || m < 0.75) continue
            cands.add(Cand(qa * m, qa, p))
        }
        if (cands.isEmpty()) return null
        cands.sortByDescending { it.score }
        val top = cands[0]
        var best = top.q
        // 모니터 바깥 테두리(베젤) 바로 안쪽에 화면 사각형이 또 있으면 그쪽 (네 모서리가 다 가까이)
        val near = 0.06 * dist(best[2], best[0])
        val inner = cands.drop(1).filter { c ->
            c.area >= 0.75 * top.area && c.area < 0.98 * top.area &&
                (0 until 4).all { dist(c.q[it], top.q[it]) < near } && c.q.all { inside(top.q, it) }
        }
        if (inner.isNotEmpty()) best = inner.maxByOrNull { it.score }!!.q
        return FloatArray(8) { i -> if (i % 2 == 0) best[i / 2].x.toFloat() else best[i / 2].y.toFloat() }
    }

    private fun dist(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)
}
