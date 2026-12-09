package com.mytvs.ntorq

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * EXPERIMENT: does the Ntorq cluster accept TVS's Wi-Fi map mirroring?
 *
 * Copies the official flow used for vehicle types 50/51: join the cluster's Wi-Fi,
 * run the TCP control channel with navigation status 0xAA ("show mirrored map"),
 * and stream an H.264 test pattern over RTP/UDP. Everything the cluster does
 * (connects, messages, acks) is logged under MIRROR. Display data only — no
 * vehicle-control frames are involved.
 */
object MirrorTest {
    private val main = Handler(Looper.getMainLooper())
    @Volatile var running = false
        private set
    @Volatile var status = "Not running"
        private set
    var onStatus: ((String) -> Unit)? = null

    private var cm: ConnectivityManager? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var network: Network? = null
    @Volatile private var navStatus: Byte? = null
    @Volatile private var streaming = false

    private var server: ServerSocket? = null
    private var udp: DatagramSocket? = null
    private var ackSock: DatagramSocket? = null
    private val tcpExec = Executors.newSingleThreadScheduledExecutor()
    private var rollingTask: java.util.concurrent.ScheduledFuture<*>? = null
    private var rolling = 0
    private var packetNo = 0
    private var tcpOk = 0
    private var tcpFail = 0
    private var udpSent = 0
    @Volatile private var acks = 0
    @Volatile private var clusterMsgs = 0
    private var lastTcpError = ""

    private fun log(msg: String) = FrameLog.add("MIRROR", msg)

    private fun setStatus(s: String) {
        status = s
        log(s)
        main.post { onStatus?.invoke(s) }
    }

    // ------------------------------------------------------------ start / stop

