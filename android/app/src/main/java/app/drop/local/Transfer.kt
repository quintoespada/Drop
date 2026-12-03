package app.drop.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.net.LinkAddress
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

internal const val TCP_PORT = 38472
internal const val UDP_PORT = 38473
private const val MAX_FRAME = 65_536
internal const val MAX_FILE = 1_099_511_627_776L
private const val BUFFER = 64 * 1024
private const val READ_MS = 180_000
private const val ALIAS = "drop-device-identity-v2"

internal data class Peer(val name: String, val ip: String, val port: Int = TCP_PORT)
internal data class Consent(val allowed: Boolean, val remember: Boolean = false)
internal data class Incoming(val name: String, val size: Long)
internal data class Outgoing(val name: String, val size: Long, val open: () -> InputStream)

internal interface TransferEvents {
    fun pair(peer: Peer, fingerprint: String, code: String): Consent
    fun isTrusted(fingerprint: String): Boolean
    fun trustedCode(code: String?) {}
    fun remember(peer: Peer, fingerprint: String)
    fun allow(peer: Peer, file: Incoming): Boolean
    fun progress(peer: Peer, filename: String, bytes: Long, total: Long, speed: Double, sending: Boolean)
    fun commit(file: Incoming, staged: File)
}

internal class LocalNetwork(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private data class Link(val network: Network, val address: LinkAddress, val wifi: Boolean)

    @Suppress("DEPRECATION")
    private fun links(): List<Link> = manager.allNetworks.flatMap { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@flatMap emptyList()
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            (!wifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return@flatMap emptyList()
        manager.getLinkProperties(network)?.linkAddresses.orEmpty()
            .filter { it.address is Inet4Address && allowedAddress(it.address) }
            .map { Link(network, it, wifi) }
    }.sortedByDescending { it.wifi }

    fun addresses(): Set<Inet4Address> = links().map { it.address.address as Inet4Address }.toSet()
    fun preferredNetwork(): Network? = links().firstOrNull()?.network

    fun eligible(address: InetAddress): Boolean = networkFor(address) != null

    fun networkFor(address: InetAddress): Network? {
        if (address !is Inet4Address || !allowedAddress(address)) return null
        val remote = integer(address)
        return links().firstOrNull { (_, link) ->
            val prefix = link.prefixLength
            if (prefix !in 1..32) return@firstOrNull false
            val mask = -1 shl (32 - prefix)
            val local = integer(link.address)
            local != remote && (local and mask) == (remote and mask)
        }?.network
    }

    fun broadcasts(network: Network): Set<InetAddress> = links().mapNotNull { link ->
        if (link.network != network) return@mapNotNull null
        val prefix = link.address.prefixLength
        if (prefix !in 1..30) return@mapNotNull null
        val broadcast = integer(link.address.address) or (-1 ushr prefix)
        InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(broadcast).array())
    }.toSet()

    private fun integer(address: InetAddress) = ByteBuffer.wrap(address.address).int
    private fun allowedAddress(address: InetAddress) = address.isSiteLocalAddress ||
        address.isLinkLocalAddress
}

internal fun ipv4(value: String): Inet4Address? {
    val parts = value.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
        val n = part.toIntOrNull() ?: return null
        if (n !in 0..255) return null
        bytes[i] = n.toByte()
    }
    return InetAddress.getByAddress(bytes) as Inet4Address
}

internal class Transfer(private val context: Context, private val localNetwork: LocalNetwork) {
    private val identity by lazy { Identity() }

    fun listen(): SSLServerSocket {
        return (identity.ssl.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            needClientAuth = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            try { bind(InetSocketAddress("0.0.0.0", TCP_PORT), 8) }
            catch (failure: Exception) { close(); throw failure }
        }
    }

    fun send(ip: String, file: Outgoing, deviceName: String, events: TransferEvents, claim: (Socket) -> Unit) {
        require(file.size in 0..MAX_FILE) { "Файл слишком большой" }
        val address = ipv4(ip) ?: error("Нужен локальный IPv4-адрес")
        val network = localNetwork.networkFor(address)
            ?: error("Устройство должно быть в той же локальной Wi-Fi сети")
        network.socketFactory.createSocket().use { raw ->
            claim(raw)
            raw.connect(InetSocketAddress(address, TCP_PORT), 8_000)
            val tls = identity.ssl.socketFactory.createSocket(raw, ip, TCP_PORT, true) as SSLSocket
            tls.use { socket ->
                socket.useClientMode = true
                val wire = open(socket, deviceName, events)
                val name = safeName(file.name)
                wire.write(message("offer").put("name", name).put("size", file.size))
                require(wire.read("accept").bool("ok")) { "Получатель отклонил файл" }
                val progress = Progress(wire.peer, name, file.size, true, events)
                val digest = sha256()
                file.open().use { data -> transferBytes(data, wire.output, file.size, digest, progress) }
                wire.write(message("finish").put("sha256", digest.digest().hex()))
                require(wire.read("result").bool("ok")) { "Получатель не смог сохранить файл" }
                progress.report(file.size, true)
            }
        }
    }

