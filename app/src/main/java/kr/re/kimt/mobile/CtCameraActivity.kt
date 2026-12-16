package kr.re.kimt.mobile

// ================================================================
//  CtCameraActivity — CT 화면 녹화용 카메라 (2026-12-16)
//
//  · 서류 스캔처럼 '모니터 테두리'를 실시간으로 찾아 초록 테두리로 보여준다.
//    (찾는 규칙은 PC 의 mod_ctvideo.find_screen 과 같다: 볼록 사각형 중 가장 큰 것,
//     그 안에 화면 사각형이 또 있으면 베젤 빼고 화면만)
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
import kotlin.math.hypot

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
            g.put(0, 0, bytes)
            when (rot) {
                90 -> Core.rotate(g, g, Core.ROTATE_90_CLOCKWISE)
                180 -> Core.rotate(g, g, Core.ROTATE_180)
                270 -> Core.rotate(g, g, Core.ROTATE_90_COUNTERCLOCKWISE)
            }
            val q = ScreenFinder.find(g)
            val fw = g.cols()
            val fh = g.rows()
            g.release()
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

/** 화면(모니터) 사각형 찾기 — PC mod_ctvideo.find_screen 과 같은 규칙. 결과 [tl,tr,br,bl] x,y 8개 */
object ScreenFinder {
    fun find(gray: Mat): FloatArray? {
        val w = gray.cols()
        val h = gray.rows()
        val area = (w * h).toDouble()
        val g = Mat()
        Imgproc.GaussianBlur(gray, g, org.opencv.core.Size(5.0, 5.0), 0.0)
        val masks = ArrayList<Mat>()
        val e = Mat()
        Imgproc.Canny(g, e, 30.0, 100.0)
        val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, org.opencv.core.Size(3.0, 3.0))
        Imgproc.dilate(e, e, k3, Point(-1.0, -1.0), 2)
        masks.add(e)
        val th = Mat()
        Imgproc.threshold(g, th, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
        val k9 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, org.opencv.core.Size(9.0, 9.0))
        Imgproc.morphologyEx(th, th, Imgproc.MORPH_CLOSE, k9)
        masks.add(th)
        val cands = ArrayList<Pair<Double, Array<Point>>>()
        for (m in masks) {
            val cs = ArrayList<MatOfPoint>()
            Imgproc.findContours(m, cs, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in cs) {
                val a = Imgproc.contourArea(c)
                if (a < 0.12 * area || a > 0.97 * area) continue
                val hi = MatOfInt()
                Imgproc.convexHull(c, hi)
                val pts = c.toArray()
                val hull = MatOfPoint2f(*hi.toArray().map { pts[it] }.toTypedArray())
                val peri = Imgproc.arcLength(hull, true)
                var ap: Array<Point>? = null
                for (eps in doubleArrayOf(0.02, 0.03, 0.045)) {
                    val out = MatOfPoint2f()
                    Imgproc.approxPolyDP(hull, out, eps * peri, true)
                    if (out.rows() == 4) { ap = out.toArray(); break }
                }
                if (ap == null || !Imgproc.isContourConvex(MatOfPoint(*ap))) continue
                val q = order(ap)
                val wt = dist(q[0], q[1]); val wb = dist(q[3], q[2])
                val hl = dist(q[0], q[3]); val hr = dist(q[1], q[2])
                if (minOf(minOf(wt, wb), minOf(hl, hr)) < 10) continue
                if (maxOf(wt, wb) / minOf(wt, wb) > 3 || maxOf(hl, hr) / minOf(hl, hr) > 3) continue
                val r = (wt + wb) / (hl + hr)
                if (r < 0.3 || r > 4) continue
                cands.add(Imgproc.contourArea(MatOfPoint2f(*q)) to q)
            }
        }
        g.release(); e.release(); th.release()
        if (cands.isEmpty()) return null
        cands.sortByDescending { it.first }
        val (bigA, big) = cands[0]
        var best = big
        val poly = MatOfPoint2f(*big)
        for ((a, q) in cands.drop(1)) {
            if (a < 0.6 * bigA) break
            if (a < 0.97 * bigA && q.all { Imgproc.pointPolygonTest(poly, it, false) >= 0 }) { best = q; break }
        }
        return FloatArray(8) { i -> if (i % 2 == 0) best[i / 2].x.toFloat() else best[i / 2].y.toFloat() }
    }

    private fun dist(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)

    private fun order(p: Array<Point>): Array<Point> {
        val tl = p.minByOrNull { it.x + it.y }!!
        val br = p.maxByOrNull { it.x + it.y }!!
        val tr = p.minByOrNull { it.y - it.x }!!
        val bl = p.maxByOrNull { it.y - it.x }!!
        return arrayOf(tl, tr, br, bl)
    }
}
