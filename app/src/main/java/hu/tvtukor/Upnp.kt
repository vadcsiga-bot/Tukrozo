package hu.tvtukor

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL

data class Renderer(val name: String, val controlUrl: String, val serviceType: String)

object Upnp {

    private fun decodeXml(s: String): String =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")

    /** Hálózati lejátszók (tévék) keresése SSDP-vel. Háttérszálról hívandó. */
    fun discover(context: Context, timeoutMs: Int = 3500): List<Renderer> {
        val locations = LinkedHashSet<String>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("tvtukor")
        lock.setReferenceCounted(false)
        try {
            lock.acquire()
            val sock = DatagramSocket()
            try {
                sock.soTimeout = 500
                val group = InetAddress.getByName("239.255.255.250")
                val targets = listOf(
                    "urn:schemas-upnp-org:device:MediaRenderer:1",
                    "urn:schemas-upnp-org:service:AVTransport:1"
                )
                for (round in 0 until 2) {
                    for (st in targets) {
                        val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                            "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n"
                        val b = msg.toByteArray()
                        try {
                            sock.send(DatagramPacket(b, b.size, group, 1900))
                        } catch (e: Exception) {
                        }
                    }
                }
                val end = SystemClock.elapsedRealtime() + timeoutMs
                val buf = ByteArray(4096)
                while (SystemClock.elapsedRealtime() < end) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        sock.receive(p)
                        val text = String(p.data, 0, p.length, Charsets.ISO_8859_1)
                        for (line in text.split("\r\n")) {
                            if (line.startsWith("LOCATION:", ignoreCase = true)) {
                                locations.add(line.substring(9).trim())
                            }
                        }
                    } catch (e: SocketTimeoutException) {
                    }
                }
            } finally {
                sock.close()
            }
        } catch (e: Exception) {
        } finally {
            try { lock.release() } catch (e: Exception) { }
        }

        val result = ArrayList<Renderer>()
        for (loc in locations) {
            try {
                val r = describe(loc)
                if (r != null && result.none { it.controlUrl == r.controlUrl }) result.add(r)
            } catch (e: Exception) {
            }
        }
        return result
    }

    private fun httpGet(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 2000
        c.readTimeout = 3000
        try {
            if (c.responseCode != 200) return null
            return c.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            c.disconnect()
        }
    }

    private fun describe(location: String): Renderer? {
        val xml = httpGet(location) ?: return null
        val name = Regex("<friendlyName>(.*?)</friendlyName>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.get(1)?.trim() ?: "Ismeretlen eszköz"
        val base = Regex("<URLBase>(.*?)</URLBase>").find(xml)?.groupValues?.get(1)?.trim()
        val services = Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
        for (m in services) {
            val block = m.groupValues[1]
            val type = Regex("<serviceType>(.*?)</serviceType>").find(block)?.groupValues?.get(1)?.trim() ?: continue
            if (!type.contains("AVTransport")) continue
            val ctrl = Regex("<controlURL>(.*?)</controlURL>").find(block)?.groupValues?.get(1)?.trim() ?: continue
            val absolute = try {
                URI(if (!base.isNullOrEmpty()) base else location).resolve(ctrl).toString()
            } catch (e: Exception) {
                continue
            }
            return Renderer(decodeXml(name), absolute, type)
        }
        return null
    }

    /** Melyik helyi IP-cím látja a tévét (ezt kell megadni a tévének). */
    fun localIpFor(url: String): String? {
        return try {
            val host = URI(url).host
            val s = DatagramSocket()
            try {
                s.connect(InetAddress.getByName(host), 9)
                s.localAddress.hostAddress
            } finally {
                s.close()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** null = siker, különben a hiba szövege. */
    private fun soap(r: Renderer, action: String, args: String, readTimeoutMs: Int): String? {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"${r.serviceType}\">$args</u:$action></s:Body></s:Envelope>"
        val c = URL(r.controlUrl).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 3000
            c.readTimeout = readTimeoutMs
            c.doOutput = true
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            c.setRequestProperty("SOAPACTION", "\"${r.serviceType}#$action\"")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code in 200..299) return null
            val err = try {
                c.errorStream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
            } catch (e: Exception) {
                ""
            }
            val upnp = Regex("<errorCode>(\\d+)</errorCode>").find(err)?.groupValues?.get(1)
            return if (upnp != null) "UPnP hibakód $upnp" else "HTTP $code"
        } catch (e: Exception) {
            return e.message ?: "ismeretlen hiba"
        } finally {
            c.disconnect()
        }
    }

    fun setUri(r: Renderer, streamUrl: String, mime: String, hls: Boolean = false): String? {
        val protocolInfo = if (hls) "http-get:*:application/vnd.apple.mpegurl:*"
        else "http-get:*:$mime:DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>TV Tukor</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"$protocolInfo\">" +
            escapeXml(streamUrl) + "</res></item></DIDL-Lite>"
        val args = "<InstanceID>0</InstanceID><CurrentURI>${escapeXml(streamUrl)}</CurrentURI>" +
            "<CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>"
        return soap(r, "SetAVTransportURI", args, 25000)
    }

    fun play(r: Renderer): String? = soap(r, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>", 25000)

    fun stop(r: Renderer): String? = soap(r, "Stop", "<InstanceID>0</InstanceID>", 3000)

    fun isTimeout(err: String): Boolean = err.contains("timed out", ignoreCase = true) || err.contains("timeout", ignoreCase = true)
}
