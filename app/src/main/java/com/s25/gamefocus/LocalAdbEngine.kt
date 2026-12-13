package com.s25.gamefocus

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Base64
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.conscrypt.Conscrypt
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.*
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.*
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.*

object LocalAdbEngine {

    private const val CMD_CNXN = 0x4e584e43
    private const val CMD_OPEN = 0x4e45504f
    private const val CMD_OKAY = 0x59414b4f
    private const val CMD_CLSE = 0x45534c43
    private const val CMD_WRTE = 0x45545257

    @Volatile
    var discoveredConnectPort: Int = -1
        private set

    @Volatile
    var discoveredPairingPort: Int = -1
        private set

    @Volatile
    var isEngineConnected: Boolean = false
        private set

    private var nsdManager: NsdManager? = null
    private var connectDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var pairingDiscoveryListener: NsdManager.DiscoveryListener? = null

    fun startDiscovery(context: Context, onUpdate: () -> Unit) {
        stopDiscovery()
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr

        connectDiscoveryListener = createDiscoveryListener(mgr, "_adb-tls-connect._tcp") { port ->
            discoveredConnectPort = port
            onUpdate()
        }
        pairingDiscoveryListener = createDiscoveryListener(mgr, "_adb-tls-pairing._tcp") { port ->
            discoveredPairingPort = port
            onUpdate()
        }

        try {
            mgr.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener)
            mgr.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener)
        } catch (_: Throwable) {
        }
    }

    fun stopDiscovery() {
        val mgr = nsdManager ?: return
        try {
            connectDiscoveryListener?.let { mgr.stopServiceDiscovery(it) }
        } catch (_: Throwable) {
        }
        try {
            pairingDiscoveryListener?.let { mgr.stopServiceDiscovery(it) }
        } catch (_: Throwable) {
        }
        connectDiscoveryListener = null
        pairingDiscoveryListener = null
    }

    @Suppress("DEPRECATION")
    private fun createDiscoveryListener(
        mgr: NsdManager,
        serviceType: String,
        onPortFound: (Int) -> Unit
    ): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains(serviceType)) {
                    try {
                        mgr.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                if (si.port > 0) onPortFound(si.port)
                            }
                        })
                    } catch (_: Throwable) {
                    }
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                if (service.serviceType.contains("_adb-tls-pairing")) {
                    discoveredPairingPort = -1
                }
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
    }

    private fun getOrCreateIdentity(context: Context): Pair<KeyPair, X509Certificate> {
        val privFile = File(context.filesDir, "s25_adb_priv.der")
        val pubFile = File(context.filesDir, "s25_adb_pub.der")
        val certFile = File(context.filesDir, "s25_adb_cert.der")

        if (privFile.exists() && pubFile.exists() && certFile.exists()) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                val cert = certFile.inputStream().use { cf.generateCertificate(it) as X509Certificate }
                return Pair(KeyPair(pub, priv), cert)
            } catch (_: Throwable) {
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpg.generateKeyPair()
        val now = System.currentTimeMillis()
        val issuer = X500Name("CN=S25FocusGuardPro")
        val builder = JcaX509v3CertificateBuilder(
            issuer,
            BigInteger.valueOf(now),
            Date(now - 86400_000L),
            Date(now + 3650L * 86400_000L),
            issuer,
            kp.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))

        privFile.writeBytes(kp.private.encoded)
        pubFile.writeBytes(kp.public.encoded)
        certFile.writeBytes(cert.encoded)
        return Pair(kp, cert)
    }

    private fun buildTlsSocketFactory(context: Context): SSLSocketFactory {
        val (kp, cert) = getOrCreateIdentity(context)
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("adb", kp.private, charArrayOf(), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val sslCtx = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()).apply {
            init(kmf.keyManagers, trustAll, SecureRandom())
        }
        return sslCtx.socketFactory
    }

    fun testConnection(context: Context): Boolean {
        val out = runShellCommand(context, "echo S25_OK")
        isEngineConnected = out.contains("S25_OK")
        if (isEngineConnected) {
            runShellCommand(context, "setprop service.adb.tcp.port 5555")
        }
        return isEngineConnected
    }

    fun runShellCommand(context: Context, command: String): String {
        val candidatePorts = linkedSetOf<Int>()
        if (discoveredConnectPort > 0) candidatePorts.add(discoveredConnectPort)
        candidatePorts.add(5555)

        for (port in candidatePorts) {
            try {
                val result = if (port == 5555) {
                    Socket().use { raw ->
                        raw.connect(InetSocketAddress("127.0.0.1", 5555), 1200)
                        raw.soTimeout = 3500
                        executeAdbStream(raw, command)
                    }
                } else {
                    val factory = buildTlsSocketFactory(context)
                    Socket().use { raw ->
                        raw.connect(InetSocketAddress("127.0.0.1", port), 1500)
                        val tls = factory.createSocket(raw, "127.0.0.1", port, true) as SSLSocket
                        tls.soTimeout = 4000
                        tls.startHandshake()
                        tls.use { executeAdbStream(it, command) }
                    }
                }
                isEngineConnected = true
                return result
            } catch (_: Throwable) {
            }
        }
        isEngineConnected = false
        return ""
    }

    private fun executeAdbStream(socket: Socket, command: String): String {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())

        // 1. Kirim handshake CNXN
        val banner = "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.UTF_8)
        writePacket(output, CMD_CNXN, 0x01000001, 1048576, banner)

        val cnxnResp = readPacket(input)
        if (cnxnResp.cmd != CMD_CNXN) return ""

        // 2. Buka saluran shell
        val localId = 1
        val dest = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
        writePacket(output, CMD_OPEN, localId, 0, dest)

        val sb = StringBuilder()
        var remoteId = 0
        while (true) {
            val pkt = readPacket(input)
            when (pkt.cmd) {
                CMD_OKAY -> {
                    if (remoteId == 0) remoteId = pkt.arg0
                }
                CMD_WRTE -> {
                    if (remoteId == 0) remoteId = pkt.arg0
                    sb.append(String(pkt.data, Charsets.UTF_8))
                    writePacket(output, CMD_OKAY, localId, remoteId, ByteArray(0))
                }
                CMD_CLSE -> {
                    if (remoteId != 0) {
                        writePacket(output, CMD_CLSE, localId, remoteId, ByteArray(0))
                    }
                    break
                }
            }
        }
        return sb.toString().trim()
    }

    private data class AdbPacket(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun writePacket(out: DataOutputStream, cmd: Int, arg0: Int, arg1: Int, data: ByteArray) {
        var crc = 0
        for (b in data) crc += (b.toInt() and 0xFF)
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(cmd)
            putInt(arg0)
            putInt(arg1)
            putInt(data.size)
            putInt(crc)
            putInt(cmd xor -1)
        }.array()
        out.write(header)
        if (data.isNotEmpty()) out.write(data)
        out.flush()
    }

    private fun readPacket(inp: DataInputStream): AdbPacket {
        val header = ByteArray(24)
        inp.readFully(header)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val len = bb.int
        bb.int // crc
        bb.int // magic
        val data = if (len > 0) ByteArray(len).also { inp.readFully(it) } else ByteArray(0)
        return AdbPacket(cmd, arg0, arg1, data)
    }

    fun pairWithCode(context: Context, port: Int, pairingCode: String): Pair<Boolean, String> {
        return try {
            val factory = buildTlsSocketFactory(context)
            Socket().use { raw ->
                raw.connect(InetSocketAddress("127.0.0.1", port), 3000)
                val tls = factory.createSocket(raw, "127.0.0.1", port, true) as SSLSocket
                tls.soTimeout = 5000
                tls.startHandshake()

                val exported = Conscrypt.exportKeyingMaterial(tls, "adb-label\u0000", null, 64)
                    ?: return Pair(false, "Gagal mengekspor kunci sesi TLS.")

                val secretMaterial = pairingCode.toByteArray(Charsets.UTF_8) + exported
                val hash = MessageDigest.getInstance("SHA-256").digest(secretMaterial)

                val inp = DataInputStream(tls.inputStream)
                val out = DataOutputStream(tls.outputStream)

                // SPAKE25519 Key Exchange
                val scalar = ByteArray(32).also { SecureRandom().nextBytes(it) }
                val myPub = ByteArray(32)
                Ed25519.scalarMultBase(scalar, 0, myPub, 0)
                for (i in 0 until 32) myPub[i] = (myPub[i].toInt() xor hash[i].toInt()).toByte()

                sendPairingPacket(out, 0, myPub)
                val serverPkt = readPairingPacket(inp)
                if (serverPkt.first != 0 || serverPkt.second.size != 32) {
                    return Pair(false, "Kode pairing ditolak perangkat.")
                }

                val shared = ByteArray(32)
                val peerPoint = ByteArray(32)
                for (i in 0 until 32) peerPoint[i] = (serverPkt.second[i].toInt() xor hash[i].toInt()).toByte()
                Ed25519.scalarMult(scalar, 0, peerPoint, 0, shared, 0)

                val aesKey = MessageDigest.getInstance("SHA-256").digest(shared).copyOf(16)
                val peerInfo = buildAndroidRsaPeerInfo(context)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, ByteArray(12)))
                val encryptedPeer = cipher.doFinal(peerInfo)

                sendPairingPacket(out, 1, encryptedPeer)
                val confirm = readPairingPacket(inp)
                if (confirm.first == 1) {
                    testConnection(context)
                    Pair(true, "Berhasil dipasangkan! Engine ADB internal aktif.")
                } else {
                    Pair(false, "Verifikasi kunci publik gagal.")
                }
            }
        } catch (t: Throwable) {
            Pair(false, "Gagal terhubung ke port $port: ${t.message ?: "Pastikan Debugging Nirkabel aktif"}")
        }
    }

    private fun sendPairingPacket(out: DataOutputStream, type: Int, payload: ByteArray) {
        val hdr = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).apply {
            put(1.toByte())
            put(type.toByte())
            putInt(payload.size)
        }.array()
        out.write(hdr)
        out.write(payload)
        out.flush()
    }

    private fun readPairingPacket(inp: DataInputStream): Pair<Int, ByteArray> {
        val hdr = ByteArray(6)
        inp.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        bb.get() // version
        val type = bb.get().toInt()
        val len = bb.int
        val data = ByteArray(len).also { inp.readFully(it) }
        return Pair(type, data)
    }

    private fun buildAndroidRsaPeerInfo(context: Context): ByteArray {
        val (kp, _) = getOrCreateIdentity(context)
        val rsaPub = kp.public as RSAPublicKey
        val mod = rsaPub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(mod.modInverse(r32)).toInt()
        val rr = BigInteger.ONE.shiftLeft(4096).mod(mod)

        val structBuf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        structBuf.putInt(64)
        structBuf.putInt(n0inv)
        structBuf.put(toLittleEndian256(mod))
        structBuf.put(toLittleEndian256(rr))
        structBuf.putInt(rsaPub.publicExponent.toInt())

        val b64Key = Base64.encodeToString(structBuf.array(), Base64.NO_WRAP) + " s25@focusguard\u0000"
        val keyBytes = b64Key.toByteArray(Charsets.UTF_8)

        return ByteArray(8192).apply {
            this[0] = 0
            System.arraycopy(keyBytes, 0, this, 1, minOf(keyBytes.size, 8191))
        }
    }

    private fun toLittleEndian256(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(256)
        var idx = 0
        for (i in raw.indices.reversed()) {
            if (idx >= 256) break
            out[idx++] = raw[i]
        }
        return out
    }
}