    fun start(ctx: Context, ssid: String, password: String) {
        if (running) return
        running = true
        rolling = 0; packetNo = 0; tcpOk = 0; tcpFail = 0; udpSent = 0; acks = 0; clusterMsgs = 0
        navStatus = null
        log("---- live map test: SSID \"$ssid\", password ${password.length} chars, Android ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL}")
        if (Build.VERSION.SDK_INT < 29) { setStatus("Needs Android 10 or newer"); running = false; return }
        val c = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm = c
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                if (!running || network != null) return
                network = n
                setStatus("Joined cluster Wi-Fi — setting up")
                thread(name = "mirror-setup") { setup(n) }
            }
            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                log("link: " + lp.linkAddresses.joinToString { it.toString() } +
                    " routes: " + lp.routes.joinToString { "${it.destination}→${it.gateway}" } +
                    " dns: " + lp.dnsServers.joinToString())
            }
            override fun onUnavailable() { setStatus("Couldn't join the cluster Wi-Fi (declined, wrong password, or not in range)"); stop("wifi unavailable") }
            override fun onLost(n: Network) { if (running) { setStatus("Cluster Wi-Fi lost"); stop("wifi lost") } }
        }
        netCb = cb
        setStatus("Joining cluster Wi-Fi \"$ssid\" — approve Android's prompt")
        try { c.requestNetwork(req, cb, 30000) } catch (e: Exception) { setStatus("Wi-Fi request failed: ${e.message}"); stop("request failed") }
    }

    fun stop(reason: String) {
        if (!running) return
        log("stopping: $reason — sending nav status 0x55 then closing")
        navStatus = MirrorProtocol.NAV_MIRROR_OFF
        streaming = false
        main.postDelayed({
            running = false
            rollingTask?.cancel(false); rollingTask = null
            main.removeCallbacksAndMessages(null)
            try { server?.close() } catch (_: Exception) {}
            try { udp?.close() } catch (_: Exception) {}
            try { ackSock?.close() } catch (_: Exception) {}
            server = null; udp = null; ackSock = null
            try { netCb?.let { cm?.unregisterNetworkCallback(it) } } catch (_: Exception) {}
            netCb = null; network = null
            setStatus("Stopped. TCP ok $tcpOk / failed $tcpFail · cluster messages $clusterMsgs · video packets $udpSent · acks $acks")
        }, if (network != null) 2500 else 0)
    }

    // ------------------------------------------------------------ channels

    private fun setup(n: Network) {
        val lp = cm?.getLinkProperties(n)
        val myIp = lp?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }
        val gw = lp?.routes?.mapNotNull { it.gateway }?.firstOrNull { it is Inet4Address && !it.isAnyLocalAddress }
        log("phone IP ${myIp?.hostAddress}, gateway ${gw?.hostAddress} (TVS app always uses ${MirrorProtocol.CLUSTER_IP})")

        // 1. Phone-side TCP server the cluster talks to (official: ServerSocket on port 4444).
        try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(myIp, MirrorProtocol.TCP_PORT_PHONE))
            server = s
            log("listening on ${myIp?.hostAddress}:${MirrorProtocol.TCP_PORT_PHONE} for the cluster")
            thread(name = "mirror-accept") { acceptLoop(s) }
        } catch (e: Exception) { log("TCP server failed: ${e.message}") }

        // 2. UDP: video socket bound to the cluster network, ack listener on 5001.
        try {
            udp = DatagramSocket().also { n.bindSocket(it) }
            ackSock = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(MirrorProtocol.UDP_PORT_ACK)) }
                .also { n.bindSocket(it) }
            thread(name = "mirror-ack") { ackLoop(ackSock!!) }
        } catch (e: Exception) { log("UDP setup failed: ${e.message}") }

        // 3. Rolling heartbeat every second; after 4 s ask for the mirrored map (0xAA).
        rollingTask?.cancel(false)
        rollingTask = tcpExec.scheduleAtFixedRate({ if (running && network == n) sendRolling(n) }, 0, 1000, TimeUnit.MILLISECONDS)
        main.postDelayed({
            if (!running) return@postDelayed
            navStatus = MirrorProtocol.NAV_MIRROR_ON
            setStatus("Asking cluster to show the map (nav status 0xAA) and streaming test video…")
            streaming = true
            thread(name = "mirror-video") { videoLoop(n) }
        }, 4000)
        main.postDelayed({ if (running) summary() }, 10000)
    }

    private fun summary() {
        if (!running) return
        log("progress: TCP ok $tcpOk / failed $tcpFail${if (lastTcpError.isNotEmpty()) " (last: $lastTcpError)" else ""} · " +
            "cluster messages $clusterMsgs · video packets $udpSent · acks $acks")
        main.postDelayed({ summary() }, 10000)
    }

    private fun sendRolling(n: Network) {
        val pkt = MirrorProtocol.rollingPacket(rolling, packetNo, navStatus)
        rolling++
        val s = Socket()
        try {
            n.bindSocket(s)
            s.connect(InetSocketAddress(MirrorProtocol.CLUSTER_IP, MirrorProtocol.TCP_PORT_CLUSTER), 2000)
            s.getOutputStream().apply { write(pkt); flush() }
            // The official app doesn't read here, but log anything the cluster answers.
            s.soTimeout = 300
            val buf = ByteArray(256)
            val r = try { s.getInputStream().read(buf) } catch (_: Exception) { -1 }
            if (r > 0) { clusterMsgs++; log("cluster replied on :2000 → ${NtorqCodec.hex(buf.copyOf(r))}") }
            tcpOk++
            if (packetNo < 3 || packetNo % 30 == 0) log("TCP → :2000 #$packetNo ${NtorqCodec.hex(pkt)}")
        } catch (e: Exception) {
            tcpFail++
            lastTcpError = "${e.javaClass.simpleName}: ${e.message}"
            if (tcpFail <= 3 || tcpFail % 30 == 0) log("TCP → :2000 failed: $lastTcpError")
        } finally {
            try { s.close() } catch (_: Exception) {}
            packetNo++
        }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running && !s.isClosed) {
            try {
                val c = s.accept()
                log("cluster CONNECTED to phone :4444 from ${c.inetAddress.hostAddress}")
                thread(name = "mirror-client") { readClient(c) }
            } catch (e: Exception) {
                if (running) log("accept: ${e.message}")
                return
            }
        }
    }

    private fun readClient(c: Socket) {
        try {
            val inp: InputStream = c.getInputStream()
            val buf = ByteArray(22)
            while (running) {
                val r = inp.read(buf)
                if (r <= 0) break
                clusterMsgs++
                log("cluster → phone: ${NtorqCodec.hex(buf.copyOf(r))}")
            }
        } catch (_: Exception) {
        } finally { try { c.close() } catch (_: Exception) {} }
    }

    private fun ackLoop(s: DatagramSocket) {
        val buf = ByteArray(1024)
        while (running && !s.isClosed) {
            try {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                acks++
                if (acks <= 5 || acks % 100 == 0) log("UDP ack #$acks from ${p.address.hostAddress}: ${NtorqCodec.hex(buf.copyOf(p.length))}")
            } catch (_: Exception) { return }
        }
    }

    // ------------------------------------------------------------ video

    private fun pickSize(): Pair<Int, Int> {
        val google = Build.MANUFACTURER.equals("Google", true)
        fun al(v: Int) = if (google) (v + 63) / 64 * 64 else (v + 15) / 16 * 16
        val caps = try {
            MediaCodec.createEncoderByType("video/avc").let { c -> c.codecInfo.getCapabilitiesForType("video/avc").also { c.release() } }
        } catch (_: Exception) { null }
        for ((w, h) in listOf(408 to 310, 320 to 240)) {
            val aw = al(w); val ah = al(h)
            if (caps?.videoCapabilities?.isSizeSupported(aw, ah) != false) return (aw - aw % 16) to (ah - ah % 16)
        }
        return 320 to 240
    }

    private fun newEncoder(w: Int, h: Int): MediaCodec {
        val f = MediaFormat.createVideoFormat("video/avc", w, h)
        f.setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 15)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
        if (Build.VERSION.SDK_INT >= 26) f.setInteger(MediaFormat.KEY_LATENCY, 1)
        f.setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, 1)
        return MediaCodec.createEncoderByType("video/avc").apply {
            configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun videoLoop(n: Network) {
        val (w, h) = pickSize()
        log("video ${w}x$h, H.264 baseline 500 kb/s, encoder restarted every 3 frames (as the TVS app)")
        val pk = MirrorProtocol.Packetizer()
        val dest = InetAddress.getByName(MirrorProtocol.CLUSTER_IP)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
        var codec: MediaCodec? = null
        var frame = 0
        val info = MediaCodec.BufferInfo()
        while (running && streaming) {
            val t0 = System.currentTimeMillis()
            try {
                if (codec == null) codec = newEncoder(w, h)
                drawTestFrame(canvas, p, w, h, frame, clock.format(Date()))
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val img = codec.getInputImage(idx)
                    if (img != null) { fillYuv(img, bmp); codec.queueInputBuffer(idx, 0, w * h * 3 / 2, frame * 66_666L, 0) }
                }
                var o = codec.dequeueOutputBuffer(info, 10_000)
                while (o >= 0) {
                    val buf = codec.getOutputBuffer(o)
                    val bytes = ByteArray(info.size)
                    buf?.get(bytes)
                    codec.releaseOutputBuffer(o, false)
                    for (pkt in pk.process(bytes, System.currentTimeMillis())) {
                        udp?.send(DatagramPacket(pkt, pkt.size, dest, MirrorProtocol.UDP_PORT_VIDEO))
                        udpSent++
                    }
                    o = codec.dequeueOutputBuffer(info, 0)
                }
                frame++
                if (frame % 3 == 0) { codec.stop(); codec.release(); codec = null }   // official quirk
                if (frame == 1 || frame % 150 == 0) log("video frame $frame, $udpSent UDP packets sent")
            } catch (e: Exception) {
                log("video error: ${e.javaClass.simpleName}: ${e.message}")
                try { codec?.release() } catch (_: Exception) {}
                codec = null
                Thread.sleep(500)
            }
            val dt = System.currentTimeMillis() - t0
            if (dt < 66) Thread.sleep(66 - dt)   // ~15 fps
        }
        try { codec?.release() } catch (_: Exception) {}
    }

    private fun drawTestFrame(c: Canvas, p: Paint, w: Int, h: Int, frame: Int, time: String) {
        val sq = 32
        for (y in 0 until h step sq) for (x in 0 until w step sq) {
            p.color = if ((x / sq + y / sq) % 2 == 0) Color.rgb(0, 90, 80) else Color.rgb(10, 20, 30)
            c.drawRect(x.toFloat(), y.toFloat(), (x + sq).toFloat(), (y + sq).toFloat(), p)
        }
        p.color = Color.rgb(255, 181, 71)
        val cx = (frame * 6 % (w + 60)) - 30f
        c.drawCircle(cx, h * 0.72f, 26f, p)
        p.color = Color.WHITE
        p.textSize = h / 9f
        p.isFakeBoldText = true
        c.drawText("NTORQ MAP TEST", w * 0.07f, h * 0.3f, p)
        p.textSize = h / 7f
        c.drawText(time, w * 0.07f, h * 0.5f, p)
    }

    /** ARGB bitmap → the encoder's YUV 4:2:0 input image (any plane layout). */
    private fun fillYuv(img: android.media.Image, bmp: Bitmap) {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val planes = img.planes
        val yP = planes[0]; val uP = planes[1]; val vP = planes[2]
        val yb = yP.buffer; val ub = uP.buffer; val vb = vP.buffer
        for (j in 0 until h) for (i in 0 until w) {
            val c = px[j * w + i]
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            yb.put(j * yP.rowStride + i * yP.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255).toByte())
            if (j % 2 == 0 && i % 2 == 0) {
                val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                ub.put((j / 2) * uP.rowStride + (i / 2) * uP.pixelStride, u)
                vb.put((j / 2) * vP.rowStride + (i / 2) * vP.pixelStride, v)
            }
        }
    }
}
