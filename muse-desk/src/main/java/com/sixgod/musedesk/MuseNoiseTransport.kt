package com.sixgod.musedesk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Exact Kotlin port of Meta `meta/muse-gadget-sdk` `Noise_XX_25519_AESGCM_SHA256`
 * + `NoiseTransportFrame` + `ServiceFrame` / `ServiceRequest` / `ServiceResponse`
 * over OkHttp binary WebSocket (`/v1/noise`).
 */
class MuseNoiseTransport {
    companion object {
        const val SERVICE_DAEMON = 0
        const val SERVICE_GADGET = 6
        private const val MAX_CHUNK_PAYLOAD = 65489
        private val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256".toByteArray(Charsets.US_ASCII)
        private val EMPTY_BYTES = ByteArray(0)
    }

    class NoiseStream(
        val streamId: Long,
        private val service: Int,
        private val transport: MuseNoiseTransport
    ) {
        val responseStatus = CompletableDeferred<Int>()
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)

        suspend fun sendBody(data: ByteArray, endBody: Boolean = false) {
            transport.sendBodyChunk(streamId, service, data, endBody)
        }

        internal fun onResponse(status: Int, body: ByteArray, endBody: Boolean) {
            if (!responseStatus.isCompleted) responseStatus.complete(status)
            if (body.isNotEmpty()) chunks.trySend(body)
            if (endBody) chunks.close()
        }

        internal fun onBodyChunk(data: ByteArray, endBody: Boolean) {
            if (data.isNotEmpty()) chunks.trySend(data)
            if (endBody) chunks.close()
        }

