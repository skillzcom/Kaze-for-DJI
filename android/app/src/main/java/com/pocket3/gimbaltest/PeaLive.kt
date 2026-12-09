package com.pocket3.gimbaltest

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.view.Surface
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * PEA live output.
 *
 * The Pocket 3 preview stream uses periodic intra refresh and almost never sends IDR frames, which
 * RTMP servers and OBS need in order to start a picture. So the stream is re-encoded on the phone:
 *
 *   Pocket H.264 -> decoder -> encoder (IDR every second) -> RTMP over mobile data -> MediaMTX/OBS
 *
 * The phone process is bound to the Pocket's Wi-Fi (no internet), so the RTMP socket is opened
 * explicitly on the cellular network.
 */
object PeaLive {
    const val DEFAULT_URL = "rtmp://80.77.199.225:1935/live/pocket"

    @Volatile var log: (String) -> Unit = {}
    @Volatile var status: String = "OFF"
        private set
    @Volatile var framesSent: Long = 0
        private set

    private val running = AtomicBoolean(false)
    private val queue = ArrayBlockingQueue<Pair<Pocket3H264DecoderConfiguration, Pocket3H264AccessUnit>>(90)
    private var worker: Thread? = null
    @Volatile private var cellular: Network? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var connectivity: ConnectivityManager? = null

    val isRunning: Boolean get() = running.get()

    @Synchronized
    fun start(context: Context, url: String) {
        if (!running.compareAndSet(false, true)) return
        queue.clear()
        framesSent = 0
        status = "RECHERCHE 5G…"
        requestCellular(context.applicationContext)
        worker = Thread({ runLoop(url.trim()) }, "PEA-Live").apply {
            isDaemon = true
            start()
        }
        log("LIVE: démarrage vers $url")
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        worker?.interrupt()
        worker = null
        queue.clear()
        runCatching { callback?.let { connectivity?.unregisterNetworkCallback(it) } }
        callback = null
        cellular = null
        status = "OFF"
        log("LIVE: arrêté")
    }

    /** Called by the preview pipeline for every access unit it decodes. */
    fun offer(configuration: Pocket3H264DecoderConfiguration, accessUnit: Pocket3H264AccessUnit) {
        if (!running.get()) return
        val item = configuration to accessUnit
        if (!queue.offer(item)) {
            // Too far behind (slow network): drop the backlog, the decoder tolerates gaps.
            queue.clear()
            queue.offer(item)
        }
    }

    private fun requestCellular(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivity = cm
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cellular = network
                log("LIVE: réseau mobile disponible")
            }

            override fun onLost(network: Network) {
                if (cellular == network) cellular = null
                log("LIVE: réseau mobile perdu")
            }
        }
        callback = cb
        runCatching { cm.requestNetwork(request, cb) }
            .onFailure { log("LIVE: impossible de demander le réseau mobile: ${it.message}") }
    }

    private fun runLoop(url: String) {
        while (running.get()) {
            var rtmp: PeaRtmpClient? = null
            var transcoder: PeaTranscoder? = null
            try {
                val deadline = System.nanoTime() + 8_000_000_000L
                while (running.get() && cellular == null && System.nanoTime() < deadline) Thread.sleep(100)
                val network = cellular
                if (network == null) log("LIVE: pas de réseau mobile détecté, essai sur le réseau par défaut")

                status = "CONNEXION…"
                val client = PeaRtmpClient(url, network, log)
                rtmp = client
                client.connect()
                status = "EN DIRECT"
                log("LIVE: connecté au serveur, envoi de la vidéo")

                var firstPtsUs = -1L
                while (running.get()) {
                    val item = queue.poll(30, TimeUnit.MILLISECONDS)
                    if (item != null) {
                        val tc = transcoder ?: PeaTranscoder(item.first, log).also { transcoder = it }
                        tc.feed(item.second)
                    }
                    transcoder?.drain(
                        onConfig = { sps, pps -> client.sendAvcConfig(sps, pps) },
                        onFrame = { annexB, key, ptsUs ->
                            if (firstPtsUs < 0) firstPtsUs = ptsUs
                            client.sendVideo(annexB, key, (ptsUs - firstPtsUs) / 1000)
                            framesSent++
                        },
                    )
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                status = "COUPÉ (${t.javaClass.simpleName}: ${t.message}) via ${if (cellular != null) "5G" else "réseau par défaut"}"
                log("LIVE: erreur (${t.javaClass.simpleName}: ${t.message}); nouvel essai dans 2 s")
            } finally {
                runCatching { transcoder?.release() }
                runCatching { rtmp?.close() }
            }
            if (!running.get()) break
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                break
            }
        }
    }
}

