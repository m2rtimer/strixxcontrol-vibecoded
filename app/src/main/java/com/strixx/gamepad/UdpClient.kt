package com.strixx.gamepad

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Отправка пакетов протокола на ПК.
 *
 * Транспорт выбирается автоматически по адресу:
 *  - 127.0.0.1 / localhost — TCP (USB через "adb reverse tcp:5555 tcp:5555"),
 *    с отключённым алгоритмом Нейгла (tcpNoDelay = true), кадры разделяются '\n';
 *  - любой другой IP (192.168.x.x) — UDP.
 *
 * Все сетевые операции выполняются в одном фоновом потоке (ExecutorService),
 * поэтому send() безопасен с UI-потока.
 */
class UdpClient(
    host: String = DEFAULT_HOST,
    port: Int = DEFAULT_PORT
) {

    companion object {
        const val DEFAULT_HOST: String = "127.0.0.1"
        const val DEFAULT_PORT: Int = 5555
        const val MAX_QUEUE: Int = 512

        private const val TAG = "UdpClient"
        private const val TCP_CONNECT_TIMEOUT_MS = 500
        private const val DISCOVER_TIMEOUT_MS = 1500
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

    private val mainHandler: Handler = Handler(Looper.getMainLooper())

    @Volatile
    private var targetHost: String = host.trim()

    @Volatile
    private var targetPort: Int = port

    @Volatile
    private var closed: Boolean = false

    // --- доступ только из потока executor-а ---

    private var tcpSocket: Socket? = null
    private var tcpWriter: PrintWriter? = null
    private var tcpHost: String? = null
    private var tcpPort: Int = -1

    private var udpSocket: DatagramSocket? = null

    val host: String
        get() = targetHost

    val port: Int
        get() = targetPort

    val isClosed: Boolean
        get() = closed

    // ------------------------------------------------------- публичные методы --

    /** Устанавливает адрес назначения (совместимо с setTarget). */
    fun connect(ip: String, port: Int = DEFAULT_PORT) {
        setTarget(ip, port)
    }

    /** Меняет адрес назначения; сокеты пересоздаются в фоновом потоке. */
    fun setTarget(host: String, port: Int = targetPort) {
        val clean = host.trim()
        if (clean.isEmpty()) {
            Log.w(TAG, "setTarget: пустой адрес")
            return
        }
        val validPort = if (port in 1..65535) port else DEFAULT_PORT

        targetHost = clean
        targetPort = validPort

        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }

        try {
            executor.execute { closeTransportsInternal() }
        } catch (e: RejectedExecutionException) {
            closeTransportsInternal()
        }

        Log.d(TAG, "setTarget: $clean:$validPort")
    }

    /** Ставит пакет в очередь отправки. Не блокирует вызывающий поток. */
    fun send(message: String) {
        if (closed || message.isEmpty()) return

        synchronized(lock) {
            if (queue.size >= MAX_QUEUE) {
                queue.pollFirst()
            }
            queue.addLast(message)
        }
        scheduleDrain()
    }

    /** Останавливает отправитель (вызывать в onDestroy). */
    fun close() {
        if (closed) return
        closed = true

        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }

        try {
            executor.execute { closeTransportsInternal() }
        } catch (e: RejectedExecutionException) {
            closeTransportsInternal()
        }
        executor.shutdown()
    }

    // -------------------------------------------------------------- discovery --

    /**
     * Ищет ПК в локальной сети: шлёт UDP Broadcast "DISCOVER_STRIXX" на
     * 255.255.255.255:5555, ждёт ответ "STRIXX_SERVER:<Имя>" и возвращает IP.
     * Блокирующий вызов — вызывать не из UI-потока.
     */
    fun discoverServer(timeoutMs: Long): String? {
        val found = blockingDiscover(timeoutMs)
        return found?.first
    }

    /**
     * Асинхронный поиск ПК: результат приходит в главный поток.
     * onFound вызывается ТОЛЬКО при успехе.
     */
    fun discoverServer(onFound: (ip: String, name: String) -> Unit) {
        val worker = Thread {
            val found = blockingDiscover(DISCOVER_TIMEOUT_MS.toLong())
            if (found != null) {
                mainHandler.post {
                    try {
                        onFound(found.first, found.second)
                    } catch (e: Exception) {
                        Log.w(TAG, "onFound: ${e.message}")
                    }
                }
            }
        }
        worker.isDaemon = true
        worker.name = "UdpClient-Discover"
        worker.start()
    }

    private fun blockingDiscover(timeoutMs: Long): Pair<String, String>? {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.broadcast = true
            socket.soTimeout = 200

            val payload = "DISCOVER_STRIXX".toByteArray(Charsets.UTF_8)
            val broadcast = InetAddress.getByName("255.255.255.255")
            val request = DatagramPacket(payload, payload.size, broadcast, DEFAULT_PORT)
            socket.send(request)

            val buffer = ByteArray(1024)
            val deadline = System.currentTimeMillis() + timeoutMs

            while (System.currentTimeMillis() < deadline) {
                val response = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(response)
                } catch (e: SocketTimeoutException) {
                    continue
                }

                val len = response.length
                if (len <= 0) continue

                val text = String(response.data, 0, len, Charsets.UTF_8).trim()
                if (text.startsWith("STRIXX_SERVER:")) {
                    val name = text.substring("STRIXX_SERVER:".length).trim()
                    val ip = response.address?.hostAddress
                    if (!ip.isNullOrBlank()) {
                        return Pair(ip, if (name.isEmpty()) ip else name)
                    }
                }
            }
            return null
        } catch (e: Exception) {
            Log.w(TAG, "discover: ${e.message}")
            return null
        } finally {
            try {
                socket?.close()
            } catch (e: Exception) {
                // Игнорируем.
            }
        }
    }

    // -------------------------------------------------------------- internal --

    private fun scheduleDrain() {
        var need = false
        synchronized(lock) {
            if (!drainScheduled) {
                drainScheduled = true
                need = true
            }
        }
        if (!need) return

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
            if (isLocalHost(hostSnapshot)) {
                transmitTcp(message, hostSnapshot, portSnapshot)
            } else {
                transmitUdp(message, hostSnapshot, portSnapshot)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ошибка отправки $hostSnapshot:$portSnapshot — ${e.message}")
            closeTransportsInternal()
        }
    }

    private fun isLocalHost(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "127.0.0.1" || h == "localhost" || h == "::1" || h.startsWith("127.")
    }

    private fun transmitTcp(message: String, hostSnapshot: String, portSnapshot: Int) {
        val writer = ensureTcpWriter(hostSnapshot, portSnapshot)
        writer.print(message)
        writer.print("\n")
        writer.flush()

        if (writer.checkError()) {
            throw IllegalStateException("PrintWriter checkError")
        }
    }

    private fun ensureTcpWriter(hostSnapshot: String, portSnapshot: Int): PrintWriter {
        val existing = tcpWriter
        val existingSocket = tcpSocket

        if (existing != null && existingSocket != null &&
            existingSocket.isConnected && !existingSocket.isClosed &&
            tcpHost == hostSnapshot && tcpPort == portSnapshot
        ) {
            return existing
        }

        closeTcpInternal()

        val socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(hostSnapshot, portSnapshot), TCP_CONNECT_TIMEOUT_MS)
        socket.tcpNoDelay = true

        val writer = PrintWriter(
            OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8),
            false
        )

        tcpSocket = socket
        tcpWriter = writer
        tcpHost = hostSnapshot
        tcpPort = portSnapshot

        Log.d(TAG, "TCP connected: $hostSnapshot:$portSnapshot")
        return writer
    }

    private fun transmitUdp(message: String, hostSnapshot: String, portSnapshot: Int) {
        val socket = ensureUdpSocket()
        val data = message.toByteArray(Charsets.UTF_8)
        val address = InetAddress.getByName(hostSnapshot)
        val packet = DatagramPacket(data, data.size, address, portSnapshot)
        socket.send(packet)
    }

    private fun ensureUdpSocket(): DatagramSocket {
        val existing = udpSocket
        if (existing != null && !existing.isClosed) {
            return existing
        }
        val created = DatagramSocket()
        created.broadcast = false
        udpSocket = created
        return created
    }

    private fun closeTcpInternal() {
        val writer = tcpWriter
        tcpWriter = null
        if (writer != null) {
            try {
                writer.flush()
                writer.close()
            } catch (e: Exception) {
                // Игнорируем.
            }
        }

        val socket = tcpSocket
        tcpSocket = null
        if (socket != null) {
            try {
                socket.close()
            } catch (e: Exception) {
                Log.w(TAG, "Ошибка закрытия TCP: ${e.message}")
            }
        }

        tcpHost = null
        tcpPort = -1
    }

    private fun closeUdpInternal() {
        val socket = udpSocket
        udpSocket = null
        if (socket != null) {
            try {
                socket.close()
            } catch (e: Exception) {
                Log.w(TAG, "Ошибка закрытия UDP: ${e.message}")
            }
        }
    }

    private fun closeTransportsInternal() {
        closeTcpInternal()
        closeUdpInternal()
    }
}
