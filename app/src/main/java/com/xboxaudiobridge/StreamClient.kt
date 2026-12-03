package com.xboxaudiobridge

import android.content.Context
import android.media.AudioAttributes
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Sessão WebRTC com o Xbox: recebe o áudio (o vídeo é ignorado) e toca no celular. */
class StreamClient(
    private val ctx: Context,
    private val xhome: XHome,
    private val log: (String) -> Unit
) {
    @Volatile private var stopped = false
    var onState: ((String) -> Unit)? = null
    var onLatency: ((Int) -> Unit)? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var egl: EglBase? = null
    private var adm: JavaAudioDeviceModule? = null
    private var sessionId: String? = null
    private val localCandidates = CopyOnWriteArrayList<IceCandidate>()
    private val gatherDone = CountDownLatch(1)
    private val connected = CountDownLatch(1)
    private val channels = CopyOnWriteArrayList<DataChannel>()
    private var statsThread: Thread? = null
    private var lastJd = 0.0
    private var lastJe = 0.0
    private var lastVideoBytes = 0.0
    private var inputThread: Thread? = null
    private val openLabels = HashSet<String>()
    private var inputStarted = false
    private val seq = AtomicInteger(0)

    fun start(serverId: String) {
        log("Abrindo sessão com o console...")
        val id = xhome.startSession(serverId)
        sessionId = id
        xhome.waitProvisioned(id, log)

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                .setFieldTrials("WebRTC-Audio-NetEqDelayManagerConfig/quantile:0.85,forget_factor:0.99/")
                .createInitializationOptions()
        )
        val eglBase = EglBase.create()
        egl = eglBase
        val module = JavaAudioDeviceModule.builder(ctx.applicationContext)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setUseLowLatency(true)
            .createAudioDeviceModule()
        adm = module
        val f = PeerConnectionFactory.builder()
            .setAudioDeviceModule(module)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .createPeerConnectionFactory()
        factory = f

        val cfg = PeerConnection.RTCConfiguration(emptyList<PeerConnection.IceServer>())
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        // menos buffer de áudio = menos atraso
        cfg.audioJitterBufferMaxPackets = 30
        cfg.audioJitterBufferFastAccelerate = true
        val p = f.createPeerConnection(cfg, observer) ?: throw Exception("Falha ao criar PeerConnection")
        pc = p

        val recvOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, recvOnly)
        p.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        channels.add(makeChannel("input", "1.0"))
        channels.add(makeChannel("control", "controlV1"))
        channels.add(makeChannel("message", "messageV1"))
        channels.add(makeChannel("chat", "chatV1"))

        val offer = createOffer(p)
        setLocal(p, offer)
        log("Oferta SDP criada, enviando...")
        xhome.sendOffer(id, offer.description)
        val answer = xhome.getAnswerSdp(id)
        setRemote(p, SessionDescription(SessionDescription.Type.ANSWER, answer))
        log("Resposta do Xbox recebida")

        gatherDone.await(6, TimeUnit.SECONDS)
        val arr = JSONArray()
        for (c in localCandidates) {
            arr.put(JSONObject().put("candidate", c.sdp).put("sdpMLineIndex", c.sdpMLineIndex).put("sdpMid", c.sdpMid))
        }
        log("Enviando ${arr.length()} candidatos ICE")
        xhome.sendIce(id, arr)
        val remote = xhome.getRemoteIce(id)
        for (i in 0 until remote.length()) {
            val o = remote.getJSONObject(i)
            var cand = o.getString("candidate")
            if (cand.startsWith("a=")) cand = cand.substring(2)
            p.addIceCandidate(IceCandidate(o.optString("sdpMid", "0"), o.optInt("sdpMLineIndex", 0), cand))
        }
        log("Recebidos ${remote.length()} candidatos ICE do Xbox")

        if (connected.await(30, TimeUnit.SECONDS)) log("Conectado ao Xbox") else log("Aviso: conexão não confirmou em 30s")
        startStats()
    }

    fun stop() {
        if (stopped) return
        stopped = true
        statsThread?.interrupt()
        inputThread?.interrupt()
        sessionId?.let { xhome.deleteSession(it) }
        try { channels.forEach { it.close() } } catch (_: Exception) {}
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        try { adm?.release() } catch (_: Exception) {}
        try { egl?.release() } catch (_: Exception) {}
        log("Sessão encerrada")
    }

    // ---------- SDP síncrono ----------
    private fun createOffer(p: PeerConnection): SessionDescription {
        var result: SessionDescription? = null
        var err: String? = null
        val latch = CountDownLatch(1)
        p.createOffer(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription) { result = d; latch.countDown() }
            override fun onCreateFailure(e: String?) { err = e; latch.countDown() }
            override fun onSetSuccess() {}
            override fun onSetFailure(e: String?) {}
        }, MediaConstraints())
        latch.await(10, TimeUnit.SECONDS)
        return result ?: throw Exception("createOffer falhou: $err")
    }

    private fun setLocal(p: PeerConnection, d: SessionDescription) = setDesc(p, d, true)
    private fun setRemote(p: PeerConnection, d: SessionDescription) = setDesc(p, d, false)

    private fun setDesc(p: PeerConnection, d: SessionDescription, local: Boolean) {
        var err: String? = null
        var ok = false
        val latch = CountDownLatch(1)
        val obs = object : SdpObserver {
            override fun onCreateSuccess(x: SessionDescription?) {}
            override fun onCreateFailure(e: String?) {}
            override fun onSetSuccess() { ok = true; latch.countDown() }
            override fun onSetFailure(e: String?) { err = e; latch.countDown() }
        }
        if (local) p.setLocalDescription(obs, d) else p.setRemoteDescription(obs, d)
        latch.await(10, TimeUnit.SECONDS)
        if (!ok) throw Exception("setDescription falhou: $err")
    }

    // ---------- canais de dados ----------
    private fun makeChannel(label: String, protocol: String): DataChannel {
        val init = DataChannel.Init()
        init.ordered = true
        init.protocol = protocol
        val dc = pc!!.createDataChannel(label, init)
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(p0: Long) {}
            override fun onStateChange() {
                log("canal $label: ${dc.state()}")
                if (dc.state() == DataChannel.State.OPEN) onChannelOpen(label, dc)
            }
            override fun onMessage(b: DataChannel.Buffer) {
                val bytes = ByteArray(b.data.remaining())
                b.data.get(bytes)
                if (b.binary) {
                    val hex = bytes.take(24).joinToString("") { "%02x".format(it) }
                    log("[$label] bin ${bytes.size}B: $hex")
                } else {
                    val text = String(bytes)
                    log("[$label] txt: ${text.take(if (label == "message") 700 else 200)}")
                    if (label == "message") onMessageChannel(dc, text)
                }
            }
        })
        return dc
    }

    private fun sendText(dc: DataChannel, text: String) {
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false))
    }

    private fun onChannelOpen(label: String, dc: DataChannel) {
        if (label == "message") {
            sendText(
                dc,
                JSONObject().put("type", "Handshake").put("version", "messageV1")
                    .put("id", "be0bfc6d-1e83-4c8a-90ed-fa8601c5a179").put("cv", "0").toString()
            )
        }
    }

    /** Reage às mensagens do canal "message": HandshakeAck inicia input/config; desconexão do servidor encerra. */
    private fun onMessageChannel(dc: DataChannel, text: String) {
        val j = try { JSONObject(text) } catch (_: Exception) { return }
        when (j.optString("type")) {
            "HandshakeAck" -> {
                synchronized(openLabels) {
                    if (inputStarted) return
                    inputStarted = true
                }
                log("Handshake de mensagens concluído")
                startInput()
                sendConfig(dc)
            }
            "TransactionStart", "Message" -> {
                if (j.optString("target").endsWith("serverInitiatedDisconnect")) {
                    sendText(
                        dc,
                        JSONObject().put("type", "TransactionComplete").put("content", "\"\"")
                            .put("id", j.optString("id")).put("cv", "").toString()
                    )
                    val reason = try { JSONObject(j.optString("content")).optString("reason") } catch (_: Exception) { "" }
                    log("O Xbox encerrou a sessão: $reason")
                    if (!stopped) onState?.invoke("ended")
                }
            }
        }
    }

    private fun message(path: String, data: JSONObject): String =
        JSONObject().put("type", "Message").put("content", data.toString())
            .put("id", UUID.randomUUID().toString()).put("target", path).put("cv", "").toString()

    /** Configuração que o cliente de referência manda depois do handshake. */
    private fun sendConfig(dc: DataChannel) {
        sendText(dc, message("/streaming/systemUi/configuration",
            JSONObject().put("version", JSONArray().put(0).put(2).put(0)).put("systemUis", JSONArray())))
        sendText(dc, message("/streaming/properties/clientappinstallidchanged",
            JSONObject().put("clientAppInstallId", "c97d7ee0-73b2-4239-bf1d-9d805a338429")))
        sendText(dc, message("/streaming/characteristics/orientationchanged", JSONObject().put("orientation", 0)))
        sendText(dc, message("/streaming/characteristics/touchinputenabledchanged", JSONObject().put("touchInputEnabled", false)))
        sendText(dc, message("/streaming/characteristics/clientdevicecapabilities", JSONObject()))
        sendText(dc, message("/streaming/characteristics/dimensionschanged",
            JSONObject().put("horizontal", 320).put("vertical", 180)
                .put("preferredWidth", 320).put("preferredHeight", 180)
                .put("safeAreaLeft", 0).put("safeAreaTop", 0)
                .put("safeAreaRight", 320).put("safeAreaBottom", 180)
                .put("supportsCustomResolution", true)))
        log("Configuração do cliente enviada")
    }

    private fun channel(label: String): DataChannel? = channels.firstOrNull { it.label() == label }

    private fun sendBin(dc: DataChannel, bb: ByteBuffer) {
        bb.rewind()
        dc.send(DataChannel.Buffer(bb, true))
    }

    /** Cabeçalho do pacote de input: tipo (2B) + sequência (4B) + tempo (8B), little-endian. */
    private fun inputPacket(size: Int, reportType: Int, sequence: Int): ByteBuffer {
        val bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(0, reportType.toShort())
        bb.putInt(2, sequence)
        bb.putDouble(6, SystemClock.elapsedRealtime().toDouble())
        return bb
    }

    /** Handshake do canal de input + envio contínuo de quadros de controle neutros (mantém a sessão viva). */
    private fun startInput() {
        val control = channel("control")
        val input = channel("input")
        if (control == null || input == null) return
        sendText(
            control,
            JSONObject().put("message", "authorizationRequest")
                .put("accessKey", "4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E").toString()
        )
        sendText(
            control,
            JSONObject().put("message", "gamepadChanged").put("gamepadIndex", 0).put("wasAdded", true).toString()
        )
        // ClientMetadata (tipo 8): cabeçalho + maxTouchpoints
        val meta = inputPacket(15, 8, 0)
        meta.put(14, 1)
        sendBin(input, meta)
        log("Handshake de input enviado")

        inputThread = Thread {
            try {
                while (!stopped) {
                    sendNeutralGamepad(input)
                    Thread.sleep(16)
                }
            } catch (_: InterruptedException) {
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun sendNeutralGamepad(input: DataChannel) {
        // tipo 2 (gamepad): cabeçalho(14) + contagem(1) + 1 quadro(23)
        val bb = inputPacket(38, 2, seq.incrementAndGet())
        bb.put(14, 1)      // 1 quadro
        bb.put(15, 0)      // gamepad index 0
        // botões, eixos e gatilhos ficam em zero (bytes 16..29)
        bb.putInt(30, 1)   // physicality (little-endian)
        bb.put(37, 1)      // virtual physicality (big-endian) = 1
        if (input.state() == DataChannel.State.OPEN) sendBin(input, bb)
    }

    // ---------- observer ----------
    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
            log("ICE: $s")
            if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) connected.countDown()
        }
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gatherDone.countDown()
        }
        override fun onIceCandidate(c: IceCandidate) { localCandidates.add(c) }
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onTrack(t: RtpTransceiver) {
            val track = t.receiver.track()
            log("Trilha recebida: ${track?.kind()}")
            if (track is VideoTrack) track.setEnabled(false) // não queremos imagem
        }
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
            log("Conexão: $s")
            if (!stopped) when (s) {
                PeerConnection.PeerConnectionState.CONNECTED -> onState?.invoke("connected")
                PeerConnection.PeerConnectionState.DISCONNECTED -> onState?.invoke("unstable")
                PeerConnection.PeerConnectionState.FAILED -> onState?.invoke("ended")
                else -> {}
            }
        }
    }

    private fun startStats() {
        statsThread = Thread {
            try {
                while (!stopped) {
                    Thread.sleep(4000)
                    pc?.getStats(RTCStatsCollectorCallback { report ->
                        for (s in report.statsMap.values) {
                            if (s.type != "inbound-rtp") continue
                            val kind = (s.members["kind"] ?: s.members["mediaType"]).toString()
                            if (kind == "audio") {
                                val jd = s.members["jitterBufferDelay"]?.toString()?.toDoubleOrNull()
                                val je = s.members["jitterBufferEmittedCount"]?.toString()?.toDoubleOrNull()
                                var inst = -1
                                if (jd != null && je != null && je > lastJe) {
                                    inst = ((jd - lastJd) / (je - lastJe) * 1000).toInt()
                                    lastJd = jd
                                    lastJe = je
                                }
                                val jit = ((s.members["jitter"]?.toString()?.toDoubleOrNull() ?: 0.0) * 1000).toInt()
                                log("áudio: buffer=${inst}ms jitter=${jit}ms perdidos=${s.members["packetsLost"]}")
                                if (inst >= 0) onLatency?.invoke(inst)
                            } else if (kind == "video") {
                                val bytes = s.members["bytesReceived"]?.toString()?.toDoubleOrNull() ?: 0.0
                                val kbps = ((bytes - lastVideoBytes) * 8 / 4 / 1000).toInt()
                                lastVideoBytes = bytes
                                log("vídeo: $kbps kbps")
                            }
                        }
                    })
                }
            } catch (_: InterruptedException) {
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun sendNeutralGamepad(input: DataChannel) {
        // tipo 2 (gamepad): cabeçalho(14) + contagem(1) + 1 quadro(23)
        val bb = inputPacket(38, 2, seq.incrementAndGet())
        bb.put(14, 1)      // 1 quadro
        bb.put(15, 0)      // gamepad index 0
        // botões, eixos e gatilhos ficam em zero (bytes 16..29)
        bb.putInt(30, 1)   // physicality (little-endian)
        bb.put(37, 1)      // virtual physicality (big-endian) = 1
        if (input.state() == DataChannel.State.OPEN) sendBin(input, bb)
    }

    // ---------- observer ----------
    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
            log("ICE: $s")
            if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) connected.countDown()
        }
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gatherDone.countDown()
        }
        override fun onIceCandidate(c: IceCandidate) { localCandidates.add(c) }
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onTrack(t: RtpTransceiver) {
            val track = t.receiver.track()
            log("Trilha recebida: ${track?.kind()}")
            if (track is VideoTrack) track.setEnabled(false) // não queremos imagem
        }
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
            log("Conexão: $s")
            if (!stopped) when (s) {
                PeerConnection.PeerConnectionState.CONNECTED -> onState?.invoke("connected")
                PeerConnection.PeerConnectionState.DISCONNECTED -> onState?.invoke("unstable")
                PeerConnection.PeerConnectionState.FAILED -> onState?.invoke("ended")
                else -> {}
            }
        }
    }

    private fun startStats() {
        statsThread = Thread {
            try {
                while (!stopped) {
                    Thread.sleep(4000)
                    pc?.getStats(RTCStatsCollectorCallback { report ->
                        for (s in report.statsMap.values) {
                            if (s.type == "inbound-rtp") {
                                val kind = (s.members["kind"] ?: s.members["mediaType"]).toString()
                                if (kind == "audio") {
                                    val jd = s.members["jitterBufferDelay"]?.toString()?.toDoubleOrNull()
                                    val je = s.members["jitterBufferEmittedCount"]?.toString()?.toDoubleOrNull()
                                    val avg = if (jd != null && je != null && je > 0) (jd / je * 1000).toInt() else -1
                                    log("áudio: pacotes=${s.members["packetsReceived"]} buffer=${avg}ms")
                                    if (avg >= 0) onLatency?.invoke(avg)
                                }
                            }
                        }
                    })
                }
            } catch (_: InterruptedException) {
            }
        }.also { it.isDaemon = true; it.start() }
    }
}
