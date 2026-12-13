package com.s25.gamefocus

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Base64
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.conscrypt.Conscrypt
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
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
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.*
import kotlin.concurrent.thread

object LocalAdbEngine {

    private const val PREFS_NAME = "s25_adb_engine_prefs"
    private const val KEY_LAST_CONNECT_PORT = "last_connect_port"
    private const val KEY_LAST_WORKING_HOST = "last_working_host"

    private const val CMD_CNXN = 0x4e584e43
    private const val CMD_AUTH = 0x48545541
    private const val CMD_OPEN = 0x4e45504f
    private const val CMD_OKAY = 0x59414b4f
    private const val CMD_CLSE = 0x45534c43
    private const val CMD_WRTE = 0x45545257

    private const val ADB_AUTH_TOKEN = 1
    private const val ADB_AUTH_SIGNATURE = 2
    private const val ADB_AUTH_RSAPUBLICKEY = 3

    @Volatile
    var discoveredConnectPort: Int = -1
        private set

    @Volatile
    var discoveredPairingPort: Int = -1
        private set

    @Volatile
    var isEngineConnected: Boolean = false
        private set

    @Volatile
    var lastConnectHint: String = ""
        private set

    private val discoveredHosts = CopyOnWriteArraySet<String>().apply {
        add("127.0.0.1")
    }

    @Volatile
    private var lastWorkingHost: String = "127.0.0.1"

    private var nsdManager: NsdManager? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var connectDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var pairingDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var activeConnectInfoCallback: Any? = null
    private var activePairingInfoCallback: Any? = null

    @Volatile
    private var uiUpdateListener: (() -> Unit)? = null

    @Volatile
    private var isDiscovering: Boolean = false

    @Volatile
    private var portWaitLatch: CountDownLatch? = null

    private fun loadSavedState(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (discoveredConnectPort <= 0) {
            val savedPort = prefs.getInt(KEY_LAST_CONNECT_PORT, -1)
            if (savedPort > 0) discoveredConnectPort = savedPort
        }
        val savedHost = prefs.getString(KEY_LAST_WORKING_HOST, null)
        if (!savedHost.isNullOrBlank()) {
            lastWorkingHost = savedHost
            discoveredHosts.add(savedHost)
        }
        collectKernelIpv4Addresses().forEach { discoveredHosts.add(it) }
    }

