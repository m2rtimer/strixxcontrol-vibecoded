package com.strixx.gamepad

import android.util.Log
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Неблокирующий отправитель пакетов протокола.
 *
 * Автоматически выбирает транспорт по адресу назначения:
 *  - 127.0.0.1 / localhost / 127.x.x.x  ->  TCP (USB через "adb reverse tcp:5555 tcp:5555"),
 *    Socket#setTcpNoDelay(true), кадры разделяются '\n';
 *  - любой другой IP (192.168.x.x и т.п.) -> UDP (Wi-Fi).
 *
 * Все операции ввода-вывода выполняются в одном фоновом потоке (ExecutorService),
 * поэтому вызовы [send] безопасны с UI-потока: NetworkOnMainThreadException невозможен.
 *
 * Особенности:
 *  - очередь пакетов ограничена [MAX_QUEUE]; при переполнении выбрасывается самый старый
 *    пакет, а не самый свежий (для управления в реальном времени важнее актуальность);
 *  - задачи-дренажеры объединяются (coalescing), при 100+ пакетах/с накладные расходы малы;
 *  - UDP-сокет и TCP-соединение создаются лениво в фоновом потоке и пересоздаются
 *    автоматически после ошибки;
 *  - адрес назначения кэшируется (DNS не дёргается на каждый пакет) и может быть
 *    изменён на лету из UI через [setTarget].
 */
