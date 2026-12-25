package com.sixgod.musedesk

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.bouncycastle.jce.ECNamedCurveTable
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native Android BLE Peripheral GATT Server implementing Meta's official
 * `meta/muse-gadget-sdk` BLE Setup Protocol v5 (Community Mode).
 */
class MuseBlePairingServer(
    private val context: Context,
    private val config: MuseConfig,
    private val apiClient: MuseApiClient
) {
    companion object {
        private const val TAG = "MuseBlePairing"
        val SERVICE_UUID: UUID = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c")
        val RX_UUID: UUID = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01")
        val TX_UUID: UUID = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val PAIRED_FLAG_COMPANY_ID = 0xFFFF
        private const val CHUNK_MAGIC = 0xFE.toByte()
        private const val MAX_PACKET_BYTES = 160
        private const val MAX_MESSAGE_BYTES = 8192
        private const val PAIRING_VERSION = 5
        private const val PAIRING_MODEL = "hatch_link"
        private const val PAIRING_SUITE = "p256-hkdf-sha256-aes-gcm-v1"
        private const val RECORD_LABEL = "hatch-link ble setup v1"
        private const val SESSION_ID_LABEL = "hatch-link session id v1"
        private const val FIRMWARE_VERSION = "1.0.0"
        private const val BLE_LOCAL_NAME = "MuseGadget-OPPO"
    }

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var txChar: BluetoothGattCharacteristic? = null
    @Volatile private var connectedDevice: BluetoothDevice? = null
    @Volatile private var currentMtu: Int = 163
    @Volatile private var running = false

    private var scope: CoroutineScope? = null
    private val txQueue = LinkedBlockingQueue<ByteArray>()
    private var txThread: Thread? = null

    private var onStatusCb: ((String) -> Unit)? = null
    private var onPairedCb: ((String) -> Unit)? = null
    private var onErrorCb: ((String) -> Unit)? = null

    // Chunk reassembly state
    private val chunkBuf = ByteArrayOutputStream()
    private var chunkTotal = 0
    private var chunkNext = 0

    // Crypto pairing session state
    private val sessionLock = Any()
    private var rxKey: ByteArray? = null
    private var txKey: ByteArray? = null
    private var sessionIdB64: String = ""
    private var rxCounter: Long = 0L
    private var txCounter: Long = 0L
    private var plaintextBlocked = false
    private var pairingConfirmed = false
    private var provisioning = false

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            onStatusCb?.invoke("蓝牙广播中: $BLE_LOCAL_NAME\n请在另一台手机 Muse App → 开发者模式中配对")
        }

        override fun onStartFailure(errorCode: Int) {
            onErrorCb?.invoke("BLE 广播启动失败 (code=$errorCode)")
        }
    }

    @SuppressLint("MissingPermission")
    fun start(
        onStatus: (String) -> Unit,
        onPaired: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        onStatusCb = onStatus
        onPairedCb = onPaired
        onErrorCb = onError

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onError("请先在 OPPO 手机上打开蓝牙")
            return
        }
        val leAdv = adapter.bluetoothLeAdvertiser
        if (leAdv == null) {
            onError("此设备不支持 BLE 外设广播")
            return
        }

        running = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        resetSession()

        try {
            adapter.name = BLE_LOCAL_NAME
        } catch (_: Throwable) {
        }

        val server = btManager.openGattServer(context, gattCallback)
        if (server == null) {
            onError("无法开启 GATT Server")
            return
        }
        gattServer = server

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(
            RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val tx = BluetoothGattCharacteristic(
            TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        tx.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        txChar = tx
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        server.addService(service)

        startTxThread()

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val advData = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .addManufacturerData(PAIRED_FLAG_COMPANY_ID, byteArrayOf(0x00))
            .setIncludeDeviceName(false)
            .build()
        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        advertiser = leAdv
        leAdv.startAdvertising(settings, advData, scanResp, advertiseCallback)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        running = false
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Throwable) {}
        advertiser = null
        try { gattServer?.close() } catch (_: Throwable) {}
        gattServer = null
        connectedDevice = null
        txQueue.clear()
        txThread?.interrupt()
        txThread = null
        scope?.cancel()
        scope = null
        resetSession()
    }

    @SuppressLint("MissingPermission")
    private fun startTxThread() {
        txQueue.clear()
        txThread = Thread({
            while (running) {
                val pkt = try {
                    txQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                val dev = connectedDevice ?: continue
                val srv = gattServer ?: continue
                val ch = txChar ?: continue
                try {
                    @Suppress("DEPRECATION")
                    ch.value = pkt
                    @Suppress("DEPRECATION")
                    srv.notifyCharacteristicChanged(dev, ch, false)
                    Thread.sleep(40)
                } catch (e: Throwable) {
                    Log.w(TAG, "BLE notify failed", e)
                }
            }
        }, "MuseBleTx").apply { start() }
    }

    private fun resetSession() {
        synchronized(sessionLock) {
            rxKey = null
            txKey = null
            sessionIdB64 = ""
            rxCounter = 0L
            txCounter = 0L
            plaintextBlocked = false
            pairingConfirmed = false
            provisioning = false
        }
        resetChunks()
    }

    private fun resetChunks() {
        chunkBuf.reset()
        chunkTotal = 0
        chunkNext = 0
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedDevice = device
                onStatusCb?.invoke("Muse App 已连入蓝牙，等待安全握手...")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (connectedDevice?.address == device.address) {
                    connectedDevice = null
                    resetSession()
                    if (running) {
                        onStatusCb?.invoke("蓝牙连接断开，继续等待 Muse App 配对...")
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            currentMtu = mtu.coerceAtLeast(23)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            if (characteristic.uuid == RX_UUID) {
                val msg = feedChunk(value)
                if (msg != null) {
                    scope?.launch { handleMessage(msg, decrypted = false) }
                }
            }
        }
    }

    private fun feedChunk(packet: ByteArray): ByteArray? {
        if (packet.size < 3 || packet[0] != CHUNK_MAGIC) return packet.copyOf()
        val index = packet[1].toInt() and 0xFF
        val total = packet[2].toInt() and 0xFF
        if (total == 0) {
            resetChunks()
            return null
        }
        if (index == 0 || total != chunkTotal) {
            resetChunks()
            chunkTotal = total
        }
        if (index != chunkNext || index >= chunkTotal) {
            resetChunks()
            return null
        }
        val fragLen = packet.size - 3
        if (chunkBuf.size() + fragLen > MAX_MESSAGE_BYTES) {
            resetChunks()
            return null
        }
        chunkBuf.write(packet, 3, fragLen)
        chunkNext = index + 1
        if (chunkNext < chunkTotal) return null
        val full = chunkBuf.toByteArray()
        resetChunks()
        return full
    }

    private fun sendJson(obj: JSONObject, encrypted: Boolean) {
        val rawText = obj.toString()
        val payloadStr = if (encrypted) {
            val env = encryptRecord(rawText) ?: return
            env.toString()
        } else {
            rawText
        }
        val bytes = payloadStr.toByteArray(Charsets.UTF_8)
        val notifyMax = minOf(maxOf(currentMtu - 3, 20), MAX_PACKET_BYTES)
        val usable = notifyMax - 3
        val total = ((bytes.size + usable - 1) / usable).coerceAtLeast(1)
        for (i in 0 until total) {
            val start = i * usable
            val end = minOf(start + usable, bytes.size)
            val pkt = ByteArray(3 + (end - start))
            pkt[0] = CHUNK_MAGIC
            pkt[1] = i.toByte()
            pkt[2] = total.toByte()
            System.arraycopy(bytes, start, pkt, 3, end - start)
            txQueue.offer(pkt)
        }
    }

    private fun sendStatus(status: String) {
        val obj = JSONObject().put("type", "status").put("status", status)
        if (status == "pairing_confirmed" && config.sdkToken.isNotBlank()) {
            obj.put("sdk_token", config.sdkToken)
        }
        val hasKeys = synchronized(sessionLock) { txKey != null }
        val plainOnly = status in setOf(
            "error_encryption_required",
            "error_pairing_invalid_hello",
            "error_pairing_unavailable",
            "error_pairing_decrypt"
        )
        sendJson(obj, encrypted = hasKeys && !plainOnly)
    }

    private suspend fun handleMessage(raw: ByteArray, decrypted: Boolean) {
        val cmd = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (_: Throwable) {
            sendStatus("error_invalid_command")
            return
        }
        val action = cmd.optString("action")
        val blocked = synchronized(sessionLock) { plaintextBlocked }

        when {
            !decrypted && action == "pairing_client_hello" -> handleHello(cmd)
            !decrypted && action == "pairing_encrypted" -> handleEncrypted(cmd)
            action == "get_device_info" -> sendJson(buildDeviceInfo(), encrypted = false)
            !decrypted && blocked -> Log.w(TAG, "Ignored plaintext after hello: $action")
            !decrypted -> sendStatus("error_encryption_required")
            decrypted && action == "pairing_client_finished" -> handleClientFinished()
            decrypted && action == "wifi_scan" -> handleWifiScan()
            decrypted && (action == "provision_v2" || action == "provision") -> handleProvision(cmd)
            else -> sendStatus("error_unknown_action")
        }
    }

    private fun buildDeviceInfo(): JSONObject {
        return JSONObject().apply {
            put("type", "device_info")
            put("node_id", config.nodeId)
            put("version", FIRMWARE_VERSION)
            put("device_id", config.deviceId)
            put("mac", config.mac)
            put("model", PAIRING_MODEL)
            put("pairing_protocol", PAIRING_VERSION)
            put("pairing_auth", "none")
            put("pairing_auth_epoch", 0)
            put("pairing_policy", "confirm_app")
            put("build_sha", "")
            put("network_ready", true)
        }
    }

    private fun handleHello(cmd: JSONObject) {
        try {
            val ver = cmd.optInt("version", -1)
            if (ver != PAIRING_VERSION ||
                cmd.optString("pairing_auth") != "none" ||
                cmd.optString("pairing_policy") != "confirm_app"
            ) {
                sendStatus("error_pairing_invalid_hello")
                return
            }
            val mobilePub = b64UrlDecode(cmd.optString("mobile_pub"))
            val mobileNonce = b64UrlDecode(cmd.optString("mobile_nonce"))
            if (mobilePub.size != 65 || mobilePub[0] != 0x04.toByte() || mobileNonce.size != 16) {
                sendStatus("error_pairing_invalid_hello")
                return
            }

            val ecSpec = ECNamedCurveTable.getParameterSpec("secp256r1")
            val peerPoint = ecSpec.curve.decodePoint(mobilePub).normalize()
            if (peerPoint.isInfinity) {
                sendStatus("error_pairing_invalid_hello")
                return
            }

            // Ephemeral P-256 keypair
            val rnd = SecureRandom()
            val n = ecSpec.n
            var d: BigInteger
            do {
                d = BigInteger(n.bitLength(), rnd)
            } while (d <= BigInteger.ONE || d >= n)

            val devPubPoint = ecSpec.g.multiply(d).normalize()
            val devicePub = devPubPoint.getEncoded(false) // 65B uncompressed 0x04||X||Y
            val deviceNonce = ByteArray(16).also { rnd.nextBytes(it) }

            val mobilePubB64 = b64UrlEncode(mobilePub)
            val devicePubB64 = b64UrlEncode(devicePub)
            val mobileNonceB64 = b64UrlEncode(mobileNonce)
            val deviceNonceB64 = b64UrlEncode(deviceNonce)

            val transcript = listOf(
                "hatch-link-pairing-v$PAIRING_VERSION",
                "version=$PAIRING_VERSION",
                "initiator_role=mobile",
                "responder_role=link",
                "device_id=${config.deviceId}",
                "node_id=${config.nodeId}",
                "mac=${config.mac}",
                "model=$PAIRING_MODEL",
                "firmware_version=$FIRMWARE_VERSION",
                "selected_cipher_suite=$PAIRING_SUITE",
                "pairing_auth=none",
                "pairing_auth_epoch=0",
                "pairing_policy=confirm_app",
                "confirm_timeout_seconds=0",
                "mobile_pub=$mobilePubB64",
                "device_pub=$devicePubB64",
                "mobile_nonce=$mobileNonceB64",
                "device_nonce=$deviceNonceB64"
            ).joinToString("\n")

            val transcriptHash = sha256(transcript.toByteArray(Charsets.UTF_8))
            val sharedPoint = peerPoint.multiply(d).normalize()
            val ecdhSecret = sharedPoint.affineXCoord.encoded // exact 32 bytes

            val salt = sha256(mobileNonce + deviceNonce + transcriptHash)
            val prk = hkdfExtract(salt, ecdhSecret)
            val sessionSecret = hkdfExpand(prk, RECORD_LABEL.toByteArray(Charsets.UTF_8), 32)
            val m2dKey = hkdfExpand(sessionSecret, "mobile->device".toByteArray(Charsets.UTF_8), 32)
            val d2mKey = hkdfExpand(sessionSecret, "device->mobile".toByteArray(Charsets.UTF_8), 32)
            val sessionId = sha256(
                SESSION_ID_LABEL.toByteArray(Charsets.UTF_8) + transcriptHash + ecdhSecret
            ).copyOf(16)
            val sidB64 = b64UrlEncode(sessionId)

            synchronized(sessionLock) {
                rxKey = m2dKey
                txKey = d2mKey
                sessionIdB64 = sidB64
                rxCounter = 0L
                txCounter = 0L
                plaintextBlocked = true
                pairingConfirmed = false
                provisioning = false
            }

            val ready = JSONObject().apply {
                put("type", "pairing_ready")
                put("version", PAIRING_VERSION)
                put("device_id", config.deviceId)
                put("node_id", config.nodeId)
                put("mac", config.mac)
                put("model", PAIRING_MODEL)
                put("firmware_version", FIRMWARE_VERSION)
                put("pairing_auth", "none")
                put("pairing_auth_epoch", 0)
                put("pairing_policy", "confirm_app")
                put("device_pub", devicePubB64)
                put("device_nonce", deviceNonceB64)
                put("transcript_hash", b64UrlEncode(transcriptHash))
                put("session_id", sidB64)
            }
            sendJson(ready, encrypted = false)
            onStatusCb?.invoke("ECDH 安全握手成功，等待 Muse 下发凭证...")
        } catch (e: Throwable) {
            Log.w(TAG, "Hello error", e)
            resetSession()
            sendStatus("error_pairing_invalid_hello")
        }
    }

    private suspend fun handleEncrypted(env: JSONObject) {
        val plain = decryptRecord(env)
        if (plain == null) {
            resetSession()
            sendStatus("error_pairing_decrypt")
            return
        }
        handleMessage(plain.toByteArray(Charsets.UTF_8), decrypted = true)
    }

    private fun handleClientFinished() {
        synchronized(sessionLock) {
            if (rxCounter != 1L) {
                resetSession()
                sendStatus("error_pairing_decrypt")
                return
            }
            pairingConfirmed = true
        }
        sendStatus("pairing_confirmed")
    }

    private fun handleWifiScan() {
        val net = JSONObject().apply {
            put("ssid", "OPPO-WiFi-Online")
            put("rssi", -42)
            put("auth", "wpa2")
            put("connected", true)
        }
        sendJson(
            JSONObject().put("type", "wifi_scan_result").put("networks", JSONArray().put(net)),
            encrypted = true
        )
    }

    private suspend fun handleProvision(cmd: JSONObject) {
        val at = cmd.optString("access_token")
        val rt = cmd.optString("refresh_token")
        val tokenType = cmd.optString("token_type")
        val apiUrl = cmd.optString("api_url")
        val apiUrlV2 = cmd.optString("api_url_v2")
        val noiseHost = cmd.optString("noise_host")
        val username = cmd.optString("username")
        val prefVm = cmd.optString("preferred_vm_id")

        if (at.isBlank() || rt.isBlank() || tokenType != "device") {
            sendStatus("error_missing_credentials")
            return
        }
        if (!MuseApiClient.isApiAllowed(apiUrl) ||
            !MuseApiClient.isApiAllowed(apiUrlV2) ||
            !MuseApiClient.isNoiseAllowed(noiseHost)
        ) {
            sendStatus("error_invalid_host")
            return
        }
        synchronized(sessionLock) {
            if (!pairingConfirmed) {
                sendStatus("error_pairing_confirm_required")
                return
            }
            if (provisioning) {
                sendStatus("error_operation_in_progress")
                return
            }
            provisioning = true
        }

        sendStatus("wifi_connecting")
        sendStatus("wifi_connected")
        onStatusCb?.invoke("已收到 Muse 凭证，正在验证云端 VM...")

        val root = MuseApiClient.normalizeRoot(apiUrlV2)
        val check = apiClient.fetchVms(at, root)
        if (check.httpStatus == 401) {
            sendStatus("auth_failed")
            onErrorCb?.invoke("凭证验证失败 (HTTP 401)")
            return
        }

        config.accessToken = at
        config.refreshToken = rt
        config.username = username
        config.apiUrlV2 = root
        config.noiseHost = noiseHost.ifBlank { MuseApiClient.DEFAULT_NOISE_HOST }
        if (prefVm.isNotBlank()) config.preferredVmId = prefVm

        sendStatus("auth_ok")
        onPairedCb?.invoke(username.ifBlank { "Muse User" })
    }

    private fun decryptRecord(env: JSONObject): String? {
        synchronized(sessionLock) {
            val key = rxKey ?: return null
            if (env.optString("session_id") != sessionIdB64) return null
            val cnt = env.optString("counter").toLongOrNull() ?: return null
            if (cnt != rxCounter) return null
            return try {
                val ct = b64UrlDecode(env.optString("ciphertext"))
                val tag = b64UrlDecode(env.optString("tag"))
                if (tag.size != 16) return null
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(key, "AES"),
                    GCMParameterSpec(128, recordNonce(0, cnt))
                )
                cipher.updateAAD(recordAad(sessionIdB64, 0, cnt))
                val pt = cipher.doFinal(ct + tag)
                rxCounter += 1L
                String(pt, Charsets.UTF_8)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun encryptRecord(plaintext: String): JSONObject? {
        synchronized(sessionLock) {
            val key = txKey ?: return null
            val cnt = txCounter
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.ENCRYPT_MODE,
                    SecretKeySpec(key, "AES"),
                    GCMParameterSpec(128, recordNonce(1, cnt))
                )
                cipher.updateAAD(recordAad(sessionIdB64, 1, cnt))
                val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                txCounter += 1L
                val ct = sealed.copyOfRange(0, sealed.size - 16)
                val tag = sealed.copyOfRange(sealed.size - 16, sealed.size)
                JSONObject().apply {
                    put("type", "pairing_encrypted")
                    put("session_id", sessionIdB64)
                    put("counter", cnt.toString())
                    put("ciphertext", b64UrlEncode(ct))
                    put("tag", b64UrlEncode(tag))
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun recordNonce(dir: Int, counter: Long): ByteArray {
        val bb = ByteBuffer.allocate(12)
        bb.put(dir.toByte())
        bb.put(0); bb.put(0); bb.put(0)
        bb.putLong(counter)
        return bb.array()
    }

    private fun recordAad(sidB64: String, dir: Int, counter: Long): ByteArray {
        val arrow = if (dir == 0) "m2d" else "d2m"
        return "$RECORD_LABEL|$sidB64|$arrow|$counter".toByteArray(Charsets.UTF_8)
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray = hmacSha256(salt, ikm)

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter.toByte()))
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun b64UrlEncode(data: ByteArray): String =
        Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun b64UrlDecode(s: String): ByteArray =
        Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}
