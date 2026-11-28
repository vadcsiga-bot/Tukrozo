package hu.tvtukor

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger


private const val HLS_PAGE = """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>TV Tukor</title>
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden;color:#999;font-family:sans-serif}
video{position:absolute;left:0;top:0;width:100%;height:100%;background:#000}
#m{position:absolute;left:20px;bottom:20px;font-size:22px}</style>
</head><body><video id="v" autoplay></video><div id="m">Var a videora...</div>
<script>
var v=document.getElementById('v');var m=document.getElementById('m');
function start(){var x=new XMLHttpRequest();x.open('GET','/hls/index.m3u8?t='+new Date().getTime());
x.onload=function(){if(x.status==200){v.src='/hls/index.m3u8';v.play();m.style.display='none';}else{setTimeout(start,500);}};
x.onerror=function(){setTimeout(start,1000);};x.send();}
v.onerror=function(){m.style.display='block';m.innerHTML='A bongeszo nem tudja lejatszani a videot. Probald a /  cimet (kepes mod).';};
start();
</script></body></html>"""

/** Az utolsó néhány másodpercet HLS-szeletekben (kulcskockánként egy) tárolja. */
class HlsSegmenter(private val keep: Int = 6) {
    class Segment(val seq: Long, val data: ByteArray, val durationSec: Double)

    private val lock = Any()
    private val segments = ArrayList<Segment>()
    private var nextSeq = 0L
    private var cur = ByteArrayOutputStream()
    private var curStartNs = 0L
    private var started = false

    fun push(chunk: ByteArray, key: Boolean) {
        synchronized(lock) {
            if (key) {
                val now = System.nanoTime()
                if (started && cur.size() > 0) {
                    segments.add(Segment(nextSeq++, cur.toByteArray(), (now - curStartNs) / 1e9))
                    while (segments.size > keep) segments.removeAt(0)
                }
                cur = ByteArrayOutputStream(256 * 1024)
                curStartNs = now
                started = true
            }
            if (started) cur.write(chunk)
        }
    }

    fun playlist(): String? {
        synchronized(lock) {
            val list = segments.takeLast(4)
            if (list.size < 2) return null
            var maxDur = 1.0
            for (s in list) if (s.durationSec > maxDur) maxDur = s.durationSec
            val sb = StringBuilder()
            sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
            sb.append("#EXT-X-TARGETDURATION:").append(Math.ceil(maxDur).toInt()).append("\n")
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(list.first().seq).append("\n")
            for (s in list) {
                sb.append("#EXTINF:").append(String.format(Locale.US, "%.3f", s.durationSec)).append(",\n")
                sb.append("seg").append(s.seq).append(".ts\n")
            }
            return sb.toString()
        }
    }

    fun segment(seq: Long): ByteArray? {
        synchronized(lock) {
            for (s in segments) if (s.seq == seq) return s.data
            return null
        }
    }
}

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
    private val hls: HlsSegmenter? = null,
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

    private fun sendBytes(out: java.io.OutputStream, status: String, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-cache\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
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

            if (path == "/h") {
                sendBytes(out, "200 OK", "text/html; charset=utf-8", HLS_PAGE.toByteArray(Charsets.UTF_8))
                return
            }
            if (path == "/hls/index.m3u8") {
                val pl = hls?.playlist()
                if (pl == null) sendBytes(out, "404 Not Found", "text/plain", "nincs meg".toByteArray())
                else sendBytes(out, "200 OK", "application/vnd.apple.mpegurl", pl.toByteArray(Charsets.UTF_8))
                return
            }
            if (path.startsWith("/hls/seg") && path.endsWith(".ts")) {
                val seq = path.substring(8, path.length - 3).toLongOrNull()
                val data = if (seq != null) hls?.segment(seq) else null
                if (data == null) sendBytes(out, "404 Not Found", "text/plain", "nincs".toByteArray())
                else sendBytes(out, "200 OK", "video/mp2t", data)
                return
            }
            if (!path.startsWith("/live.")) {
                sendBytes(out, "404 Not Found", "text/plain", "404".toByteArray())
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
