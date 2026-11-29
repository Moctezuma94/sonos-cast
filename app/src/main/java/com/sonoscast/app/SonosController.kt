package com.sonoscast.app

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

data class SoapResult(val ok: Boolean, val body: String)

enum class UriMode(val label: String, private val scheme: String) {
    HTTP_WAV("Modo 1: HTTP WAV", "http"),
    RADIO_WAV("Modo 2: Radio WAV", "x-rincon-mp3radio");

    fun url(phoneIp: String) = "$scheme://$phoneIp:8090/stream.wav"
}

/** All functions block; call from a background thread. */
object SonosController {
    private const val TAG = "SonosCast"
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"
    private const val AVT_PATH = "/MediaRenderer/AVTransport/Control"
    private const val RC_PATH = "/MediaRenderer/RenderingControl/Control"

    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun soap(ip: String, path: String, service: String, action: String, args: List<Pair<String, String>>): SoapResult {
        return try {
            val argXml = args.joinToString("") { "<${it.first}>${esc(it.second)}</${it.first}>" }
            val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
                "<u:$action xmlns:u=\"$service\">$argXml</u:$action></s:Body></s:Envelope>"
            val c = URL("http://$ip:1400$path").openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 4000
                c.readTimeout = 6000
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                c.setRequestProperty("SOAPACTION", "\"$service#$action\"")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                val ok = code in 200..299
                if (!ok) Log.d(TAG, "SOAP $action @ $ip failed ($code): $text")
                SoapResult(ok, text)
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            Log.d(TAG, "SOAP $action @ $ip exception: $e")
            SoapResult(false, e.toString())
        }
    }

    private fun avt(ip: String, action: String, args: List<Pair<String, String>>) = soap(ip, AVT_PATH, AVT, action, args)

    fun setUri(ip: String, uri: String, meta: String) =
        avt(ip, "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURI" to uri, "CurrentURIMetaData" to meta))

    fun play(ip: String) = avt(ip, "Play", listOf("InstanceID" to "0", "Speed" to "1"))
    fun stop(ip: String) = avt(ip, "Stop", listOf("InstanceID" to "0"))
    fun standalone(ip: String) = avt(ip, "BecomeCoordinatorOfStandaloneGroup", listOf("InstanceID" to "0"))

    fun getVolume(ip: String): Int? {
        val r = soap(ip, RC_PATH, RC, "GetVolume", listOf("InstanceID" to "0", "Channel" to "Master"))
        if (!r.ok) return null
        return Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(r.body)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun setVolume(ip: String, vol: Int) = soap(
        ip, RC_PATH, RC, "SetVolume",
        listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to vol.coerceIn(0, 100).toString())
    )

    private fun didl(url: String): String {
        val u = esc(url)
        return "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            "xmlns:r=\"urn:schemas-rinconnetworks-com:metadata-1-0/\" " +
            "xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\">" +
            "<item id=\"-1\" parentID=\"-1\" restricted=\"true\">" +
            "<dc:title>Android Audio</dc:title>" +
            "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
            "<res protocolInfo=\"http-get:*:audio/wav:*\">$u</res>" +
            "<desc id=\"cdudn\" nameSpace=\"urn:schemas-rinconnetworks-com:metadata-1-0/\">SA_RINCON65031_</desc>" +
            "</item></DIDL-Lite>"
    }

    fun getTransportState(ip: String): String? {
        val r = avt(ip, "GetTransportInfo", listOf("InstanceID" to "0"))
        if (!r.ok) return null
        return Regex("<CurrentTransportState>([^<]*)</CurrentTransportState>").find(r.body)?.groupValues?.get(1)
    }

    fun restartStream(coordIp: String, streamUrl: String): SoapResult {
        val r = setUri(coordIp, streamUrl, didl(streamUrl))
        return if (r.ok) play(coordIp) else r
    }

    fun startCast(devices: List<SonosDevice>, streamUrl: String): SoapResult {
        if (devices.isEmpty()) return SoapResult(false, "sin bocinas")
        val coord = devices[0]
        devices.forEach { standalone(it.ip) }
        val r = setUri(coord.ip, streamUrl, didl(streamUrl))
        if (!r.ok) return r
        val p = play(coord.ip)
        if (!p.ok) return p
        for (d in devices.drop(1)) {
            val j = setUri(d.ip, "x-rincon:" + coord.uuid, "")
            if (!j.ok) Log.d(TAG, "join failed for ${d.name}: ${j.body}")
        }
        return SoapResult(true, "")
    }

    fun stopCast(devices: List<SonosDevice>) {
        if (devices.isEmpty()) return
        stop(devices[0].ip)
        devices.drop(1).forEach { standalone(it.ip) }
    }
}
