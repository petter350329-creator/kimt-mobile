package kr.re.kimt.mobile

// ================================================================
//  PageFix — 스캔한 쪽을 올리기 전에 '정방향'으로 세운다 (2026-12-01 민우 요청)
//
//  · 폰을 평평하게 놓고 찍으면 방향 센서가 위아래를 모른다 → 스캐너가
//    사진을 0/90/180/270 중 아무렇게나 돌려서 준다.
//  · 서류는 전부 세로(민우 확인) → 가로로 나온 쪽은 90 또는 270,
//    세로로 나온 쪽은 0 또는 180 중 하나만 고르면 된다.
//  · 고르는 법: 두 방향으로 글자 인식(한국어 ML Kit)을 돌려서 한글·숫자가
//    더 많이 읽히는 쪽 = 글자가 바로 선 쪽. 글자가 너무 적거나 차이가 애매하면
//    단순 규칙(가로면 90, 세로면 그대로)으로 넘어간다 — 오류로 멈추지 않는다.
//  · 사진 긴 변은 최대 3000px 로 줄인다(A4 약 260dpi) — 올리는 시간 단축.
//    돌릴 필요도 줄일 필요도 없으면 원본 바이트를 그대로 올린다(재압축 없음).
// ================================================================

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

object PageFix {
    private const val MAX_SIDE = 3000      // 올리는 사진의 긴 변 상한
    private const val OCR_SIDE = 1280      // 방향 판단용 작은 사진의 긴 변
    private const val MIN_CHARS = 15       // 이보다 적게 읽히면 판단하지 않음

    @Volatile private var recognizer: TextRecognizer? = null
    private fun rec(): TextRecognizer = recognizer ?: synchronized(this) {
        recognizer ?: TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()).also { recognizer = it }
    }

    class Result(val bytes: ByteArray, val rotated: Int)

    /** 한 쪽을 정방향·적당한 크기로. 사진을 못 읽으면 null. 메모리 때문에 한 번에 한 장씩(동기화). */
    @Synchronized
    fun prepare(ctx: Context, uri: Uri): Result? {
        val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return Result(raw, 0)

        val deg = try { pickRotation(raw, w, h) } catch (e: Throwable) { fallback(w, h) }
        val longSide = maxOf(w, h)
        if (deg == 0 && longSide <= MAX_SIDE) return Result(raw, 0)

        return try {
            var sample = 1
            while (longSide / (sample * 2) >= MAX_SIDE) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size,
                BitmapFactory.Options().apply { inSampleSize = sample }) ?: return Result(raw, 0)
            val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(bmp.width, bmp.height))
            val m = Matrix()
            if (scale < 1f) m.postScale(scale, scale)
            if (deg != 0) m.postRotate(deg.toFloat())
            val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (out !== bmp) bmp.recycle()
            val bos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 92, bos)
            out.recycle()
            Result(bos.toByteArray(), deg)
        } catch (e: OutOfMemoryError) {
            Result(raw, 0)                  // 메모리가 모자라면 원본 그대로 (돌리지 못함)
        }
    }

    private fun fallback(w: Int, h: Int) = if (w > h) 90 else 0

    /** 시계방향으로 몇 도 돌려야 글자가 바로 서는지. */
    private fun pickRotation(raw: ByteArray, w: Int, h: Int): Int {
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= OCR_SIDE) sample *= 2
        val dec = BitmapFactory.decodeByteArray(raw, 0, raw.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return fallback(w, h)
        val sc = minOf(1f, OCR_SIDE.toFloat() / maxOf(dec.width, dec.height))
        val small = if (sc < 1f) {
            Bitmap.createScaledBitmap(dec, (dec.width * sc).toInt().coerceAtLeast(1),
                (dec.height * sc).toInt().coerceAtLeast(1), true).also { if (it !== dec) dec.recycle() }
        } else dec
        try {
            val cands = if (w > h) intArrayOf(90, 270) else intArrayOf(0, 180)
            val scores = cands.map { r ->
                val t = Tasks.await(rec().process(InputImage.fromBitmap(small, r)), 8, TimeUnit.SECONDS)
                score(t.text)
            }
            val bi = if (scores[0] >= scores[1]) 0 else 1
            val best = scores[bi]
            val other = scores[1 - bi]
            // 글자가 적거나(사진·빈 종이) 두 방향 차이가 작으면 판단 보류
            if (best < MIN_CHARS || best < other * 1.3) return fallback(w, h)
            return cands[bi]
        } finally {
            small.recycle()
        }
    }

    /** 바로 선 글자일수록 한글·숫자가 많이 읽힌다. 거꾸로면 엉뚱한 기호·영문이 섞인다. */
    private fun score(s: String): Int {
        var n = 0
        for (c in s) {
            if (c in '가'..'힣') n += 2
            else if (c.isDigit()) n += 1
        }
        return n
    }
}