    fun receive(socket: SSLSocket, deviceName: String, events: TransferEvents) {
        socket.use {
            require(localNetwork.eligible(socket.inetAddress)) { "Входящее соединение не из локальной сети" }
            val wire = open(socket, deviceName, events)
            val offer = wire.read("offer")
            val offeredName = offer.opt("name") as? String ?: error("Некорректное имя файла")
            require(offeredName.length in 1..240) { "Некорректное имя файла" }
            val bytes = offer.opt("size")
            require(bytes is Int || bytes is Long) { "Некорректный размер файла" }
            val size = (bytes as Number).toLong()
            require(size in 0..MAX_FILE) { "Некорректный размер файла" }
            val file = Incoming(safeName(offeredName), size)
            val canStore = size <= context.cacheDir.usableSpace
            val allowed = canStore && events.allow(wire.peer, file)
            wire.write(message("accept").put("ok", allowed))
            require(allowed) { if (canStore) "Файл отклонён" else "Недостаточно места для файла" }
            val progress = Progress(wire.peer, file.name, size, false, events)
            val partial = File.createTempFile("drop-", ".partial", context.cacheDir)
            try {
                val digest = sha256()
                partial.outputStream().buffered(BUFFER).use { sink ->
                    transferBytes(wire.input, sink, size, digest, progress)
                }
                val expected = wire.read("finish").opt("sha256") as? String
                require(expected == digest.digest().hex()) { "Не совпала контрольная сумма" }
                if (socket.isClosed) throw IllegalStateException("Передача отменена")
                events.commit(file, partial)
            } catch (failure: Exception) {
                runCatching { wire.write(message("result").put("ok", false)) }
                throw failure
            } finally {
                partial.delete()
            }
            // A lost acknowledgement after a local commit must not report failure on the receiver.
            runCatching { wire.write(message("result").put("ok", true)) }
            progress.report(size, true)
        }
    }

    private fun open(socket: SSLSocket, deviceName: String, events: TransferEvents): Wire {
        socket.soTimeout = 10_000
        socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        socket.startHandshake()
        val proof = socket.session.peerCertificates.firstOrNull() as? X509Certificate
            ?: error("У устройства нет сертификата")
        val fingerprint = sha256().digest(proof.encoded).hex()
        require(fingerprint != identity.fingerprint) { "Нельзя подключиться к своему Drop" }
        val code = pairingDigest(identity.fingerprint, fingerprint)
        val wire = Wire(socket)
        wire.write(message("hello").put("name", safeDeviceName(deviceName)).put("version", 1))
        val hello = wire.read("hello")
        socket.soTimeout = READ_MS
        require(hello.opt("version") == 1) { "Несовместимая версия Drop" }
        val remoteName = hello.opt("name") as? String ?: error("Некорректное устройство")
        wire.peer = Peer(safeDeviceName(remoteName), socket.inetAddress.hostAddress ?: "?")
        val trusted = events.isTrusted(fingerprint)
        val answer = if (trusted) Consent(true) else events.pair(wire.peer, fingerprint, code)
        if (trusted) events.trustedCode(code)
        val theirConsent = try {
            wire.write(message("consent").put("ok", answer.allowed))
            wire.read("consent").bool("ok")
        } finally {
            if (trusted) events.trustedCode(null)
        }
        require(answer.allowed && theirConsent) { "На обоих устройствах нужно подтвердить подключение" }
        if (answer.remember) events.remember(wire.peer, fingerprint)
        return wire
    }

