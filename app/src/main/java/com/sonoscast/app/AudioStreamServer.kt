package com.sonoscast.app

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AudioStreamServer(private val port: Int = 8090) {
    private val tag = "SonosCast"
    @Volatile private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()

    val clientCount: Int get() = clients.size

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        thread(name = "stream-accept", isDaemon = true) {
            while (!ss.isClosed) {
                try {
                    val s = ss.accept()
                    thread(name = "stream-client", isDaemon = true) { Client(s).run() }
                } catch (e: IOException) {
                    if (!ss.isClosed) Log.d(tag, "accept error: $e")
                }
            }
        }
        // Reaper: a client whose write has been blocked >10 s (peer stopped reading) is closed,
        // which unblocks its thread and drops clientCount so the watchdog reconnects Sonos.
        thread(name = "stream-reaper", isDaemon = true) {
            while (!ss.isClosed) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                val now = System.currentTimeMillis()
                for (c in clients) if (now - c.lastWrite > 10_000) {
                    Log.d(tag, "closing stalled client")
                    clients.remove(c)
                    c.close()
                }
            }
        }
        Log.d(tag, "stream server listening on $port")
    }

    /** Broadcast PCM to all clients; drops oldest chunk of slow clients. */
    fun write(buf: ByteArray, len: Int) {
        if (clients.isEmpty()) return
        val chunk = buf.copyOf(len)
        for (c in clients) {
            if (!c.q.offer(chunk)) {
                c.q.poll()
                c.q.offer(chunk)
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        clients.forEach { it.close() }
        clients.clear()
    }

    private fun wavHeader(): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(-16)
        b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1.toShort()).putShort(2.toShort())
            .putInt(44100).putInt(44100 * 4).putShort(4.toShort()).putShort(16.toShort())
        b.put("data".toByteArray()).putInt(-16)
        return b.array()
    }

    private inner class Client(val sock: Socket) {
        // ~2 s of audio assuming ~4 KB chunks
        val q = ArrayBlockingQueue<ByteArray>(88)
        @Volatile var lastWrite = System.currentTimeMillis()

        fun close() { try { sock.close() } catch (_: Exception) {} }

        fun run() {
            try {
                sock.tcpNoDelay = true
                val input = sock.getInputStream()
                val sb = StringBuilder()
                while (sb.length < 8192 && !sb.endsWith("\r\n\r\n")) {
                    val ch = input.read()
                    if (ch < 0) break
                    sb.append(ch.toChar())
                }
                val method = sb.toString().substringBefore(' ').uppercase()
                Log.d(tag, "client ${sock.inetAddress?.hostAddress} request: ${sb.lineSequence().firstOrNull()}")
                val out = sock.getOutputStream()
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nConnection: close\r\n" +
                        "Cache-Control: no-cache\r\nicy-name: Android Audio\r\n\r\n").toByteArray()
                )
                if (method == "HEAD") { out.flush(); return }
                out.write(wavHeader())
                out.flush()
                clients.add(this)
                // 250 ms of silence (44100 Hz * 4 bytes / 4): fed in real time when no audio arrives,
                // so Sonos never starves its buffer and drops the stream.
                val silence = ByteArray(44100)
                lastWrite = System.currentTimeMillis()
                while (!sock.isClosed) {
                    val chunk = q.poll(250, TimeUnit.MILLISECONDS) ?: silence
                    out.write(chunk)
                    lastWrite = System.currentTimeMillis()
                }
            } catch (e: Exception) {
                Log.d(tag, "client ended: $e")
            } finally {
                clients.remove(this)
                close()
            }
        }
    }
}