class UdpClient(
    host: String = DEFAULT_HOST,
    port: Int = DEFAULT_PORT
) {

    /** Транспорт доставки команд. */
    enum class Transport {
        UDP,
        TCP
    }

    companion object {
        const val DEFAULT_HOST: String = "127.0.0.1"
        const val DEFAULT_PORT: Int = 5555
        const val MAX_QUEUE: Int = 256

        private const val SEND_BUFFER_SIZE: Int = 1 shl 16
        private const val TCP_CONNECT_TIMEOUT_MS: Int = 400
        private const val TAG: String = "UdpClient"

        /** true, если адрес указывает на локальный хост (USB через adb reverse). */
        fun isLocalHost(host: String): Boolean {
            val h = host.trim().lowercase()
            if (h.isEmpty()) return false
            if (h == "localhost") return true
            if (h == "::1" || h == "[::1]") return true
            return h.startsWith("127.")
        }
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
    private var targetTransport: Transport =
        if (isLocalHost(host)) Transport.TCP else Transport.UDP

    @Volatile
    private var closed: Boolean = false

    // --- доступ только из потока executor-а ---

    private var udpSocket: DatagramSocket? = null
    private var cachedAddress: InetAddress? = null
    private var cachedAddressHost: String? = null

    private var tcpSocket: Socket? = null
    private var tcpOutput: OutputStream? = null
    private var tcpConnectedHost: String? = null
    private var tcpConnectedPort: Int = -1

    val packetsSent: AtomicLong = AtomicLong(0L)
    val packetsDropped: AtomicLong = AtomicLong(0L)
    val bytesSent: AtomicLong = AtomicLong(0L)
    val sendErrors: AtomicLong = AtomicLong(0L)

    val host: String
        get() = targetHost

    val port: Int
        get() = targetPort

    val transport: Transport
        get() = targetTransport

    val isClosed: Boolean
        get() = closed

    /**
     * Меняет адрес назначения на лету. Уже стоящие в очереди пакеты отбрасываются,
     * активное соединение закрывается, транспорт (UDP/TCP) пересчитывается по адресу.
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
        targetTransport = if (isLocalHost(cleanHost)) Transport.TCP else Transport.UDP

        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }

        try {
            executor.execute { closeTransportInternal() }
        } catch (e: RejectedExecutionException) {
            closeTransportInternal()
        }

        Log.d(
            TAG,
            "setTarget: " + cleanHost + ":" + validPort + " via " + targetTransport.name
        )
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

    /** Пачкой ставит несколько строк в очередь (в рамках одного сообщения). */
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
            executor.execute { closeTransportInternal() }
        } catch (e: RejectedExecutionException) {
            closeTransportInternal()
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
        val transportSnapshot = targetTransport

        try {
            when (transportSnapshot) {
                Transport.TCP -> transmitTcp(message, hostSnapshot, portSnapshot)
                Transport.UDP -> transmitUdp(message, hostSnapshot, portSnapshot)
            }
        } catch (e: Exception) {
            sendErrors.incrementAndGet()
            Log.w(
                TAG,
                "Ошибка отправки " + transportSnapshot.name + " в " +
                    hostSnapshot + ":" + portSnapshot + " — " + e.message
            )
            closeTransportInternal()
        }
    }

    private fun transmitUdp(message: String, hostSnapshot: String, portSnapshot: Int) {
        val address = resolveUdp(hostSnapshot)
        val payload = message.toByteArray(StandardCharsets.UTF_8)
        val packet = DatagramPacket(payload, payload.size, address, portSnapshot)

        val sock = ensureUdpSocket()
        sock.send(packet)

        packetsSent.incrementAndGet()
        bytesSent.addAndGet(payload.size.toLong())
    }

    private fun transmitTcp(message: String, hostSnapshot: String, portSnapshot: Int) {
        val out = ensureTcpOutput(hostSnapshot, portSnapshot)
        val payload = (message + "\n").toByteArray(StandardCharsets.UTF_8)
        out.write(payload)
        out.flush()

        packetsSent.incrementAndGet()
        bytesSent.addAndGet(payload.size.toLong())
    }

    private fun resolveUdp(host: String): InetAddress {
        val cached = cachedAddress
        if (cached != null && cachedAddressHost == host) {
            return cached
        }
        val resolved = InetAddress.getByName(host)
        cachedAddress = resolved
        cachedAddressHost = host
        return resolved
    }

    private fun ensureUdpSocket(): DatagramSocket {
        val existing = udpSocket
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
        udpSocket = created
        return created
    }

    private fun ensureTcpOutput(host: String, port: Int): OutputStream {
        val existing = tcpSocket
        if (existing != null && existing.isConnected && !existing.isClosed &&
            tcpConnectedHost == host && tcpConnectedPort == port
        ) {
            val out = tcpOutput
            if (out != null) return out
        }

        closeTcpInternal()

        val sock = Socket()
        sock.tcpNoDelay = true
        sock.keepAlive = true
        sock.connect(InetSocketAddress(host, port), TCP_CONNECT_TIMEOUT_MS)
        sock.tcpNoDelay = true

        try {
            sock.sendBufferSize = SEND_BUFFER_SIZE
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось выставить TCP SO_SNDBUF: ${e.message}")
        }

        val out = sock.getOutputStream()
        tcpSocket = sock
        tcpOutput = out
        tcpConnectedHost = host
        tcpConnectedPort = port

        Log.d(TAG, "TCP connected: $host:$port (tcpNoDelay=true)")
        return out
    }

    private fun closeTcpInternal() {
        val currentOut = tcpOutput
        tcpOutput = null
        if (currentOut != null) {
            try {
                currentOut.flush()
            } catch (e: Exception) {
                // Игнорируем: соединение уже может быть разорвано.
            }
            try {
                currentOut.close()
            } catch (e: Exception) {
                // Игнорируем.
            }
        }

        val currentSocket = tcpSocket
        tcpSocket = null
        if (currentSocket != null) {
            try {
                currentSocket.close()
            } catch (e: Exception) {
                Log.w(TAG, "Ошибка закрытия TCP: ${e.message}")
            }
        }

        tcpConnectedHost = null
        tcpConnectedPort = -1
    }

    private fun closeUdpInternal() {
        val current = udpSocket
        udpSocket = null
        cachedAddress = null
        cachedAddressHost = null
        if (current != null) {
            try {
                current.close()
            } catch (e: Exception) {
                Log.w(TAG, "Ошибка закрытия UDP: ${e.message}")
            }
        }
    }

    private fun closeTransportInternal() {
        closeTcpInternal()
        closeUdpInternal()
    }
}
