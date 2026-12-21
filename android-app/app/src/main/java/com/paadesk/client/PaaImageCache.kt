package com.paadesk.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * Base64 data URL → Bitmap の LRU キャッシュ。
 * 同じ画像を何度もデコードしなおすのを防ぐ。
 * ★ PNG の透過を保持するため ARGB_8888 を明示する。
 */
object PaaImageCache {

    private const val TAG = "PaaImageCache"

    // アプリのメモリの 1/16（最大32MB）を上限に
    private val maxBytes = minOf(Runtime.getRuntime().maxMemory() / 16, 32L * 1024 * 1024).toInt()

    private val cache = object : LruCache<String, Bitmap>(maxBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.byteCount
        }
    }

    /** 失敗を記録して毎回デコードするのを防ぐ */
    private val failedKeys = mutableSetOf<String>()

    // ★ 高速化: デコードはメインスレッドでやらない。2スレッドで並列デコードし、
    //   同じ画像の同時要求は 1 回にまとめる（in-flight dedupe）。
    private val decodeExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "PaaDecode").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inFlight = mutableMapOf<String, MutableList<(Bitmap?) -> Unit>>()

    /**
     * キャッシュから取得。なければデコードして格納。
     */
    /**
     * キャッシュヒット時だけ即返す。ミス時は null（メインスレッドでデコードしない）。
     * ミス時は getAsync で裏デコードしてから表示すること。
     */
    fun get(dataUrl: String, maxPx: Int = 1024): Bitmap? {
        if (dataUrl.isEmpty()) return null
        return cache.get(makeKey(dataUrl) + "@" + maxPx)
    }

    /** 非同期取得: ヒットなら即コールバック（呼び出しスレッド）、ミスなら裏でデコードしてメインで通知。 */
    fun getAsync(dataUrl: String, maxPx: Int = 1024, callback: (Bitmap?) -> Unit) {
        if (dataUrl.isEmpty()) { callback(null); return }
        val key = makeKey(dataUrl) + "@" + maxPx
        cache.get(key)?.let { callback(it); return }
        synchronized(failedKeys) { if (failedKeys.contains(key)) { callback(null); return } }
        val first: Boolean
        synchronized(inFlight) {
            val list = inFlight[key]
            if (list != null) { list.add(callback); first = false }
            else { inFlight[key] = mutableListOf(callback); first = true }
        }
        if (!first) return
        decodeExecutor.execute {
            val bmp = decode(dataUrl, maxPx)
            if (bmp != null) cache.put(key, bmp)
            else synchronized(failedKeys) {
                if (failedKeys.size > 128) failedKeys.clear()
                failedKeys.add(key)
            }
            val callbacks: List<(Bitmap?) -> Unit>
            synchronized(inFlight) { callbacks = inFlight.remove(key) ?: emptyList() }
            if (callbacks.isNotEmpty()) mainHandler.post { callbacks.forEach { it(bmp) } }
        }
    }

    /** アルバムアート用: 最大512pxに downsample して保持する（メモリ据え置き）。 */
    fun getArtwork(dataUrl: String): Bitmap? = get(dataUrl, 512)

    /** 事前デコード: 裏スレッドで実行し、呼び出し側を待たせない。 */
    fun preload(dataUrl: String, maxPx: Int = 1024) {
        if (dataUrl.isEmpty()) return
        getAsync(dataUrl, maxPx) { }
    }

    fun clear() {
        cache.evictAll()
        synchronized(failedKeys) { failedKeys.clear() }
    }

    private fun makeKey(dataUrl: String): String {
        // ★ 高速化: 巨大な data URL 全文の hashCode はバインドのたびに走査コストになる。
        //   長さ + 先頭/中間/末尾のサンプルで十分に一意（衝突時は別画像になるだけの低リスク）。
        val len = dataUrl.length
        val head = dataUrl.substring(0, minOf(64, len)).hashCode()
        val midStart = maxOf(0, len / 2 - 32)
        val mid = dataUrl.substring(midStart, minOf(len, midStart + 64)).hashCode()
        val tail = dataUrl.substring(maxOf(0, len - 64)).hashCode()
        return "$len:$head:$mid:$tail"
    }

    private fun decode(dataUrl: String, maxPx: Int = 1024): Bitmap? {
        return try {
            val bytes = if (dataUrl.startsWith("http://") || dataUrl.startsWith("https://")) {
                // ★ リストのサムネイル等、URL画像も取得する（裏スレッドで呼ばれる）
                val conn = java.net.URL(dataUrl).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 8000
                conn.instanceFollowRedirects = true
                conn.inputStream.use { it.readBytes() }
            } else {
                if (!dataUrl.startsWith("data:image")) return null
                val commaIdx = dataUrl.indexOf(',')
                if (commaIdx <= 0) return null
                Base64.decode(dataUrl.substring(commaIdx + 1), Base64.DEFAULT)
            }
            if (bytes.isEmpty()) return null

            // 1回目: サイズだけ取得
            val opts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)

            // サンプリング倍率を計算
            var sample = 1
            val h = opts.outHeight
            val w = opts.outWidth
            while (maxOf(h, w) / sample > maxPx) sample *= 2

            // 2回目: 実際にデコード
            // ★ 透過保持のため ARGB_8888 を明示
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
                inScaled = false
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (e: Exception) {
            Log.w(TAG, "デコード失敗: ${e.message}")
            null
        }
    }
}