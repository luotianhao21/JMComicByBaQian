package com.baqian.jmcomic.api

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.Log
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

object ImageDescrambler {
    private const val TAG = "ImgDescramble"

    /** 解密方法: 0=MD5值解密(推荐), 1=图片边缘平滑度解密 */
    @Volatile var method: Int = 0

    // ─── MD5 精确算法（与 JMComic 源码一致） ───

    fun getScrambleSlices(chapterId: Long, pageNumber: Int): Int {
        val concat = "$chapterId${pageNumber.toString().padStart(5, '0')}"
        val md5Hex = MessageDigest.getInstance("MD5").digest(concat.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val r = when {
            chapterId in 268850L..421925L -> md5Hex.last().code % 10
            chapterId >= 421926L -> md5Hex.last().code % 8
            else -> md5Hex.last().code
        }
        return when (r) { 0->2;1->4;2->6;3->8;4->10;5->12;6->14;7->16;8->18;9->20; else->10 }
    }

    // ─── 边缘平滑度自动检测（与 jmcomic_api.py 一致） ───

    /**
     * 对每个候选切片数：先解密，再对解密结果评分（边界像素差异越小分越高）。
     * 返回最佳切片数。
     */
    fun autoDetectSlices(bmp: Bitmap): Int {
        val candidates = intArrayOf(2, 4, 6, 8, 10, 12, 14, 16, 18, 20)
        var bestN = 10
        var bestScore = -1.0

        for (n in candidates) {
            try {
                val descrambled = descrambleBitmap(bmp, n) ?: continue
                val score = sliceBoundaryScore(descrambled, n)
                descrambled.recycle()
                if (score > bestScore) {
                    bestScore = score
                    bestN = n
                }
            } catch (_: Exception) {}
        }
        return bestN
    }

    /**
     * 评分：在解密后的图中，检查每个切片边界处上下两行像素差异。
     * 差异越小 → 分数越高（0~1）。与 Python _slice_boundary_score 一致。
     */
    private fun sliceBoundaryScore(result: Bitmap, slices: Int): Double {
        val w = result.width
        val h = result.height
        val baseH = h / slices
        val remainder = h % slices
        val step = maxOf(1, w / 50)

        val boundaries = mutableListOf<Double>()

        for (c in 0 until slices - 1) {
            // 结果图中的切片边界 y 坐标（与 Python 一致）
            val boundaryY = if (c == 0) baseH + remainder else (c + 1) * baseH + remainder
            if (boundaryY >= h - 1) continue

            var diffSum = 0.0
            var cnt = 0
            for (x in 0 until w step step) {
                val above = result.getPixel(x, boundaryY - 1)
                val below = result.getPixel(x, boundaryY)
                // 转灰度比较（与 Python convert("L") 一致）
                val grayAbove = ((above shr 16 and 0xFF) * 299 + (above shr 8 and 0xFF) * 587 + (above and 0xFF) * 114) / 1000
                val grayBelow = ((below shr 16 and 0xFF) * 299 + (below shr 8 and 0xFF) * 587 + (below and 0xFF) * 114) / 1000
                diffSum += kotlin.math.abs(grayAbove - grayBelow)
                cnt++
            }
            if (cnt > 0) boundaries.add(diffSum / cnt)
        }

        if (boundaries.isEmpty()) return 0.5
        val avgDiff = boundaries.average()
        // 归一化：差异 0 → 分数 1.0，差异 255 → 分数 0
        return maxOf(0.0, 1.0 - avgDiff / 255.0)
    }

    // ─── 核心解密 ───

    fun descramble(bytes: ByteArray, slices: Int? = null, chapterId: Long? = null, pageNumber: Int? = null): ByteArray? {
        return try {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null

            val s = when {
                slices != null -> slices
                method == 1 -> autoDetectSlices(bmp)
                chapterId != null && pageNumber != null -> getScrambleSlices(chapterId, pageNumber)
                else -> 10
            }

            val result = descrambleToBytes(bmp, s)
            bmp.recycle()
            result
        } catch (e: Exception) { Log.e(TAG, "Descramble err: ${e.message}"); null }
    }

    /** 解密 Bitmap → 新 Bitmap（用于自动检测评分） */
    private fun descrambleBitmap(bmp: Bitmap, s: Int): Bitmap? {
        val w = bmp.width; val h = bmp.height
        if (s <= 1) return bmp.copy(Bitmap.Config.RGB_565, false)
        val rem = h % s; val baseH = h / s
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        val c = Canvas(out)
        for (i in 0 until s) {
            var sh = baseH; var dy = sh * i; val sy = h - sh * (i + 1) - rem
            if (i == 0) sh += rem else dy += rem
            c.drawBitmap(bmp, android.graphics.Rect(0, sy, w, sy + sh), android.graphics.Rect(0, dy, w, dy + sh), null)
        }
        return out
    }

    /** 解密 Bitmap → JPEG bytes */
    private fun descrambleToBytes(bmp: Bitmap, s: Int): ByteArray? {
        val out = descrambleBitmap(bmp, s) ?: return null
        val baos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 92, baos)
        if (out !== bmp) out.recycle()
        return baos.toByteArray()
    }
}