/** Decodes the Pocket preview straight into a hardware encoder that emits regular IDR frames. */
private class PeaTranscoder(
    configuration: Pocket3H264DecoderConfiguration,
    private val log: (String) -> Unit,
) {
    private val encoder: MediaCodec
    private val inputSurface: Surface
    private val decoder: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var lastDecodedNs = System.nanoTime()
    private var fed = 0L

    init {
        val dims = Pocket3H264Sps.dimensions(configuration.sps) ?: Pocket3VideoDimensions(1280, 720)
        val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, dims.width, dims.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = encoder.createInputSurface()
        encoder.start()

        val decFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, dims.width, dims.height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + configuration.sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + configuration.pps))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
        }
        decoder = listOf("c2.android.avc.decoder", "OMX.google.h264.decoder").firstNotNullOfOrNull { name ->
            runCatching { MediaCodec.createByCodecName(name) }.getOrNull()
        } ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        decoder.configure(decFormat, inputSurface, null, 0)
        decoder.start()
        log("LIVE: ré-encodage ${dims.width}x${dims.height} 4 Mb/s, image clé chaque seconde (${decoder.name} -> ${encoder.name})")
    }

    fun feed(accessUnit: Pocket3H264AccessUnit) {
        val index = decoder.dequeueInputBuffer(10_000)
        if (index >= 0) {
            val buffer = decoder.getInputBuffer(index) ?: return
            if (buffer.capacity() < accessUnit.annexB.size) {
                decoder.queueInputBuffer(index, 0, 0, System.nanoTime() / 1000, 0)
                return
            }
            buffer.clear()
            buffer.put(accessUnit.annexB)
            decoder.queueInputBuffer(index, 0, accessUnit.annexB.size, System.nanoTime() / 1000, 0)
            fed++
        }
        drainDecoder()
        if (fed > 0 && System.nanoTime() - lastDecodedNs > 1_500_000_000L) {
            log("LIVE: décodeur bloqué, relance")
            runCatching { decoder.flush() }
            lastDecodedNs = System.nanoTime()
        }
    }

    private fun drainDecoder() {
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, 0)
            if (index >= 0) {
                // Render into the encoder's input surface with the frame's own timestamp.
                decoder.releaseOutputBuffer(index, info.presentationTimeUs * 1000)
                lastDecodedNs = System.nanoTime()
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                continue
            } else {
                break
            }
        }
    }

    fun drain(onConfig: (ByteArray, ByteArray) -> Unit, onFrame: (ByteArray, Boolean, Long) -> Unit) {
        drainDecoder()
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, 0)
            if (index < 0) {
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val format = encoder.outputFormat
                    val sps = format.getByteBuffer("csd-0")?.let { stripStartCode(it) }
                    val pps = format.getByteBuffer("csd-1")?.let { stripStartCode(it) }
                    if (sps != null && pps != null) onConfig(sps, pps)
                    continue
                }
                if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                break
            }
            val buffer = encoder.getOutputBuffer(index)
            if (buffer != null && info.size > 0) {
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val bytes = ByteArray(info.size)
                buffer.get(bytes)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    val nals = Pocket3AnnexB.parse(bytes)
                    val sps = nals.firstOrNull { it.type == 7 }?.bytes
                    val pps = nals.firstOrNull { it.type == 8 }?.bytes
                    if (sps != null && pps != null) onConfig(sps, pps)
                } else {
                    onFrame(bytes, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, info.presentationTimeUs)
                }
            }
            encoder.releaseOutputBuffer(index, false)
        }
    }

    fun release() {
        runCatching { decoder.stop() }
        runCatching { decoder.release() }
        runCatching { encoder.stop() }
        runCatching { encoder.release() }
        runCatching { inputSurface.release() }
    }

    private fun stripStartCode(buffer: ByteBuffer): ByteArray {
        val copy = buffer.duplicate()
        copy.position(0)
        val bytes = ByteArray(copy.remaining())
        copy.get(bytes)
        return Pocket3AnnexB.parse(bytes).firstOrNull()?.bytes ?: bytes
    }
}

