package com.sonoscast.app

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

data class SonosDevice(val name: String, val model: String, val uuid: String, val ip: String)

object SonosDiscovery {
    private const val TAG = "SonosCast"

    suspend fun discover(ctx: Context): List<SonosDevice> = withContext(Dispatchers.IO) {
        val locations = linkedSetOf<String>()
        var lock: WifiManager.MulticastLock? = null
        try {
            val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            lock = wifi.createMulticastLock("sonoscast").apply {
                setReferenceCounted(false)
                acquire()
            }
            val msg = ("M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n").toByteArray()
            DatagramSocket().use { s ->
                s.soTimeout = 300
                val pkt = DatagramPacket(msg, msg.size, InetAddress.getByName("239.255.255.250"), 1900)
                val end = System.currentTimeMillis() + 3000
                var sent = 0
                var nextSend = 0L
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < end) {
                    if (sent < 3 && System.currentTimeMillis() >= nextSend) {
                        try { s.send(pkt) } catch (e: Exception) { Log.d(TAG, "ssdp send: $e") }
                        sent++
                        nextSend = System.currentTimeMillis() + 900
                    }
                    try {
                        val rp = DatagramPacket(buf, buf.size)
                        s.receive(rp)
                        val text = String(rp.data, 0, rp.length)
                        text.lines().firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()?.let { locations.add(it) }
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "discovery error: $e")
        } finally {
            try { lock?.release() } catch (_: Exception) {}
        }
        Log.d(TAG, "locations: $locations")
        val found = try {
            coroutineScope { locations.map { loc -> async { fetch(loc) } }.awaitAll() }
        } catch (e: Exception) {
            Log.d(TAG, "fetch error: $e")
            emptyList()
        }
        found.filterNotNull().distinctBy { it.uuid }.sortedBy { it.name.lowercase() }
    }

    suspend fun fetchByIp(ip: String): SonosDevice? = withContext(Dispatchers.IO) {
        fetch("http://$ip:1400/xml/device_description.xml")
    }

    private fun fetch(location: String): SonosDevice? {
        return try {
            val url = URL(location)
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 3000
            c.readTimeout = 3000
            val xml = try {
                c.inputStream.bufferedReader().use { it.readText() }
            } finally {
                c.disconnect()
            }
            parse(xml, url.host)
        } catch (e: Exception) {
            Log.d(TAG, "fetch $location failed: $e")
            null
        }
    }

    private fun parse(xml: String, host: String): SonosDevice? {
        return try {
            val p = Xml.newPullParser()
            p.setInput(StringReader(xml))
            var name: String? = null
            var model: String? = null
            var udn: String? = null
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    when (p.name) {
                        "roomName" -> { val t = p.nextText(); if (name == null) name = t }
                        "modelName" -> { val t = p.nextText(); if (model == null) model = t }
                        "UDN" -> { val t = p.nextText(); if (udn == null) udn = t }
                    }
                }
                ev = p.next()
            }
            val id = udn?.removePrefix("uuid:")?.trim() ?: return null
            SonosDevice(name?.trim().takeUnless { it.isNullOrEmpty() } ?: model ?: host, model ?: "Sonos", id, host)
        } catch (e: Exception) {
            Log.d(TAG, "parse error: $e")
            null
        }
    }
}
