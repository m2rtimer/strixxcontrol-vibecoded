package com.strixx.gamepad

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Неблокирующий UDP-отправитель.
 *
 * Все операции ввода-вывода выполняются в одном фоновом потоке (ExecutorService),
 * поэтому вызовы [send] безопасны с UI-потока: NetworkOnMainThreadException невозможен.
 *
 * Особенности:
 *  - очередь пакетов ограничена [MAX_QUEUE]; при переполнении выбрасывается самый старый
 *    пакет, а не самый свежий (для управления в реальном времени важнее актуальность);
 *  - один вызов [send] не создаёт задачу в executor-е, если задача-дренажер уже запланирована
 *    (coalescing) — при 100+ пакетах/с это снижает накладные расходы;
 *  - сокет создаётся лениво в фоновом потоке, при ошибке отправки закрывается и
 *    пересоздаётся автоматически;
 *  - адрес назначения кэшируется (DNS не дёргается на каждый пакет) и может быть
 *    изменён на лету из UI через [setTarget].
 */
class UdpClient(
    host: String = DEFAULT_HOST,
    port: Int = DEFAULT_PORT
) {

    companion object {
        const val DEFAULT_HOST: String = "127.0.0.1"
        const val DEFAULT_PORT: Int = 5555
        const val MAX_QUEUE: Int = 256
        private const val SEND_BUFFER_SIZE: Int = 1 shl 16
        private const val TAG: String = "UdpClient"
    }

    private val lock = Any()
    private val queue = ArrayDeque<String>()
    private var drainScheduled = false

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "UdpClient-TX").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 2
        }
    }

    @Volatile
    private var targetHost: String = host.trim()

    @Volatile
    private var targetPort: Int = port

    @Volatile
    private var closed: Boolean = false

    // Доступ к сокету и кэшу адреса происходит только из потока executor-а.
    private var socket: DatagramSocket? = null
    private var cachedAddress: InetAddress? = null
    private var cachedAddressHost: String? = null

    val packetsSent: AtomicLong = AtomicLong(0L)
    val packetsDropped: AtomicLong = AtomicLong(0L)
    val bytesSent: AtomicLong = AtomicLong(0L)
    val sendErrors: AtomicLong = AtomicLong(0L)

    val host: String
        get() = targetHost

    val port: Int
        get() = targetPort

    val isClosed: Boolean
        get() = closed

    /**
     * Меняет адрес назначения на лету. Уже стоящие в очереди пакеты отбрасываются,
     * чтобы старый адрес не получил мусор после переключения.
     */
    fun setTarget(host: String, port: Int = targetPort) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            Log.w(TAG, "setTarget: пустой адрес, отклонено")
            return
        }
        val validPort = if (port in 1..65535) port else DEFAULT_PORT
        targetHost = cleanHost
        targetPort = validPort
        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }
    }

    /** Ставит пакет в очередь на отправку. Не блокирует вызывающий поток. */
    fun send(message: String) {
        if (closed || message.isEmpty()) return

        var dropped = false
        synchronized(lock) {
            if (queue.size >= MAX_QUEUE) {
                queue.pollFirst()
                dropped = true
            }
            queue.addLast(message)
        }
        if (dropped) {
            packetsDropped.incrementAndGet()
        }
        scheduleDrain()
    }

    /** Атомарно (в рамках одного сообщения) отправляет несколько строк. */
    fun sendAll(messages: List<String>) {
        if (closed || messages.isEmpty()) return
        var dropped = false
        synchronized(lock) {
            for (message in messages) {
                if (message.isEmpty()) continue
                if (queue.size >= MAX_QUEUE) {
                    queue.pollFirst()
                    dropped = true
                }
                queue.addLast(message)
            }
        }
        if (dropped) {
            packetsDropped.incrementAndGet()
        }
        scheduleDrain()
    }

    fun pendingCount(): Int = synchronized(lock) { queue.size }

    fun clearQueue() {
        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }
    }

    /**
     * Ожидает, пока очередь будет отправлена.
     * Возвращает true, если все пакеты успели уйти за [timeoutMs].
     */
    fun flush(timeoutMs: Long = 300L): Boolean {
        if (closed) return false
        return try {
            val future = executor.submit { }
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (e: Exception) {
            Log.w(TAG, "flush: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * Останавливает отправитель. Вызывать из onDestroy/onStop.
     * Поток — daemon, поэтому даже при отмене он не удержит процесс.
     */
    fun close() {
        if (closed) return
        closed = true
        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }
        try {
            executor.execute { closeSocketInternal() }
        } catch (e: RejectedExecutionException) {
            closeSocketInternal()
        }
        executor.shutdown()
    }

    // ------------------------------------------------------------- internal --

    private fun scheduleDrain() {
        var needSchedule = false
        synchronized(lock) {
            if (!drainScheduled) {
                drainScheduled = true
                needSchedule = true
            }
        }
        if (!needSchedule) return

        try {
            executor.execute { drain() }
        } catch (e: RejectedExecutionException) {
            synchronized(lock) { drainScheduled = false }
        }
    }

    private fun drain() {
        while (true) {
            val message = synchronized(lock) {
                if (queue.isEmpty()) {
                    drainScheduled = false
                    null
                } else {
                    queue.pollFirst()
                }
            } ?: return

            transmit(message)
        }
    }

    private fun transmit(message: String) {
        if (closed) return

        val hostSnapshot = targetHost
        val portSnapshot = targetPort

        try {
            val address = resolve(hostSnapshot)
            val payload = message.toByteArray(StandardCharsets.UTF_8)
            val packet = DatagramPacket(payload, payload.size, address, portSnapshot)

            val sock = ensureSocket()
            sock.send(packet)

            packetsSent.incrementAndGet()
            bytesSent.addAndGet(payload.size.toLong())
        } catch (e: Exception) {
            sendErrors.incrementAndGet()
            Log.w(TAG, "Ошибка отправки в $hostSnapshot:$portSnapshot — ${e.message}")
            closeSocketInternal()
        }
    }

    private fun resolve(host: String): InetAddress {
        val cached = cachedAddress
        if (cached != null && cachedAddressHost == host) {
            return cached
        }
        val resolved = InetAddress.getByName(host)
        cachedAddress = resolved
        cachedAddressHost = host
        return resolved
    }

    private fun ensureSocket(): DatagramSocket {
        val existing = socket
        if (existing != null && !existing.isClosed) {
            return existing
        }
        val created = DatagramSocket()
        try {
            created.sendBufferSize = SEND_BUFFER_SIZE
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось выставить SO_SNDBUF: ${e.message}")
        }
        try {
            created.broadcast = false
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось выставить broadcast: ${e.message}")
        }
        socket = created
        return created
    }

    private fun closeSocketInternal() {
        val current = socket
        socket = null
        if (current != null) {
            try {
                current.close()
            } catch (e: Exception) {
                Log.w(TAG, "Ошибка закрытия сокета: ${e.message}")
            }
        }
    }
}