/** Minimal RTMP publisher (video only): handshake, connect, createStream, publish, FLV/AVC tags. */
private class PeaRtmpClient(
    url: String,
    private val network: Network?,
    private val log: (String) -> Unit,
) {
    private val host: String
    private val port: Int
    private val app: String
    private val streamName: String
    private lateinit var socket: Socket
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private var outChunkSize = 128
    private var inChunkSize = 128
    private var streamId = 1
    private var lastSps: ByteArray? = null
    private var lastPps: ByteArray? = null

    init {
        require(url.startsWith("rtmp://")) { "L'adresse doit commencer par rtmp://" }
        val rest = url.removePrefix("rtmp://")
        val hostPort = rest.substringBefore('/')
        val path = rest.substringAfter('/', "")
        host = hostPort.substringBefore(':')
        port = hostPort.substringAfter(':', "1935").toIntOrNull() ?: 1935
        app = path.substringBeforeLast('/', path)
        streamName = path.substringAfterLast('/', "stream")
        require(app.isNotEmpty() && streamName.isNotEmpty()) { "Adresse RTMP incomplète" }
    }

    fun connect() {
        val address = network?.getByName(host) ?: InetAddress.getByName(host)
        socket = network?.socketFactory?.createSocket() ?: Socket()
        socket.connect(InetSocketAddress(address, port), 6000)
        socket.tcpNoDelay = true
        socket.soTimeout = 6000
        input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

        handshake()
        setChunkSize(4096)
        val tcUrl = "rtmp://$host:$port/$app"
        sendCommand(
            0, "connect", 1.0,
            linkedMapOf("app" to app, "type" to "nonprivate", "flashVer" to "FMLE/3.0 (compatible; PEA)", "tcUrl" to tcUrl),
        )
        waitForResult(1.0)
        sendCommand(0, "createStream", 2.0, null)
        val id = waitForResult(2.0)
        if (id is Double) streamId = id.toInt()
        sendCommand(streamId, "publish", 3.0, null, streamName, "live")
        waitForPublishStart()
        socket.soTimeout = 0
    }

    fun close() {
        runCatching { socket.close() }
    }

    fun sendAvcConfig(sps: ByteArray, pps: ByteArray) {
        lastSps = sps
        lastPps = pps
        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(0x17, 0x00, 0x00, 0x00, 0x00))
        body.write(1)
        body.write(sps[1].toInt() and 0xFF)
        body.write(sps[2].toInt() and 0xFF)
        body.write(sps[3].toInt() and 0xFF)
        body.write(0xFF)
        body.write(0xE1)
        body.write((sps.size shr 8) and 0xFF); body.write(sps.size and 0xFF); body.write(sps)
        body.write(1)
        body.write((pps.size shr 8) and 0xFF); body.write(pps.size and 0xFF); body.write(pps)
        writeMessage(6, 9, streamId, 0, body.toByteArray())
    }

    fun sendVideo(annexB: ByteArray, keyFrame: Boolean, timestampMs: Long) {
        if (lastSps == null) return
        val nals = Pocket3AnnexB.parse(annexB).filter { it.type != 7 && it.type != 8 && it.type != 9 }
        if (nals.isEmpty()) return
        val body = ByteArrayOutputStream(annexB.size + 16)
        body.write(if (keyFrame) 0x17 else 0x27)
        body.write(byteArrayOf(0x01, 0x00, 0x00, 0x00))
        for (nal in nals) {
            val n = nal.bytes.size
            body.write((n ushr 24) and 0xFF); body.write((n ushr 16) and 0xFF)
            body.write((n ushr 8) and 0xFF); body.write(n and 0xFF)
            body.write(nal.bytes)
        }
        writeMessage(6, 9, streamId, timestampMs, body.toByteArray())
    }

    // ---- handshake & commands -------------------------------------------------------------------

    private fun handshake() {
        val c1 = ByteArray(1536)
        Random.nextBytes(c1)
        for (i in 0 until 8) c1[i] = 0
        output.write(3)
        output.write(c1)
        output.flush()
        input.readUnsignedByte() // S0
        val s1 = ByteArray(1536)
        input.readFully(s1)
        output.write(s1) // C2 echoes S1
        output.flush()
        val s2 = ByteArray(1536)
        input.readFully(s2)
    }

    private fun setChunkSize(size: Int) {
        writeMessage(2, 1, 0, 0, byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
        outChunkSize = size
    }

    private fun sendCommand(msgStreamId: Int, name: String, txn: Double, commandObject: Map<String, Any>?, vararg args: Any?) {
        val body = ByteArrayOutputStream()
        Amf0.writeString(body, name)
        Amf0.writeNumber(body, txn)
        if (commandObject == null) body.write(0x05) else Amf0.writeObject(body, commandObject)
        for (arg in args) Amf0.writeValue(body, arg)
        writeMessage(if (msgStreamId == 0) 3 else 5, 20, msgStreamId, 0, body.toByteArray())
    }

    private fun waitForResult(txn: Double): Any? {
        repeat(40) {
            val (type, payload) = readMessage()
            if (type == 20) {
                val values = Amf0.readAll(payload)
                val name = values.getOrNull(0) as? String
                val id = values.getOrNull(1) as? Double
                if (id == txn && name == "_result") return values.getOrNull(3)
                if (id == txn && name == "_error") throw IOException("Le serveur a refusé: ${values.drop(2)}")
            }
        }
        throw IOException("Pas de réponse du serveur RTMP")
    }

    private fun waitForPublishStart() {
        try {
            repeat(40) {
                val (type, payload) = readMessage()
                if (type == 20) {
                    val values = Amf0.readAll(payload)
                    if (values.getOrNull(0) == "onStatus") {
                        val info = values.getOrNull(3) as? Map<*, *>
                        val code = info?.get("code") as? String ?: ""
                        if (code.contains("Publish.Start")) return
                        if (code.contains("Error") || code.contains("BadName") || code.contains("Failed")) {
                            throw IOException("Publication refusée: $code")
                        }
                    }
                }
            }
        } catch (_: SocketTimeoutException) {
            log("LIVE: pas de confirmation du serveur, envoi quand même")
        }
    }

    // ---- chunk stream ---------------------------------------------------------------------------

    private fun writeMessage(csid: Int, type: Int, msgStreamId: Int, timestamp: Long, payload: ByteArray) {
        val extended = timestamp >= 0xFFFFFF
        val ts = if (extended) 0xFFFFFF else timestamp.toInt()
        output.write(csid and 0x3F)
        write24(ts)
        write24(payload.size)
        output.write(type)
        output.write(msgStreamId and 0xFF); output.write((msgStreamId ushr 8) and 0xFF)
        output.write((msgStreamId ushr 16) and 0xFF); output.write((msgStreamId ushr 24) and 0xFF)
        if (extended) write32(timestamp.toInt())
        var offset = 0
        var first = true
        while (offset < payload.size || first) {
            if (!first) {
                output.write(0xC0 or (csid and 0x3F))
                if (extended) write32(timestamp.toInt())
            }
            val n = minOf(outChunkSize, payload.size - offset)
            if (n > 0) output.write(payload, offset, n)
            offset += n
            first = false
            if (payload.isEmpty()) break
        }
        output.flush()
    }

    private class InHeader {
        var timestamp = 0L
        var length = 0
        var type = 0
        var buffer: ByteArrayOutputStream? = null
    }

    private val inHeaders = HashMap<Int, InHeader>()

    private fun readMessage(): Pair<Int, ByteArray> {
        while (true) {
            val b0 = input.readUnsignedByte()
            val fmt = b0 ushr 6
            var csid = b0 and 0x3F
            if (csid == 0) csid = 64 + input.readUnsignedByte()
            else if (csid == 1) csid = 64 + input.readUnsignedByte() + input.readUnsignedByte() * 256
            val h = inHeaders.getOrPut(csid) { InHeader() }
            when (fmt) {
                0 -> {
                    var ts = read24().toLong()
                    h.length = read24(); h.type = input.readUnsignedByte()
                    input.readInt() // stream id (little endian, unused)
                    if (ts == 0xFFFFFFL) ts = input.readInt().toLong() and 0xFFFFFFFFL
                    h.timestamp = ts
                }
                1 -> {
                    var ts = read24().toLong()
                    h.length = read24(); h.type = input.readUnsignedByte()
                    if (ts == 0xFFFFFFL) ts = input.readInt().toLong() and 0xFFFFFFFFL
                    h.timestamp += ts
                }
                2 -> {
                    var ts = read24().toLong()
                    if (ts == 0xFFFFFFL) ts = input.readInt().toLong() and 0xFFFFFFFFL
                    h.timestamp += ts
                }
            }
            val buffer = h.buffer ?: ByteArrayOutputStream(h.length).also { h.buffer = it }
            val n = minOf(inChunkSize, h.length - buffer.size())
            if (n > 0) {
                val chunk = ByteArray(n)
                input.readFully(chunk)
                buffer.write(chunk)
            }
            if (buffer.size() >= h.length) {
                h.buffer = null
                val payload = buffer.toByteArray()
                if (h.type == 1 && payload.size >= 4) {
                    inChunkSize = ByteBuffer.wrap(payload).int and 0x7FFFFFFF
                }
                return h.type to payload
            }
        }
    }

    private fun read24(): Int =
        (input.readUnsignedByte() shl 16) or (input.readUnsignedByte() shl 8) or input.readUnsignedByte()

    private fun write24(v: Int) {
        output.write((v ushr 16) and 0xFF); output.write((v ushr 8) and 0xFF); output.write(v and 0xFF)
    }

    private fun write32(v: Int) {
        output.write((v ushr 24) and 0xFF); output.write((v ushr 16) and 0xFF)
        output.write((v ushr 8) and 0xFF); output.write(v and 0xFF)
    }
}