        internal fun onReset(reason: String) {
            val ex = IllegalStateException("Muse stream reset: $reason")
            if (!responseStatus.isCompleted) responseStatus.completeExceptionally(ex)
            chunks.close(ex)
        }
    }

    private class CipherState {
        private var key: ByteArray? = null
        private var nonce: Long = 0L

        fun initializeKey(k: ByteArray) {
            key = k.copyOf(32)
            nonce = 0L
        }

        fun hasKey(): Boolean = key != null

        fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
            val k = key ?: return plaintext
            val iv = buildIv(nonce++)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
            if (ad.isNotEmpty()) cipher.updateAAD(ad)
            return cipher.doFinal(plaintext)
        }

        fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
            val k = key ?: return ciphertext
            val iv = buildIv(nonce++)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
            if (ad.isNotEmpty()) cipher.updateAAD(ad)
            return cipher.doFinal(ciphertext)
        }

        private fun buildIv(n: Long): ByteArray {
            val bb = ByteBuffer.allocate(12)
            bb.putInt(0)
            bb.putLong(n)
            return bb.array()
        }
    }

    private class NoiseXXInitiator {
        private val rnd = SecureRandom()
        private val cs = CipherState()
        private var ck: ByteArray
        private var h: ByteArray
        private val ePriv = ByteArray(32)
        private val ePub = ByteArray(32)
        private val sPriv = ByteArray(32)
        private val sPub = ByteArray(32)
        private var rePub = ByteArray(32)

        init {
            val initH = ByteArray(32)
            System.arraycopy(PROTOCOL_NAME, 0, initH, 0, PROTOCOL_NAME.size)
            h = initH
            ck = initH.copyOf()
            mixHash(EMPTY_BYTES) // empty prologue
        }

        fun writeMessage1(): ByteArray {
            X25519.generatePrivateKey(rnd, ePriv)
            X25519.generatePublicKey(ePriv, 0, ePub, 0)
            mixHash(ePub)
            return ePub.copyOf()
        }

        fun readMessage2(msg: ByteArray) {
            if (msg.size < 32 + 48 + 16) throw IllegalArgumentException("Noise msg2 too short: ${msg.size}")
            rePub = msg.copyOfRange(0, 32)
            mixHash(rePub)
            mixKey(dh(ePriv, rePub))

            val encRs = msg.copyOfRange(32, 80)
            val rsPub = decryptAndHash(encRs)
            mixKey(dh(ePriv, rsPub))

            val encPayload = msg.copyOfRange(80, msg.size)
            decryptAndHash(encPayload)
        }

        fun writeMessage3(): Pair<ByteArray, Pair<CipherState, CipherState>> {
            X25519.generatePrivateKey(rnd, sPriv)
            X25519.generatePublicKey(sPriv, 0, sPub, 0)
            val encS = encryptAndHash(sPub)
            mixKey(dh(sPriv, rePub))
            val encPayload = encryptAndHash(EMPTY_BYTES)
            val (k1, k2) = hkdf2(ck, EMPTY_BYTES)
            val send = CipherState().apply { initializeKey(k1) }
            val recv = CipherState().apply { initializeKey(k2) }
            return (encS + encPayload) to (send to recv)
        }

        private fun dh(priv: ByteArray, pub: ByteArray): ByteArray {
            val out = ByteArray(32)
            X25519.calculateAgreement(priv, 0, pub, 0, out, 0)
            return out
        }

        private fun mixHash(data: ByteArray) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(h)
            md.update(data)
            h = md.digest()
        }

        private fun mixKey(ikm: ByteArray) {
            val (newCk, tempK) = hkdf2(ck, ikm)
            ck = newCk
            cs.initializeKey(tempK)
        }

        private fun encryptAndHash(pt: ByteArray): ByteArray {
            val ct = cs.encryptWithAd(h, pt)
            mixHash(ct)
            return ct
        }

        private fun decryptAndHash(ct: ByteArray): ByteArray {
            val pt = cs.decryptWithAd(h, ct)
            mixHash(ct)
            return pt
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
            val temp = hmacSha256(chainingKey, ikm)
            val out1 = hmacSha256(temp, byteArrayOf(1))
            val out2 = hmacSha256(temp, out1 + byteArrayOf(2))
            return out1 to out2
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val sendMutex = Mutex()
    private val nextStreamId = AtomicLong(1L)
    private val closed = AtomicBoolean(false)
    private val streams = ConcurrentHashMap<Long, NoiseStream>()
    private val pendingAssemblies = mutableMapOf<Long, Pair<Int, MutableMap<Int, ByteArray>>>()
    private val rnd = SecureRandom()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var sendCipher: CipherState? = null
    @Volatile private var recvCipher: CipherState? = null

    private var handshakeMsg2Deferred: CompletableDeferred<ByteArray>? = null
    private val openedDeferred = CompletableDeferred<Unit>()

    suspend fun connect(vmUrl: String, vmAuthToken: String) {
        val wsUrl = buildNoiseWsUrl(vmUrl)
        val req = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $vmAuthToken")
            .build()

        val msg2Wait = CompletableDeferred<ByteArray>()
        handshakeMsg2Deferred = msg2Wait

        val socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openedDeferred.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val raw = bytes.toByteArray()
                val waiting = handshakeMsg2Deferred
                if (waiting != null && !waiting.isCompleted) {
                    waiting.complete(raw)
                    return
                }
                handleEncryptedInbound(raw)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = response?.let { "HTTP ${it.code}: ${t.message}" } ?: (t.message ?: "WS failure")
                val ex = IllegalStateException("Noise WS failed: $msg", t)
                if (!openedDeferred.isCompleted) openedDeferred.completeExceptionally(ex)
                if (!msg2Wait.isCompleted) msg2Wait.completeExceptionally(ex)
                failAllStreams(msg)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                failAllStreams("WS closed ($code): $reason")
            }
        })
        ws = socket
        openedDeferred.await()

        val initiator = NoiseXXInitiator()
        val msg1 = initiator.writeMessage1()
        socket.send(msg1.toByteString())

        val msg2 = msg2Wait.await()
        handshakeMsg2Deferred = null
        initiator.readMessage2(msg2)

        val (msg3, ciphers) = initiator.writeMessage3()
        sendCipher = ciphers.first
        recvCipher = ciphers.second
        socket.send(msg3.toByteString())
    }

    suspend fun openStream(
        method: String,
        path: String,
        headers: List<Pair<String, String>> = emptyList(),
        service: Int = SERVICE_DAEMON
    ): NoiseStream {
        val sid = nextStreamId.getAndIncrement()
        val stream = NoiseStream(sid, service, this)
        streams[sid] = stream
        val appReq = encodeApplicationRequest(method, path, headers, EMPTY_BYTES, endBody = false)
        val sf = encodeServiceFrameRequest(sid, appReq)
        sendServiceFrame(service, sf)
        return stream
    }

    suspend fun unaryRequest(
        method: String,
        path: String,
        body: ByteArray,
        headers: List<Pair<String, String>> = emptyList(),
        service: Int = SERVICE_DAEMON
    ): Pair<Int, ByteArray> {
        val sid = nextStreamId.getAndIncrement()
        val stream = NoiseStream(sid, service, this)
        streams[sid] = stream
        val appReq = encodeApplicationRequest(method, path, headers, body, endBody = true)
        val sf = encodeServiceFrameRequest(sid, appReq)
        sendServiceFrame(service, sf)
        val status = stream.responseStatus.await()
        val out = ByteArrayOutputStream()
        for (chunk in stream.chunks) out.write(chunk)
        streams.remove(sid)
        return status to out.toByteArray()
    }

    internal suspend fun sendBodyChunk(streamId: Long, service: Int, data: ByteArray, endBody: Boolean) {
        if (closed.get()) return
        val bc = encodeBodyChunk(data, endBody)
        val sf = encodeServiceFrameBodyChunk(streamId, bc)
        sendServiceFrame(service, sf)
    }

    private suspend fun sendServiceFrame(service: Int, serviceFrameBytes: ByteArray) {
        sendMutex.withLock {
            val socket = ws ?: throw IllegalStateException("Noise socket not connected")
            val cipher = sendCipher ?: throw IllegalStateException("Noise not established")
            val svcReq = encodeServiceRequest(service, serviceFrameBytes)

            val totalChunks = ((svcReq.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD).coerceAtLeast(1)
            val chunkId = if (totalChunks == 1) 0L else rnd.nextLong()
            for (idx in 0 until totalChunks) {
                val start = idx * MAX_CHUNK_PAYLOAD
                val end = minOf(start + MAX_CHUNK_PAYLOAD, svcReq.size)
                val slice = if (svcReq.isEmpty()) EMPTY_BYTES else svcReq.copyOfRange(start, end)
                val transportFrame = encodeNoiseTransportFrame(chunkId, idx, totalChunks, slice)
                val encrypted = cipher.encryptWithAd(EMPTY_BYTES, transportFrame)
                socket.send(encrypted.toByteString())
            }
        }
    }

    private fun handleEncryptedInbound(ciphertext: ByteArray) {
        val cipher = recvCipher ?: return
        try {
            val plainFrame = cipher.decryptWithAd(EMPTY_BYTES, ciphertext)
            val reassembled = decodeAndReassembleNoiseFrame(plainFrame) ?: return
            val svcRespPayload = decodeServiceResponse(reassembled)
            if (svcRespPayload.isEmpty()) return
            dispatchServiceFrame(svcRespPayload)
        } catch (e: Throwable) {
            failAllStreams("Noise decrypt/decode error: ${e.message}")
        }
    }

    private fun failAllStreams(reason: String) {
        closed.set(true)
        for ((_, s) in streams) {
            s.onReset(reason)
        }
        streams.clear()
    }

    fun close() {
        closed.set(true)
        try { ws?.close(1000, "client_close") } catch (_: Throwable) {}
        ws = null
        failAllStreams("closed")
        client.dispatcher.executorService.shutdown()
    }

    private fun buildNoiseWsUrl(vmUrl: String): String {
        val trimmed = vmUrl.trim().trimEnd('/')
        val base = when {
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
            trimmed.startsWith("wss://") || trimmed.startsWith("ws://") -> trimmed
            else -> "wss://$trimmed"
        }
        return if (base.endsWith("/v1/noise")) base else "$base/v1/noise"
    }

    // ---- Lightweight Protobuf Wire Codec (exact match with muse-gadget-sdk) ----

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    private fun writeTag(out: ByteArrayOutputStream, fieldNum: Int, wireType: Int) {
        writeVarint(out, ((fieldNum shl 3) or wireType).toLong())
    }

    private fun writeBytesField(out: ByteArrayOutputStream, fieldNum: Int, data: ByteArray) {
        if (data.isEmpty()) return
        writeTag(out, fieldNum, 2)
        writeVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNum: Int, text: String) {
        if (text.isEmpty()) return
        writeBytesField(out, fieldNum, text.toByteArray(Charsets.UTF_8))
    }

    private fun encodeNoiseTransportFrame(chunkId: Long, index: Int, total: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (chunkId != 0L) { writeTag(out, 1, 0); writeVarint(out, chunkId) }
        if (index != 0) { writeTag(out, 2, 0); writeVarint(out, index.toLong()) }
        if (total != 0) { writeTag(out, 3, 0); writeVarint(out, total.toLong()) }
        writeBytesField(out, 4, payload)
        return out.toByteArray()
    }

    private fun encodeServiceRequest(service: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (service != 0) { writeTag(out, 1, 0); writeVarint(out, service.toLong()) }
        writeBytesField(out, 2, payload)
        return out.toByteArray()
    }

    private fun encodeApplicationRequest(
        verb: String,
        path: String,
        headers: List<Pair<String, String>>,
        body: ByteArray,
        endBody: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeStringField(out, 1, verb)
        writeStringField(out, 2, path)
        for ((k, v) in headers) {
            val h = ByteArrayOutputStream()
            writeStringField(h, 1, k)
            writeStringField(h, 2, v)
            writeBytesField(out, 3, h.toByteArray())
        }
        writeBytesField(out, 4, body)
        if (endBody) { writeTag(out, 5, 0); writeVarint(out, 1L) }
        return out.toByteArray()
    }

    private fun encodeBodyChunk(data: ByteArray, endBody: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        writeBytesField(out, 1, data)
        if (endBody) { writeTag(out, 2, 0); writeVarint(out, 1L) }
        return out.toByteArray()
    }

    private fun encodeServiceFrameRequest(streamId: Long, appReq: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (streamId != 0L) { writeTag(out, 1, 0); writeVarint(out, streamId) }
        writeTag(out, 2, 2); writeVarint(out, appReq.size.toLong()); out.write(appReq)
        return out.toByteArray()
    }

    private fun encodeServiceFrameBodyChunk(streamId: Long, bodyChunk: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (streamId != 0L) { writeTag(out, 1, 0); writeVarint(out, streamId) }
        writeTag(out, 4, 2); writeVarint(out, bodyChunk.size.toLong()); out.write(bodyChunk)
        return out.toByteArray()
    }

    private class ProtoReader(private val data: ByteArray) {
        var pos = 0
        fun hasMore(): Boolean = pos < data.size

        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalStateException("Truncated varint")
        }

        fun readDelimited(): ByteArray {
            val len = readVarint().toInt()
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> pos += 8
                2 -> { val len = readVarint().toInt(); pos += len }
                5 -> pos += 4
                else -> throw IllegalStateException("Unknown wireType $wireType")
            }
        }
    }

    private fun decodeAndReassembleNoiseFrame(raw: ByteArray): ByteArray? {
        val r = ProtoReader(raw)
        var chunkId = 0L
        var chunkIndex = 0
        var totalChunks = 1
        var payload = EMPTY_BYTES
        while (r.hasMore()) {
            val key = r.readVarint().toInt()
            val fn = key ushr 3
            val wt = key and 0x07
            when (fn) {
                1 -> chunkId = r.readVarint()
                2 -> chunkIndex = r.readVarint().toInt()
                3 -> totalChunks = r.readVarint().toInt()
                4 -> payload = r.readDelimited()
                else -> r.skip(wt)
            }
        }
        if (totalChunks <= 1) return payload
        synchronized(pendingAssemblies) {
            val entry = pendingAssemblies.getOrPut(chunkId) { totalChunks to mutableMapOf() }
            entry.second[chunkIndex] = payload
            if (entry.second.size < entry.first) return null
            pendingAssemblies.remove(chunkId)
            val out = ByteArrayOutputStream()
            for (i in 0 until entry.first) {
                out.write(entry.second[i] ?: EMPTY_BYTES)
            }
            return out.toByteArray()
        }
    }

    private fun decodeServiceResponse(raw: ByteArray): ByteArray {
        val r = ProtoReader(raw)
        var payload = EMPTY_BYTES
        while (r.hasMore()) {
            val key = r.readVarint().toInt()
            val fn = key ushr 3
            val wt = key and 0x07
            if (fn == 1 && wt == 2) payload = r.readDelimited() else r.skip(wt)
        }
        return payload
    }

    private fun dispatchServiceFrame(raw: ByteArray) {
        val r = ProtoReader(raw)
        var streamId = 0L
        var respBytes: ByteArray? = null
        var chunkBytes: ByteArray? = null
        var resetBytes: ByteArray? = null
        while (r.hasMore()) {
            val key = r.readVarint().toInt()
            val fn = key ushr 3
            val wt = key and 0x07
            when (fn) {
                1 -> streamId = r.readVarint()
                3 -> respBytes = r.readDelimited()
                4 -> chunkBytes = r.readDelimited()
                5 -> resetBytes = r.readDelimited()
                else -> r.skip(wt)
            }
        }
        val stream = streams[streamId] ?: return
        respBytes?.let {
            val rr = ProtoReader(it)
            var status = 200
            var body = EMPTY_BYTES
            var endBody = false
            while (rr.hasMore()) {
                val k = rr.readVarint().toInt()
                when (k ushr 3) {
                    1 -> status = rr.readVarint().toInt()
                    3 -> body = rr.readDelimited()
                    4 -> endBody = rr.readVarint() != 0L
                    else -> rr.skip(k and 0x07)
                }
            }
            stream.onResponse(status, body, endBody)
        }
        chunkBytes?.let {
            val cr = ProtoReader(it)
            var data = EMPTY_BYTES
            var endBody = false
            while (cr.hasMore()) {
                val k = cr.readVarint().toInt()
                when (k ushr 3) {
                    1 -> data = cr.readDelimited()
                    2 -> endBody = cr.readVarint() != 0L
                    else -> cr.skip(k and 0x07)
                }
            }
            stream.onBodyChunk(data, endBody)
        }
        resetBytes?.let {
            val xr = ProtoReader(it)
            var reason = ""
            while (xr.hasMore()) {
                val k = xr.readVarint().toInt()
                if ((k ushr 3) == 2) reason = String(xr.readDelimited(), Charsets.UTF_8) else xr.skip(k and 0x07)
            }
            streams.remove(streamId)
            stream.onReset(reason.ifBlank { "remote_reset" })
        }
    }
}