    private class Wire(socket: Socket) {
        lateinit var peer: Peer
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), BUFFER))
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), BUFFER))
        fun write(message: JSONObject) {
            val bytes = message.toString().toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..MAX_FRAME) { "Слишком длинное сообщение" }
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        }
        fun read(type: String): JSONObject {
            val length = input.readInt()
            require(length in 1..MAX_FRAME) { "Некорректное сообщение" }
            val data = ByteArray(length)
            input.readFully(data)
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
            val frame = JSONObject(text)
            require(frame.opt("type") == type) { "Некорректная последовательность сообщений" }
            return frame
        }
    }

    private class Progress(
        val peer: Peer, val filename: String, val total: Long, val sending: Boolean, val events: TransferEvents
    ) {
        private val start = System.nanoTime()
        private var last = 0L
        fun report(bytes: Long, force: Boolean = false) {
            val now = System.nanoTime()
            if (!force && now - last < 150_000_000L) return
            last = now
            val seconds = (now - start) / 1_000_000_000.0
            events.progress(peer, filename, bytes, total, if (seconds > 0) bytes / seconds else 0.0, sending)
        }
    }

    private fun transferBytes(
        input: InputStream, output: java.io.OutputStream, size: Long,
        digest: MessageDigest, progress: Progress
    ) {
        val buffer = ByteArray(BUFFER)
        var written = 0L
        progress.report(0, true)
        while (written < size) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - written).toInt())
            if (count < 0) error("Поток завершился раньше заявленного размера")
            if (count == 0) continue
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            written += count
            progress.report(written)
        }
        output.flush()
    }
}

internal fun pairingDigest(a: String, b: String): String =
    sha256().digest(listOf(a, b).sorted().joinToString("").toByteArray(Charsets.US_ASCII)).hex()

internal fun safeName(value: String): String {
    val name = value.map {
        if (it.isISOControl() || CharCategory.FORMAT == it.category || it in "<>:\\/|?*\"") '_' else it
    }.joinToString("").trim().take(180).trimEnd { it.isHighSurrogate() }.trimEnd('.', ' ')
    return if (name.isBlank() || name == "." || name == ".." ||
        name.substringBefore('.').trimEnd().uppercase(java.util.Locale.ROOT)
            .matches(Regex("CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³]"))) "Drop-${name.ifBlank { "file" }}"
    else name
}

internal fun safeDeviceName(value: String): String =
    value.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim().take(48).trimEnd { it.isHighSurrogate() }.ifBlank { "Drop" }

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
private fun sha256() = MessageDigest.getInstance("SHA-256")
private fun message(type: String) = JSONObject().put("type", type)
private fun JSONObject.bool(key: String): Boolean = opt(key) as? Boolean ?: error("Некорректное подтверждение")

private class Identity {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val key: PrivateKey
    private val certificate: X509Certificate
    val fingerprint: String
    val ssl: SSLContext

    init {
        if (!store.containsAlias(ALIAS)) {
            // Conscrypt pads delegated RSA TLS signatures before invoking Android
            // Keystore. Its private-key cipher bridge maps these operations to SIGN
            // with DIGEST_NONE. NoPadding here enables already-padded signatures,
            // not unencrypted traffic or private-key decryption.
            val params = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512, KeyProperties.DIGEST_NONE)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setCertificateSubject(X500Principal("CN=Drop local device"))
                .setCertificateSerialNumber(BigInteger(128, java.security.SecureRandom()).add(BigInteger.ONE))
                .setCertificateNotBefore(Date(1_577_836_800_000L))
                .setCertificateNotAfter(Date(2_524_608_000_000L))
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                initialize(params)
                generateKeyPair()
            }
        }
        key = store.getKey(ALIAS, null) as PrivateKey
        certificate = store.getCertificate(ALIAS) as X509Certificate
        fingerprint = sha256().digest(certificate.encoded).hex()
        val localIdentity = object : X509ExtendedKeyManager() {
            private fun rsa(types: Array<out String>?) = types.orEmpty().any { it.startsWith("RSA") }
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
                if (keyType?.startsWith("RSA") == true) arrayOf(ALIAS) else null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) =
                getClientAliases(keyType, issuers)
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
                if (rsa(keyType)) ALIAS else null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) =
                if (keyType?.startsWith("RSA") == true) ALIAS else null
            // Conscrypt engine-backed sockets call these methods; the inherited
            // implementations return null even when the socket methods have a key.
            override fun chooseEngineClientAlias(
                keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?
            ) = chooseClientAlias(keyType, issuers, null)
            override fun chooseEngineServerAlias(
                keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?
            ) = chooseServerAlias(keyType, issuers, null)
            override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(certificate) else null
            override fun getPrivateKey(alias: String?) = if (alias == ALIAS) key else null
        }
        // A provisional trust manager never authenticates identity by itself.
        // Transfer.open checks trust or obtains matching user confirmations before any file metadata.
        val provisional = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
            private fun check(chain: Array<out X509Certificate>?) {
                val peer = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("Missing peer certificate")
                peer.checkValidity()
            }
        }
        ssl = SSLContext.getInstance("TLS").apply { init(arrayOf(localIdentity), arrayOf(provisional), null) }
    }
}
