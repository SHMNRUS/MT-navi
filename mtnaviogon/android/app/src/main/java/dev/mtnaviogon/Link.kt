package dev.mtnaviogon

import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** TCP-соединение с платой. Кадры: побеждает последний, старые не копятся. */
object Link {
    const val PORT = 8765
    @Volatile var host: String = ""
    @Volatile var stats: String = "нет соединения"

    private val latest = AtomicReference<ByteArray?>(null)
    private val lock = Object()
    private val control = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private var thread: Thread? = null

    private fun packet(type: Int, data: ByteArray): ByteArray {
        val n = data.size
        val p = ByteArray(9 + n)
        p[0] = 'M'.code.toByte(); p[1] = 'T'.code.toByte(); p[2] = 'N'.code.toByte(); p[3] = 'V'.code.toByte()
        p[4] = type.toByte()
        p[5] = n.toByte(); p[6] = (n shr 8).toByte(); p[7] = (n shr 16).toByte(); p[8] = (n shr 24).toByte()
        System.arraycopy(data, 0, p, 9, n)
        return p
    }

    fun sendFrame(jpeg: ByteArray) {
        latest.set(packet(1, jpeg))
        synchronized(lock) { lock.notifyAll() }
    }

    fun sendNotification(app: String, title: String, text: String) {
        val d = "$app\u0000$title\u0000$text".toByteArray(Charsets.UTF_8)
        control.add(packet(2, d.copyOf(minOf(d.size, 8000))))
        synchronized(lock) { lock.notifyAll() }
    }

    fun sendStop() {
        control.add(packet(4, ByteArray(0)))
        synchronized(lock) { lock.notifyAll() }
    }

    @Synchronized
    fun start() {
        if (thread?.isAlive == true) return
        thread = Thread { loop() }.apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        thread?.interrupt(); thread = null
    }

    private fun loop() {
        while (!Thread.currentThread().isInterrupted) {
            try {
                Socket().use { s ->
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(host, PORT), 3000)
                    stats = "подключено к $host"
                    val out: OutputStream = s.getOutputStream()
                    var frames = 0
                    var t0 = System.currentTimeMillis()
                    while (!Thread.currentThread().isInterrupted) {
                        var did = false
                        control.poll()?.let { out.write(it); did = true }
                        latest.getAndSet(null)?.let {
                            out.write(it); did = true; frames++
                        }
                        out.flush()
                        val now = System.currentTimeMillis()
                        if (now - t0 >= 2000) {
                            stats = "подключено, %.1f кадр/с".format(frames * 1000f / (now - t0))
                            frames = 0; t0 = now
                        }
                        if (!did) synchronized(lock) { lock.wait(200) }
                    }
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                stats = "нет связи: ${e.message}"
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return }
            }
        }
    }
}
