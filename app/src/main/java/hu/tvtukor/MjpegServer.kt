package hu.tvtukor

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

private val ISO = Charsets.ISO_8859_1

private const val STREAM_PAGE = """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>TV Tukor</title>
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#i{position:absolute;left:0;top:0}</style>
</head><body><img id="i" src="/stream">
<script>
var i=document.getElementById('i');
function fit(){var W=window.innerWidth,H=window.innerHeight;var w=Math.min(W,H*16/9);var h=w*9/16;
i.style.width=Math.round(w)+'px';i.style.height=Math.round(h)+'px';
i.style.left=Math.round((W-w)/2)+'px';i.style.top=Math.round((H-h)/2)+'px';}
fit();setInterval(fit,1000);window.onresize=fit;
</script></body></html>"""

private const val POLL_PAGE = """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>TV Tukor</title>
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#i{position:absolute;left:0;top:0}</style>
</head><body><img id="i">
<script>
var i=document.getElementById('i');
function fit(){var W=window.innerWidth,H=window.innerHeight;var w=Math.min(W,H*16/9);var h=w*9/16;
i.style.width=Math.round(w)+'px';i.style.height=Math.round(h)+'px';
i.style.left=Math.round((W-w)/2)+'px';i.style.top=Math.round((H-h)/2)+'px';}
function next(){i.src='/snapshot.jpg?t='+new Date().getTime();}
i.onload=function(){next();};
i.onerror=function(){setTimeout(next,300);};
fit();next();
window.onresize=fit;setInterval(fit,1000);
</script></body></html>"""

/** Egyszerű HTTP-szerver: / (MJPEG oldal), /p (képkocka-lekérdezős oldal), /stream, /snapshot.jpg */
class MjpegServer(
    private val port: Int,
    private val frames: FrameBuffer,
    private val onCycle: ((busyMs: Long, sendMs: Long, waitedMs: Long) -> Unit)? = null
) {

    private val pool = Executors.newCachedThreadPool()
    private val clients = HashSet<Socket>()
    private val lastSeqByIp = ConcurrentHashMap<String, Long>()
    private val lastDoneNs = ConcurrentHashMap<String, Long>()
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
        val copy = synchronized(clients) { ArrayList(clients) }
        for (c in copy) {
            try { c.close() } catch (e: Exception) { }
        }
        pool.shutdownNow()
    }

    private fun handle(s: Socket) {
        synchronized(clients) { clients.add(s) }
        try {
            s.tcpNoDelay = true
            s.sendBufferSize = 32 * 1024 // kis puffer: nem gyűlnek fel régi képkockák
            s.soTimeout = 10000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), ISO))
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            s.soTimeout = 0
            val path = (requestLine.split(" ").getOrNull(1) ?: "/").substringBefore('?')
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            when (path) {
                "/", "/p" -> sendBytes(out, "200 OK", "text/html; charset=utf-8", POLL_PAGE.toByteArray(Charsets.UTF_8))
                "/m" -> sendBytes(out, "200 OK", "text/html; charset=utf-8", STREAM_PAGE.toByteArray(Charsets.UTF_8))
                "/stream" -> sendStream(out)
                "/snapshot.jpg" -> {
                    val reqNs = System.nanoTime()
                    val ip = s.inetAddress?.hostAddress ?: "x"
                    val prevDone = lastDoneNs[ip]
                    val last = lastSeqByIp[ip] ?: 0L
                    val (d, sq) = frames.await(last, 1000)
                    val gotNs = System.nanoTime()
                    if (d == null) {
                        sendBytes(out, "503 Service Unavailable", "text/plain", "Nincs kep".toByteArray())
                    } else {
                        lastSeqByIp[ip] = sq
                        sendBytes(out, "200 OK", "image/jpeg", d)
                        val doneNs = System.nanoTime()
                        lastDoneNs[ip] = doneNs
                        if (prevDone != null) {
                            onCycle?.invoke((reqNs - prevDone) / 1_000_000, (doneNs - gotNs) / 1_000_000, (gotNs - reqNs) / 1_000_000)
                        }
                    }
                }
                else -> sendBytes(out, "404 Not Found", "text/plain", "404".toByteArray())
            }
        } catch (e: Exception) {
            // a kliens lecsatlakozott
        } finally {
            synchronized(clients) { clients.remove(s) }
            try { s.close() } catch (e: Exception) { }
        }
    }

    private fun sendBytes(out: OutputStream, status: String, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(ISO))
        out.write(body)
        out.flush()
    }

    private fun sendStream(out: OutputStream) {
        val head = "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
            "Cache-Control: no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(ISO))
        out.flush()
        var lastSeq = 0L
        while (running) {
            val (data, seq) = frames.await(lastSeq, 1000)
            if (data == null) continue
            lastSeq = seq
            val partHead = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${data.size}\r\n\r\n"
            out.write(partHead.toByteArray(ISO))
            out.write(data)
            out.write("\r\n".toByteArray(ISO))
            out.flush()
        }
    }
}

/** A telefon helyi (wifi) IPv4-címe, vagy null, ha nincs. */
fun localIpAddress(): String? {
    try {
        val candidates = ArrayList<Pair<String, String>>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nif in ifaces.toList()) {
            if (!nif.isUp || nif.isLoopback) continue
            for (addr in nif.inetAddresses.toList()) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    candidates.add(Pair(nif.name, addr.hostAddress ?: ""))
                }
            }
        }
        return candidates.firstOrNull { it.first.startsWith("wlan") && it.second.isNotEmpty() }?.second
            ?: candidates.firstOrNull { it.second.startsWith("192.168.") || it.second.startsWith("10.") || it.second.startsWith("172.") }?.second
            ?: candidates.firstOrNull { it.second.isNotEmpty() }?.second
    } catch (e: Exception) {
        return null
    }
}
