package hu.tvtukor

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A TS adatokat szétosztja a csatlakozott kliensek (a tévé) között. Ha egy kliens lemarad, eldobja a régi adatot. */
class TsBroadcaster {
    class Client {
        val queue = LinkedBlockingQueue<ByteArray>()
        val queuedBytes = AtomicInteger(0)
        @Volatile var synced = false
    }

    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile var onNeedKey: (() -> Unit)? = null
    @Volatile var onClientConnected: (() -> Unit)? = null

    private val maxQueueBytes = 1_000_000

    fun add(): Client {
        val c = Client()
        clients.add(c)
        onClientConnected?.invoke()
        onNeedKey?.invoke()
        return c
    }

    fun remove(c: Client) {
        clients.remove(c)
    }

    fun push(chunk: ByteArray, key: Boolean) {
        for (c in clients) {
            if (!c.synced) {
                if (!key) continue
                c.synced = true
            }
            if (c.queuedBytes.get() > maxQueueBytes) {
                // a kliens lemaradt: eldobjuk a felgyülemlett adatot, és a következő kulcskockánál folytatjuk
                c.queue.clear()
                c.queuedBytes.set(0)
                if (key) {
                    c.synced = true
                } else {
                    c.synced = false
                    onNeedKey?.invoke()
                    continue
                }
            }
            c.queue.offer(chunk)
            c.queuedBytes.addAndGet(chunk.size)
        }
    }
}

/** Egyszerű HTTP-szerver, ami a /live.ts címen folyamatos MPEG-TS adatot ad. */
class TsServer(
    private val port: Int,
    private val broadcaster: TsBroadcaster,
    private val mime: String,
    private val log: (String) -> Unit = { }
) {
    private val pool = Executors.newCachedThreadPool()
    private val sockets = HashSet<Socket>()
    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null

    fun start() {
        running = true
        pool.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(port))
                serverSocket = ss
                if (!running) {
                    ss.close()
                    return@execute
                }
                while (running) {
                    val c = ss.accept()
                    pool.execute { handle(c) }
                }
            } catch (e: Exception) {
                // leállítás vagy foglalt port
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (e: Exception) { }
        val copy = synchronized(sockets) { ArrayList(sockets) }
        for (s in copy) {
            try { s.close() } catch (e: Exception) { }
        }
        pool.shutdownNow()
    }

    private fun handle(s: Socket) {
        synchronized(sockets) { sockets.add(s) }
        try {
            s.tcpNoDelay = true
            s.sendBufferSize = 128 * 1024
            s.soTimeout = 10000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            var userAgent = ""
            var range = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("User-Agent:", ignoreCase = true)) userAgent = line.substring(11).trim()
                if (line.startsWith("Range:", ignoreCase = true)) range = line.substring(6).trim()
            }
            log("TV kérés: $requestLine | UA=${userAgent.take(40)} | Range=$range")
            s.soTimeout = 0
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val path = (parts.getOrNull(1) ?: "/").substringBefore('?')
            val out = s.getOutputStream()

            if (!path.startsWith("/live.")) {
                val body = "404"
                out.write(
                    ("HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
                        .toByteArray(Charsets.ISO_8859_1)
                )
                out.flush()
                return
            }

            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $mime\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n" +
                "transferMode.dlna.org: Streaming\r\n" +
                "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                "\r\n"
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            if (method.equals("HEAD", ignoreCase = true)) return

            val client = broadcaster.add()
            val startMs = System.currentTimeMillis()
            var sent = 0L
            try {
                while (running) {
                    val chunk = client.queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    client.queuedBytes.addAndGet(-chunk.size)
                    out.write(chunk)
                    sent += chunk.size
                }
            } finally {
                broadcaster.remove(client)
                log("Kapcsolat lezárva: ${sent / 1024} kB, ${(System.currentTimeMillis() - startMs) / 1000} mp")
            }
        } catch (e: Exception) {
            // a tévé lecsatlakozott
        } finally {
            synchronized(sockets) { sockets.remove(s) }
            try { s.close() } catch (e: Exception) { }
        }
    }
}