    private fun saveWorkingEndpoint(context: Context, host: String, port: Int) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (host.isNotBlank()) putString(KEY_LAST_WORKING_HOST, host)
            if (port > 0 && port != 5555) putInt(KEY_LAST_CONNECT_PORT, port)
            apply()
        }
    }

    private fun collectKernelIpv4Addresses(): List<String> {
        val result = mutableListOf("127.0.0.1")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.isNotBlank()) result.add(ip)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    fun startDiscovery(context: Context, onUpdate: () -> Unit) {
        loadSavedState(context)
        uiUpdateListener = onUpdate
        ensureDiscoveryStarted(context)
    }

    private fun ensureDiscoveryStarted(context: Context) {
        if (isDiscovering && connectDiscoveryListener != null) return
        stopDiscoveryInternal(clearListener = false)

        val appCtx = context.applicationContext
        try {
            val wifiMgr = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (multicastLock == null && wifiMgr != null) {
                multicastLock = wifiMgr.createMulticastLock("s25_adb_mdns").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (_: Throwable) {
        }

        val mgr = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr

        connectDiscoveryListener = createDiscoveryListener(mgr, "_adb-tls-connect._tcp", isPairing = false) { port, hosts ->
            discoveredConnectPort = port
            hosts.forEach { if (it.isNotBlank()) discoveredHosts.add(it) }
            saveWorkingEndpoint(appCtx, hosts.firstOrNull { it != "127.0.0.1" } ?: "127.0.0.1", port)
            portWaitLatch?.countDown()
            thread {
                try {
                    testConnection(appCtx)
                    uiUpdateListener?.invoke()
                } catch (_: Throwable) {
                }
            }
        }
        pairingDiscoveryListener = createDiscoveryListener(mgr, "_adb-tls-pairing._tcp", isPairing = true) { port, hosts ->
            discoveredPairingPort = port
            hosts.forEach { if (it.isNotBlank()) discoveredHosts.add(it) }
            try {
                uiUpdateListener?.invoke()
            } catch (_: Throwable) {
            }
        }

        try {
            mgr.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener)
            mgr.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener)
            isDiscovering = true
        } catch (_: Throwable) {
            isDiscovering = false
        }
    }

    fun stopDiscovery() {
        stopDiscoveryInternal(clearListener = true)
    }

    private fun stopDiscoveryInternal(clearListener: Boolean) {
        if (clearListener) {
            uiUpdateListener = null
        }
        isDiscovering = false
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Throwable) {
        }
        val mgr = nsdManager ?: return
        try {
            connectDiscoveryListener?.let { mgr.stopServiceDiscovery(it) }
        } catch (_: Throwable) {
        }
        try {
            pairingDiscoveryListener?.let { mgr.stopServiceDiscovery(it) }
        } catch (_: Throwable) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                (activeConnectInfoCallback as? NsdManager.ServiceInfoCallback)?.let {
                    mgr.unregisterServiceInfoCallback(it)
                }
            } catch (_: Throwable) {
            }
            try {
                (activePairingInfoCallback as? NsdManager.ServiceInfoCallback)?.let {
                    mgr.unregisterServiceInfoCallback(it)
                }
            } catch (_: Throwable) {
            }
        }
        activeConnectInfoCallback = null
        activePairingInfoCallback = null
        connectDiscoveryListener = null
        pairingDiscoveryListener = null
    }

    private fun extractHosts(serviceInfo: NsdServiceInfo): List<String> {
        val list = mutableListOf("127.0.0.1")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                serviceInfo.hostAddresses.forEach { addr ->
                    val raw = addr.hostAddress?.substringBefore('%') ?: ""
                    if (raw.isNotBlank() && !raw.startsWith("fe80")) {
                        list.add(raw)
                    }
                }
            } catch (_: Throwable) {
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                val raw = serviceInfo.host?.hostAddress?.substringBefore('%') ?: ""
                if (raw.isNotBlank()) list.add(raw)
            } catch (_: Throwable) {
            }
        }
        return list
    }

    @Suppress("DEPRECATION")
    private fun createDiscoveryListener(
        mgr: NsdManager,
        serviceType: String,
        isPairing: Boolean,
        onPortFound: (Int, List<String>) -> Unit
    ): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains(serviceType)) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    try {
                        val existing = if (isPairing) activePairingInfoCallback else activeConnectInfoCallback
                        (existing as? NsdManager.ServiceInfoCallback)?.let {
                            try { mgr.unregisterServiceInfoCallback(it) } catch (_: Throwable) {}
                        }
                        val cb = object : NsdManager.ServiceInfoCallback {
                            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                                if (serviceInfo.port > 0) {
                                    onPortFound(serviceInfo.port, extractHosts(serviceInfo))
                                }
                            }
                            override fun onServiceLost() {
                                if (isPairing) discoveredPairingPort = -1
                            }
                            override fun onServiceInfoCallbackUnregistered() {}
                        }
                        if (isPairing) activePairingInfoCallback = cb else activeConnectInfoCallback = cb
                        mgr.registerServiceInfoCallback(service, { it.run() }, cb)
                    } catch (_: Throwable) {
                    }
                } else {
                    try {
                        mgr.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                if (si.port > 0) onPortFound(si.port, extractHosts(si))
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

    private fun waitForConnectPortIfNeeded(context: Context) {
        loadSavedState(context)
        if (discoveredConnectPort > 0 || isLoopbackTcp5555Ready()) return
        val latch = CountDownLatch(1)
        portWaitLatch = latch
        ensureDiscoveryStarted(context)
        try {
            latch.await(2200, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        } finally {
            portWaitLatch = null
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

    fun connectWithManualPort(context: Context, port: Int): Boolean {
        if (port <= 0) return false
        discoveredConnectPort = port
        collectKernelIpv4Addresses().forEach { discoveredHosts.add(it) }
        saveWorkingEndpoint(context, lastWorkingHost, port)
        return testConnection(context)
    }

    fun testConnection(context: Context): Boolean {
        loadSavedState(context)
        waitForConnectPortIfNeeded(context)
        var out = runShellCommand(context, "echo S25_OK")
        if (!out.contains("S25_OK")) {
            val stalePort = discoveredConnectPort
            discoveredConnectPort = -1
            waitForConnectPortIfNeeded(context)
            if (discoveredConnectPort <= 0 && stalePort > 0) {
                discoveredConnectPort = stalePort
            }
            out = runShellCommand(context, "echo S25_OK")
        }

        isEngineConnected = out.contains("S25_OK")
        if (isEngineConnected) {
            lastConnectHint = "Terhubung ($lastWorkingHost)"
            if (!isLoopbackTcp5555Ready() && discoveredConnectPort > 0) {
                switchDaemonToTcp5555(context)
                try { Thread.sleep(1000) } catch (_: Throwable) {}
                val recheck = runShellCommand(context, "echo S25_OK")
                if (recheck.contains("S25_OK")) {
                    isEngineConnected = true
                }
            }
        } else {
            if (discoveredConnectPort <= 0) {
                lastConnectHint = "Wi-Fi memblokir deteksi port otomatis. Masukkan 5 digit Port Koneksi."
            }
        }
        return isEngineConnected
    }

    private fun isLoopbackTcp5555Ready(): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 5555), 500)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun switchDaemonToTcp5555(context: Context) {
        val port = discoveredConnectPort
        if (port <= 0) return
        val hosts = linkedSetOf(lastWorkingHost, "127.0.0.1").apply {
            addAll(collectKernelIpv4Addresses())
            addAll(discoveredHosts)
        }
        for (host in hosts) {
            try {
                val factory = buildTlsSocketFactory(context)
                Socket().use { raw ->
                    raw.connect(InetSocketAddress(host, port), 1500)
                    val tls = factory.createSocket(raw, host, port, true) as SSLSocket
                    tls.soTimeout = 3000
                    tls.startHandshake()
                    tls.use { sock ->
                        val input = DataInputStream(sock.getInputStream())
                        val output = DataOutputStream(sock.getOutputStream())
                        val banner = "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.UTF_8)
                        writePacket(output, CMD_CNXN, 0x01000001, 1048576, banner)
                        var resp = readPacket(input)
                        var sentSig = false
                        while (resp.cmd == CMD_AUTH) {
                            if (resp.arg0 == ADB_AUTH_TOKEN && !sentSig) {
                                val (kp, _) = getOrCreateIdentity(context)
                                val sig = Signature.getInstance("SHA1withRSA").apply {
                                    initSign(kp.private)
                                    update(resp.data)
                                }.sign()
                                writePacket(output, CMD_AUTH, ADB_AUTH_SIGNATURE, 0, sig)
                                sentSig = true
                            } else if (resp.arg0 == ADB_AUTH_TOKEN) {
                                val pubPayload = buildAndroidRsaKeyString(context).toByteArray(Charsets.UTF_8)
                                writePacket(output, CMD_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, pubPayload)
                            }
                            resp = readPacket(input)
                        }
                        if (resp.cmd == CMD_CNXN) {
                            writePacket(output, CMD_OPEN, 1, 0, "tcpip:5555\u0000".toByteArray(Charsets.UTF_8))
                            readPacket(input)
                            return
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun runShellCommand(context: Context, command: String): String {
        val kernelIps = collectKernelIpv4Addresses()
        val hosts = linkedSetOf(lastWorkingHost, "127.0.0.1").apply {
            addAll(kernelIps)
            addAll(discoveredHosts)
        }

        // 1. Prioritaskan jalur lokal TCP 5555 (tetap jalan saat Wi-Fi dimatikan & pakai 5G)
        for (host in hosts) {
            try {
                val result = Socket().use { raw ->
                    raw.connect(InetSocketAddress(host, 5555), 800)
                    raw.soTimeout = 2500
                    executeAdbStream(context, raw, command)
                }
                if (result.isNotEmpty() || command.isEmpty()) {
                    lastWorkingHost = host
                    isEngineConnected = true
                    return result
                }
            } catch (_: Throwable) {
            }
        }

        // 2. Jalur TLS Debugging Nirkabel pada port aktif (IP Wi-Fi maupun 127.0.0.1)
        val port = discoveredConnectPort
        if (port > 0) {
            var lastTlsErr = ""
            for (host in hosts) {
                try {
                    val factory = buildTlsSocketFactory(context)
                    val result = Socket().use { raw ->
                        raw.connect(InetSocketAddress(host, port), 1500)
                        val tls = factory.createSocket(raw, host, port, true) as SSLSocket
                        tls.soTimeout = 3500
                        tls.startHandshake()
                        tls.use { executeAdbStream(context, it, command) }
                    }
                    lastWorkingHost = host
                    saveWorkingEndpoint(context, host, port)
                    isEngineConnected = true
                    return result
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    lastTlsErr = "$host:$port ($msg)"
                }
            }
            if (lastTlsErr.isNotBlank()) {
                lastConnectHint = "Port $port gagal: $lastTlsErr. Cek nomor port terbaru atau ulangi Setup Awal (1x)."
            }
        }

        isEngineConnected = false
        return ""
    }

    private fun executeAdbStream(context: Context, socket: Socket, command: String): String {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())

        val banner = "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.UTF_8)
        writePacket(output, CMD_CNXN, 0x01000001, 1048576, banner)

        var resp = readPacket(input)
        var sentSignature = false
        while (resp.cmd == CMD_AUTH) {
            if (resp.arg0 == ADB_AUTH_TOKEN && !sentSignature) {
                val (kp, _) = getOrCreateIdentity(context)
                val sig = Signature.getInstance("SHA1withRSA").apply {
                    initSign(kp.private)
                    update(resp.data)
                }.sign()
                writePacket(output, CMD_AUTH, ADB_AUTH_SIGNATURE, 0, sig)
                sentSignature = true
            } else if (resp.arg0 == ADB_AUTH_TOKEN) {
                val pubPayload = buildAndroidRsaKeyString(context).toByteArray(Charsets.UTF_8)
                writePacket(output, CMD_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, pubPayload)
            }
            resp = readPacket(input)
        }
        if (resp.cmd != CMD_CNXN) return ""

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
        bb.int
        bb.int
        val data = if (len > 0) ByteArray(len).also { inp.readFully(it) } else ByteArray(0)
        return AdbPacket(cmd, arg0, arg1, data)
    }

    fun pairWithCode(context: Context, port: Int, pairingCode: String): Pair<Boolean, String> {
        val hosts = linkedSetOf("127.0.0.1").apply {
            addAll(collectKernelIpv4Addresses())
            addAll(discoveredHosts)
        }
        var lastErr = "Pastikan Debugging Nirkabel aktif"
        for (host in hosts) {
            try {
                val factory = buildTlsSocketFactory(context)
                Socket().use { raw ->
                    raw.connect(InetSocketAddress(host, port), 2500)
                    val tls = factory.createSocket(raw, host, port, true) as SSLSocket
                    tls.soTimeout = 5000
                    tls.startHandshake()

                    val exported = Conscrypt.exportKeyingMaterial(tls, "adb-label\u0000", null, 64)
                        ?: return Pair(false, "Gagal mengekspor kunci sesi TLS.")

                    val secretMaterial = pairingCode.toByteArray(Charsets.UTF_8) + exported
                    val pwHash = MessageDigest.getInstance("SHA-512").digest(secretMaterial)
                    val wScalar = Ed25519Math.scalarFromLittleEndian(pwHash)
                    val wBytes = Ed25519Math.scalarToLittleEndian32(wScalar)

                    val xBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
                    val xScalar = Ed25519Math.scalarFromLittleEndian(xBytes)

                    val pointT = Ed25519Math.pointAdd(
                        Ed25519Math.scalarMult(xScalar, Ed25519Math.basePoint()),
                        Ed25519Math.scalarMult(wScalar, Ed25519Math.pointM())
                    )
                    val msgT = Ed25519Math.encodePoint(pointT)

                    val inp = DataInputStream(tls.inputStream)
                    val out = DataOutputStream(tls.outputStream)

                    sendPairingPacket(out, 0, msgT)
                    val serverPkt = readPairingPacket(inp)
                    if (serverPkt.first != 0 || serverPkt.second.size != 32) {
                        return Pair(false, "Kode pairing ditolak perangkat.")
                    }

                    val msgS = serverPkt.second
                    val pointS = Ed25519Math.decodePoint(msgS)
                    val wN = Ed25519Math.scalarMult(wScalar, Ed25519Math.pointN())
                    val sMinusWN = Ed25519Math.pointAdd(pointS, Ed25519Math.pointNegate(wN))
                    val pointK = Ed25519Math.scalarMult(xScalar, sMinusWN)
                    val msgK = Ed25519Math.encodePoint(pointK)

                    val transcript = ByteArrayOutputStream().apply {
                        writeLengthPrefixed("adb pairing client".toByteArray(Charsets.UTF_8))
                        writeLengthPrefixed("adb pairing server".toByteArray(Charsets.UTF_8))
                        writeLengthPrefixed(msgT)
                        writeLengthPrefixed(msgS)
                        writeLengthPrefixed(msgK)
                        writeLengthPrefixed(wBytes)
                    }.toByteArray()

                    val aesKey = MessageDigest.getInstance("SHA-512").digest(transcript).copyOf(16)
                    val peerInfo = buildAndroidRsaPeerInfo(context)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, ByteArray(12)))
                    val encryptedPeer = cipher.doFinal(peerInfo)

                    sendPairingPacket(out, 1, encryptedPeer)
                    val confirm = readPairingPacket(inp)
                    if (confirm.first == 1) {
                        lastWorkingHost = host
                        try { Thread.sleep(700) } catch (_: Throwable) {}
                        testConnection(context)
                        return Pair(true, "Berhasil dipasangkan! Berikutnya cukup 1-klik tanpa kode.")
                    } else {
                        return Pair(false, "Verifikasi kunci publik gagal.")
                    }
                }
            } catch (t: Throwable) {
                lastErr = t.message ?: lastErr
            }
        }
        return Pair(false, "Gagal terhubung ke port $port: $lastErr")
    }

    private fun ByteArrayOutputStream.writeLengthPrefixed(data: ByteArray) {
        val lenBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(data.size.toLong()).array()
        write(lenBytes)
        write(data)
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
        bb.get()
        val type = bb.get().toInt()
        val len = bb.int
        val data = ByteArray(len).also { inp.readFully(it) }
        return Pair(type, data)
    }

    private fun buildAndroidRsaKeyString(context: Context): String {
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

        return Base64.encodeToString(structBuf.array(), Base64.NO_WRAP) + " s25@focusguard\u0000"
    }

    private fun buildAndroidRsaPeerInfo(context: Context): ByteArray {
        val keyBytes = buildAndroidRsaKeyString(context).toByteArray(Charsets.UTF_8)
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

    private object Ed25519Math {
        data class Point(val x: BigInteger, val y: BigInteger)

        private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val D: BigInteger = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val SQRT_M1: BigInteger = BigInteger.valueOf(2)
            .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
        private val EXP_P5_8: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)

        private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE)

        private val BASE: Point by lazy {
            val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val bx = recoverX(by, false)
            Point(bx, by)
        }

        private val M_POINT: Point by lazy {
            decodePoint(hexToBytes("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))
        }

        private val N_POINT: Point by lazy {
            decodePoint(hexToBytes("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))
        }

        fun basePoint(): Point = BASE
        fun pointM(): Point = M_POINT
        fun pointN(): Point = N_POINT

        fun scalarFromLittleEndian(leBytes: ByteArray): BigInteger {
            val be = ByteArray(leBytes.size)
            for (i in leBytes.indices) be[i] = leBytes[leBytes.size - 1 - i]
            return BigInteger(1, be).mod(L)
        }

        fun scalarToLittleEndian32(s: BigInteger): ByteArray {
            val modS = s.mod(L)
            val out = ByteArray(32)
            for (i in 0 until 32) {
                out[i] = modS.shiftRight(i * 8).toByte()
            }
            return out
        }

        fun encodePoint(pt: Point): ByteArray {
            val out = ByteArray(32)
            val yNorm = pt.y.mod(P)
            val xNorm = pt.x.mod(P)
            for (i in 0 until 32) {
                out[i] = yNorm.shiftRight(i * 8).toByte()
            }
            if (xNorm.testBit(0)) {
                out[31] = (out[31].toInt() or 0x80).toByte()
            }
            return out
        }

        fun decodePoint(encoded: ByteArray): Point {
            val copy = encoded.copyOf(32)
            val xOdd = ((copy[31].toInt() ushr 7) and 1) == 1
            copy[31] = (copy[31].toInt() and 0x7F).toByte()
            val be = ByteArray(32)
            for (i in 0 until 32) be[i] = copy[31 - i]
            val y = BigInteger(1, be).mod(P)
            val x = recoverX(y, xOdd)
            return Point(x, y)
        }

        private fun recoverX(y: BigInteger, odd: Boolean): BigInteger {
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
            val v3 = v.pow(3).mod(P)
            val v7 = v3.multiply(v3).multiply(v).mod(P)
            var x = u.multiply(v3).mod(P).multiply(u.multiply(v7).mod(P).modPow(EXP_P5_8, P)).mod(P)
            val check = v.multiply(x).mod(P).multiply(x).mod(P)
            if (check != u) {
                x = x.multiply(SQRT_M1).mod(P)
            }
            if (x.testBit(0) != odd) {
                x = P.subtract(x).mod(P)
            }
            return x
        }

        fun pointNegate(pt: Point): Point = Point(P.subtract(pt.x).mod(P), pt.y.mod(P))

        fun pointAdd(p1: Point, p2: Point): Point {
            val a = p1.x.multiply(p2.x).mod(P)
            val b = p1.y.multiply(p2.y).mod(P)
            val c = D.multiply(a).mod(P).multiply(b).mod(P)
            val xNum = p1.x.multiply(p2.y).add(p1.y.multiply(p2.x)).mod(P)
            val xDen = BigInteger.ONE.add(c).mod(P).modInverse(P)
            val yNum = b.add(a).mod(P)
            val yDen = BigInteger.ONE.subtract(c).mod(P).modInverse(P)
            return Point(xNum.multiply(xDen).mod(P), yNum.multiply(yDen).mod(P))
        }

        fun scalarMult(k: BigInteger, base: Point): Point {
            var acc = IDENTITY
            val scalar = k.mod(L)
            for (i in scalar.bitLength() - 1 downTo 0) {
                acc = pointAdd(acc, acc)
                if (scalar.testBit(i)) {
                    acc = pointAdd(acc, base)
                }
            }
            return acc
        }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
    }
}
