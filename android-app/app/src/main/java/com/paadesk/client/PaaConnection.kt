package com.paadesk.client

import android.util.Log
import java.io.PrintWriter
import java.util.ArrayDeque

/**
 * スマホ ⇔ PC 間の接続を共有するシングルトン。
 * ★ 高速化: press / mediaAction / pong は優先キューで通常メッセージを追い越す。
 *   音量・シークのような連続操作は、未送信の古い値を新しい値で置き換える（coalesce）。
 *   切断中は積まない（再接続後に古い press が遅れて実行される事故を防ぐ）。
 *   書き込みは専用スレッドで 1 メッセージごとに即 flush（tcpNoDelay はソケット側で設定）。
 */
object PaaConnection {

    private const val TAG = "PaaConnection"
    private const val MAX_QUEUE = 200

    const val PRIORITY_NORMAL = 0
    const val PRIORITY_URGENT = 1

    private class Msg(val json: String, val coalesceKey: String?)

    @Volatile
    private var out: PrintWriter? = null

    private val lock = Object()
    private val urgentQueue = ArrayDeque<Msg>()
    private val normalQueue = ArrayDeque<Msg>()

    @Volatile
    private var isRunning = false

    fun setWriter(writer: PrintWriter) {
        synchronized(lock) {
            urgentQueue.clear()
            normalQueue.clear()
            out = writer
            lock.notifyAll()
        }
        startSenderIfNeeded()
    }

    fun clearWriter() {
        synchronized(lock) {
            out = null
            // 未送信分は破棄する（古い操作を再接続後に実行しない）
            urgentQueue.clear()
            normalQueue.clear()
            lock.notifyAll()
        }
    }

    fun isConnected(): Boolean = out != null

    /**
     * メインスレッドから呼んでOK（キューに積むだけ）。
     * coalesceKey が同じ未送信メッセージは置き換える（音量スライダー等の連続送信対策）。
     * 切断中は false を返して積まない。
     */
    fun send(json: String, priority: Int = PRIORITY_NORMAL, coalesceKey: String? = null): Boolean {
        synchronized(lock) {
            if (out == null) return false
            val queue = if (priority >= PRIORITY_URGENT) urgentQueue else normalQueue
            if (coalesceKey != null) {
                queue.removeAll { it.coalesceKey == coalesceKey }
            }
            if (urgentQueue.size + normalQueue.size >= MAX_QUEUE) {
                // 詰まっていたら通常メッセージの古い方から捨てる。緊急は捨てない。
                if (priority < PRIORITY_URGENT) return false
                normalQueue.pollFirst()
            }
            queue.addLast(Msg(json, coalesceKey))
            lock.notifyAll()
            return true
        }
    }

    private fun startSenderIfNeeded() {
        synchronized(lock) {
            if (isRunning) return
            isRunning = true
        }
        Thread {
            while (true) {
                var msg: Msg? = null
                var writer: PrintWriter? = null
                synchronized(lock) {
                    while (out == null || (urgentQueue.isEmpty() && normalQueue.isEmpty())) {
                        try { lock.wait() } catch (e: InterruptedException) { return@Thread }
                    }
                    // 緊急キューを常に先に捌く
                    // ※ synchronized の中で continue しない（古い Kotlin で
                    //   コンパイルエラーになるため、判定は外で行う）
                    msg = urgentQueue.pollFirst() ?: normalQueue.pollFirst()
                    writer = out
                }
                val m = msg ?: continue
                val w = writer ?: continue
                try {
                    w.println(m.json)
                    w.flush()
                    if (w.checkError()) {
                        Log.w(TAG, "PrintWriter error → 接続リセット")
                        synchronized(lock) { if (out === w) out = null }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "送信エラー: ${e.message}")
                    synchronized(lock) { if (out === w) out = null }
                }
            }
        }.apply {
            isDaemon = true
            name = "PaaSender"
            priority = Thread.MAX_PRIORITY - 1
        }.start()
    }
}