/** Just enough AMF0 for RTMP commands. */
private object Amf0 {
    fun writeNumber(out: ByteArrayOutputStream, v: Double) {
        out.write(0x00)
        val bits = java.lang.Double.doubleToLongBits(v)
        for (i in 7 downTo 0) out.write(((bits ushr (i * 8)) and 0xFF).toInt())
    }

    fun writeString(out: ByteArrayOutputStream, s: String) {
        out.write(0x02)
        writeRawString(out, s)
    }

    private fun writeRawString(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        out.write((b.size ushr 8) and 0xFF); out.write(b.size and 0xFF); out.write(b)
    }

    fun writeObject(out: ByteArrayOutputStream, map: Map<String, Any>) {
        out.write(0x03)
        for ((k, v) in map) {
            writeRawString(out, k)
            writeValue(out, v)
        }
        out.write(0x00); out.write(0x00); out.write(0x09)
    }

    fun writeValue(out: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> out.write(0x05)
            is String -> writeString(out, v)
            is Number -> writeNumber(out, v.toDouble())
            is Boolean -> { out.write(0x01); out.write(if (v) 1 else 0) }
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                writeObject(out, v as Map<String, Any>)
            }
            else -> writeString(out, v.toString())
        }
    }

    fun readAll(payload: ByteArray): List<Any?> {
        val buf = ByteBuffer.wrap(payload)
        val values = ArrayList<Any?>()
        try {
            while (buf.hasRemaining()) values.add(read(buf))
        } catch (_: Exception) {
            // Partial decode is enough for our checks.
        }
        return values
    }

    private fun readRawString(buf: ByteBuffer): String {
        val len = buf.short.toInt() and 0xFFFF
        val b = ByteArray(len)
        buf.get(b)
        return String(b, Charsets.UTF_8)
    }

    private fun readProperties(buf: ByteBuffer): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        while (true) {
            val key = readRawString(buf)
            if (key.isEmpty()) {
                buf.get() // 0x09 object end
                return map
            }
            map[key] = read(buf)
        }
    }

    private fun read(buf: ByteBuffer): Any? = when (val type = buf.get().toInt() and 0xFF) {
        0x00 -> buf.double
        0x01 -> buf.get().toInt() != 0
        0x02 -> readRawString(buf)
        0x03 -> readProperties(buf)
        0x05, 0x06 -> null
        0x08 -> { buf.int; readProperties(buf) }
        0x0A -> { val n = buf.int; List(n) { read(buf) } }
        else -> throw IllegalStateException("AMF0 type $type")
    }
}
