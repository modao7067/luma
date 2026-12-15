package io.github.modao7067.luma.gui.runtime

import io.github.modao7067.luma.gui.i18n.tr

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

internal object MediaByteReader {
    private val baseHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .cache(null)
            .build()
    }

    private val directPublicClient: OkHttpClient by lazy {
        baseHttpClient.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .dns(PrivateAddressBlockingDns(Dns.SYSTEM))
            .socketFactory(PrivateAddressBlockingSocketFactory())
            .build()
    }

    private val directPrivateAllowedClient: OkHttpClient by lazy {
        baseHttpClient.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .build()
    }

    private class PrivateAddressBlockingDns(private val delegate: Dns) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = delegate.lookup(hostname)
            if (addresses.isEmpty() || addresses.any(::isPrivateOrReservedAddress)) {
                throw UnknownHostException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
            }
            return addresses
        }
    }

    private class ValidatingSocket(
        private val onValidatedConnect: ((InetSocketAddress) -> Unit)? = null,
    ) : Socket() {
        private fun check(endpoint: SocketAddress?) {
            val inet = endpoint as? InetSocketAddress ?: return
            val address = inet.address
                ?: throw IOException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
            if (isPrivateOrReservedAddress(address)) {
                throw IOException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
            }
            onValidatedConnect?.invoke(inet)
        }

        override fun connect(endpoint: SocketAddress?) {
            check(endpoint)
            super.connect(endpoint)
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            check(endpoint)
            super.connect(endpoint, timeout)
        }
    }

    private class PrivateAddressBlockingSocketFactory(
        private val onValidatedConnect: ((InetSocketAddress) -> Unit)? = null,
    ) : SocketFactory() {
        private fun validateAddress(address: InetAddress) {
            if (isPrivateOrReservedAddress(address)) {
                throw IOException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
            }
        }

        override fun createSocket(): Socket = ValidatingSocket(onValidatedConnect)

        override fun createSocket(host: String, port: Int): Socket {
            val addresses = InetAddress.getAllByName(host)
            if (addresses.isEmpty() || addresses.any(::isPrivateOrReservedAddress)) {
                throw IOException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
            }
            return createSocket(addresses[0], port)
        }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
            val addresses = InetAddress.getAllByName(host)
            if (addresses.isEmpty() || addresses.any(::isPrivateOrReservedAddress)) {
                throw IOException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
            }
            return createSocket(addresses[0], port, localHost, localPort)
        }

        override fun createSocket(host: InetAddress, port: Int): Socket {
            validateAddress(host)
            return ValidatingSocket(onValidatedConnect).apply { connect(InetSocketAddress(host, port)) }
        }

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
            validateAddress(address)
            return ValidatingSocket(onValidatedConnect).apply {
                bind(InetSocketAddress(localAddress, localPort))
                connect(InetSocketAddress(address, port))
            }
        }
    }

    private fun parseIpv4NumericPart(part: String): Long? {
        if (part.isEmpty()) return null
        return when {
            part.startsWith("0x", ignoreCase = true) -> {
                val hex = part.substring(2)
                if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val trimmed = hex.trimStart('0').ifEmpty { "0" }
                if (trimmed.length > 8) null else trimmed.toLongOrNull(16)
            }
            part.length > 1 && part[0] == '0' -> {
                if (!part.all { it in '0'..'7' }) return null
                val trimmed = part.trimStart('0').ifEmpty { "0" }
                if (trimmed.length > 11) null else trimmed.toLongOrNull(8)
            }
            else -> {
                if (!part.all(Char::isDigit)) return null
                val trimmed = part.trimStart('0').ifEmpty { "0" }
                if (trimmed.length > 10) null else trimmed.toLongOrNull(10)
            }
        }
    }

    private fun parseCanonicalIpOrNull(host: String): InetAddress? {
        val bare = host.removePrefix("[").removeSuffix("]")
        if (bare.isEmpty()) return null
        if (':' in bare) return runCatching { InetAddress.getByName(bare) }.getOrNull()
        val parts = bare.split('.')
        if (parts.isEmpty() || parts.size > 4) return null
        val values = parts.map { parseIpv4NumericPart(it) ?: return null }
        val last = values.last()
        val limit = 1L shl (8 * (5 - values.size))
        if (last < 0L || last >= limit) return null
        for (i in 0 until values.size - 1) {
            if (values[i] < 0L || values[i] > 255L) return null
        }
        var ipv4 = last
        for (i in 0 until values.size - 1) {
            ipv4 += values[i] shl (8 * (3 - i))
        }
        val bytes = byteArrayOf(
            ((ipv4 ushr 24) and 0xFF).toByte(),
            ((ipv4 ushr 16) and 0xFF).toByte(),
            ((ipv4 ushr 8) and 0xFF).toByte(),
            (ipv4 and 0xFF).toByte(),
        )
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    private fun isBlockedHostLiteralOrLocal(host: String): Boolean {
        val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (normalized == "localhost" || normalized.endsWith(".localhost")) return true
        val literal = parseCanonicalIpOrNull(normalized) ?: return false
        return isPrivateOrReservedAddress(literal)
    }
    internal fun isPrivateOrReservedIpv4(b0: Int, b1: Int, b2: Int): Boolean =
        b0 == 0 ||
            b0 == 10 ||
            (b0 == 100 && (b1 and 0xC0) == 64) ||
            b0 == 127 ||
            (b0 == 169 && b1 == 254) ||
            (b0 == 172 && (b1 and 0xF0) == 16) ||
            (b0 == 192 && b1 == 0 && b2 == 0) ||
            (b0 == 192 && b1 == 0 && b2 == 2) ||
            (b0 == 192 && b1 == 168) ||
            (b0 == 198 && (b1 and 0xFE) == 18) ||
            (b0 == 198 && b1 == 51 && b2 == 100) ||
            (b0 == 203 && b1 == 0 && b2 == 113) ||
            b0 >= 224

    internal fun isPrivateOrReservedAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return true
        val raw = address.address
        if (raw.size == 4) {
            return isPrivateOrReservedIpv4(raw[0].toInt() and 0xFF, raw[1].toInt() and 0xFF, raw[2].toInt() and 0xFF)
        }
        if (raw.size == 16) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            val b2 = raw[2].toInt() and 0xFF
            val b3 = raw[3].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return true
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
            if (b0 == 0xFF) return true
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return true
            val firstTenZero = (0 until 10).all { raw[it].toInt() == 0 }
            val isV4Mapped = firstTenZero && (raw[10].toInt() and 0xFF) == 0xFF && (raw[11].toInt() and 0xFF) == 0xFF
            val isV4Compat = firstTenZero && raw[10].toInt() == 0 && raw[11].toInt() == 0
            val isNat64 = b0 == 0 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && (4 until 12).all { raw[it].toInt() == 0 }
            if (isV4Mapped || isV4Compat || isNat64) {
                return isPrivateOrReservedIpv4(raw[12].toInt() and 0xFF, raw[13].toInt() and 0xFF, raw[14].toInt() and 0xFF)
            }
        }
        return false
    }

    internal fun checkRedirectAllowed(fromProtocol: String, toProtocol: String) {
        if (fromProtocol == "https" && toProtocol == "http") {
            throw IOException(tr("禁止从 HTTPS 重定向降级到 HTTP", "HTTPS to HTTP redirect downgrade is not allowed"))
        }
    }

    class HttpStreamResponse(
        val input: InputStream,
        val mimeType: String,
        val contentLength: Long?,
    )

    fun <T> readHttpStream(
        reference: String,
        cwd: String?,
        fallbackMime: String,
        allowHttp: (String) -> Boolean = { true },
        allowPrivateNetwork: Boolean = false,
        consume: (HttpStreamResponse) -> T,
    ): T = readHttpStreamWithNetworkHooks(
        reference = reference,
        cwd = cwd,
        fallbackMime = fallbackMime,
        allowHttp = allowHttp,
        allowPrivateNetwork = allowPrivateNetwork,
        consume = consume,
    )

    internal fun <T> readHttpStreamWithNetworkHooks(
        reference: String,
        cwd: String?,
        fallbackMime: String,
        allowHttp: (String) -> Boolean = { true },
        allowPrivateNetwork: Boolean = false,
        dns: Dns = Dns.SYSTEM,
        proxySelector: ProxySelector? = null,
        onValidatedConnect: ((InetSocketAddress) -> Unit)? = null,
        consume: (HttpStreamResponse) -> T,
    ): T {
        val source = MediaSourcePolicy.relativeHttp(reference, cwd)
        if (!source.startsWith("https:") && !source.startsWith("http:")) {
            throw IOException(tr("不支持此资源地址", "Unsupported resource URL"))
        }
        var mime = fallbackMime
        val initialUri = try {
            URI(source.replace(" ", "%20"))
        } catch (_: Exception) {
            throw IOException(tr("不支持此资源地址", "Unsupported resource URL"))
        }
        if (initialUri.rawUserInfo != null) throw IOException(tr("不支持此资源地址", "Unsupported resource URL"))
        var currentUrl = initialUri.toASCIIString().toHttpUrlOrNull()
            ?: throw IOException(tr("不支持此资源地址", "Unsupported resource URL"))
        var redirects = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (currentUrl.scheme !in setOf("http", "https") || currentUrl.username.isNotEmpty() || currentUrl.password.isNotEmpty() || currentUrl.host.isBlank()) {
                throw IOException(tr("不支持此资源地址", "Unsupported resource URL"))
            }
            if (currentUrl.scheme == "http" && !allowHttp(currentUrl.host)) {
                throw IOException(tr("此 HTTP 明文地址被应用安全策略阻止，请使用 HTTPS 来源", "Cleartext HTTP URL blocked by app security policy; use HTTPS"))
            }
            val selector = proxySelector ?: ProxySelector.getDefault()
            val selectedProxy = runCatching { selector?.select(currentUrl.toUri())?.firstOrNull() }.getOrNull() ?: Proxy.NO_PROXY
            val client = if (!allowPrivateNetwork) {
                if (isBlockedHostLiteralOrLocal(currentUrl.host)) {
                    throw IOException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
                }
                if (selectedProxy.type() == Proxy.Type.DIRECT) {
                    if (dns === Dns.SYSTEM && onValidatedConnect == null) {
                        directPublicClient
                    } else {
                        directPublicClient.newBuilder()
                            .dns(PrivateAddressBlockingDns(dns))
                            .socketFactory(PrivateAddressBlockingSocketFactory(onValidatedConnect))
                            .build()
                    }
                } else {
                    val localAddresses = try {
                        dns.lookup(currentUrl.host)
                    } catch (_: UnknownHostException) {
                        emptyList()
                    }
                    if (localAddresses.any(::isPrivateOrReservedAddress)) {
                        throw IOException(tr("禁止访问本机或内网资源地址", "Access to loopback or private network addresses is not allowed"))
                    }
                    baseHttpClient.newBuilder()
                        .proxy(selectedProxy)
                        .build()
                }
            } else {
                if (selectedProxy.type() == Proxy.Type.DIRECT) {
                    if (dns === Dns.SYSTEM) directPrivateAllowedClient
                    else directPrivateAllowedClient.newBuilder().dns(dns).build()
                } else {
                    baseHttpClient.newBuilder()
                        .proxy(selectedProxy)
                        .let { if (dns === Dns.SYSTEM) it else it.dns(dns) }
                        .build()
                }
            }
            val call = client.newCall(Request.Builder().url(currentUrl).build())
            call.execute().use { response ->
                val status = response.code
                if (status in setOf(301, 302, 303, 307, 308)) {
                    if (++redirects > 5) throw IOException(tr("资源重定向过多", "Too many redirects"))
                    val location = response.header("Location")
                        ?: throw IOException(tr("资源重定向无效", "Invalid redirect target"))
                    val resolvedUri = runCatching { currentUrl.toUri().resolve(location.replace(" ", "%20")) }.getOrNull()
                    if (resolvedUri?.rawUserInfo != null) throw IOException(tr("不支持此资源地址", "Unsupported resource URL"))
                    val nextUrl = currentUrl.resolve(location)
                        ?: throw IOException(tr("资源重定向无效", "Invalid redirect target"))
                    checkRedirectAllowed(currentUrl.scheme, nextUrl.scheme)
                    currentUrl = nextUrl
                    return@use
                }
                if (status !in 200..299) throw IOException(tr("资源暂不可读（HTTP $status）", "Resource unavailable (HTTP $status)"))
                val body = response.body
                val contentLength = body.contentLength().takeIf { it >= 0L }
                response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                    ?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                    ?.let { mime = it }
                var eofReached = false
                val stream = object : FilterInputStream(body.byteStream()) {
                    override fun read(): Int {
                        val value = super.read()
                        if (value < 0) eofReached = true
                        return value
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val count = super.read(b, off, len)
                        if (count < 0) eofReached = true
                        return count
                    }
                }
                try {
                    return consume(HttpStreamResponse(stream, mime, contentLength))
                } finally {
                    if (!eofReached) {
                        call.cancel()
                    }
                    runCatching { stream.close() }
                }
            }
        }
    }

    fun read(reference: String, cwd: String?, destination: File, fallbackMime: String,
             imported: () -> File?, guest: (String, File, Long) -> Unit, allowHttp: (String) -> Boolean = { true }, limit: Long = MediaSourcePolicy.MAX_BYTES,
             managedRootProtected: (() -> String?)? = null, allowPrivateNetwork: Boolean = false): String =
        readWithNetworkHooks(reference, cwd, destination, fallbackMime, imported, guest, allowHttp, limit, managedRootProtected, allowPrivateNetwork)

    internal fun readWithNetworkHooks(
        reference: String,
        cwd: String?,
        destination: File,
        fallbackMime: String,
        imported: () -> File?,
        guest: (String, File, Long) -> Unit,
        allowHttp: (String) -> Boolean = { true },
        limit: Long = MediaSourcePolicy.MAX_BYTES,
        managedRootProtected: (() -> String?)? = null,
        allowPrivateNetwork: Boolean = false,
        dns: Dns = Dns.SYSTEM,
        proxySelector: ProxySelector? = null,
        onValidatedConnect: ((InetSocketAddress) -> Unit)? = null,
    ): String {
        val source = MediaSourcePolicy.relativeHttp(reference, cwd)
        var mime = fallbackMime
        when {
            source.startsWith("data:") -> {
                val comma = source.indexOf(',')
                if (comma < 0) throw IOException(tr("内嵌资源格式不完整", "Incomplete inline data URI"))
                val descriptor = source.substring(5, comma)
                mime = descriptor.substringBefore(';').ifBlank { mime }
                val base64 = descriptor.split(';').any { it.equals("base64", true) }
                val maximum = if (base64) limit * 4 / 3 + 4096 else limit * 3
                if (source.length - comma - 1 > maximum) throw IOException(limitMessage(limit))
                val raw = DataInput(source, comma + 1, base64)
                if (base64) {
                    try {
                        Base64.getDecoder().wrap(raw).use { copy(it, destination, limit) }
                        if (raw.read() != -1) throw IOException(tr("内嵌资源编码损坏", "Corrupted inline resource encoding"))
                    } catch (_: IllegalArgumentException) { throw IOException(tr("内嵌资源编码损坏", "Corrupted inline resource encoding")) }
                } else raw.use { copy(it, destination, limit) }
            }
            source.startsWith("https:") || source.startsWith("http:") -> {
                return readHttpStreamWithNetworkHooks(
                    reference = source,
                    cwd = null,
                    fallbackMime = mime,
                    allowHttp = allowHttp,
                    allowPrivateNetwork = allowPrivateNetwork,
                    dns = dns,
                    proxySelector = proxySelector,
                    onValidatedConnect = onValidatedConnect,
                ) { response ->
                    val contentLength = response.contentLength
                    if (contentLength != null && contentLength > limit) throw IOException(limitMessage(limit))
                    copy(response.input, destination, limit)
                    if (contentLength != null && destination.length() != contentLength) {
                        throw IOException(tr("资源响应不完整", "Incomplete resource response"))
                    }
                    response.mimeType
                }
            }
            source.startsWith("codex-file:") -> throw IOException(tr("此 Codex 附件仅提供文件 ID，原生接口未提供可读取地址", "This Codex attachment only provides a file ID without a readable path"))
            source.startsWith("luma-error:") -> throw IOException(source.removePrefix("luma-error:"))
            else -> {
                val local = imported()
                if (local != null) local.inputStream().use { copy(it, destination, limit) }
                else {
                    val protectedPath = managedRootProtected?.invoke()
                    if (protectedPath != null) guest(protectedPath, destination, limit)
                    else guest(MediaSourcePolicy.guestPath(source, cwd ?: throw IOException(tr("资源缺少所属工作目录", "Resource is missing working directory"))), destination, limit)
                }
            }
        }
        return mime
    }
    fun copy(input: InputStream, file: File, limit: Long = MediaSourcePolicy.MAX_BYTES) {
        file.outputStream().use { output ->
            val buffer = ByteArray(65536); var bytes = 0L
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer); if (count < 0) break
                bytes += count; if (bytes > limit) throw IOException(limitMessage(limit))
                output.write(buffer, 0, count)
            }
        }
    }
    private fun limitMessage(limit: Long) = tr("附件超过 ${limit / (1024 * 1024)} MiB", "Attachment exceeds ${limit / (1024 * 1024)} MiB")
    internal class DataInput(private val source: String, private var index: Int, private val base64: Boolean) : InputStream() {
        private var encoded = byteArrayOf(); private var next = 0
        override fun read(): Int {
            if (next < encoded.size) return encoded[next++].toInt() and 255
            if (base64) {
                while (index < source.length && source[index].isWhitespace()) index++
                if (index == source.length) return -1
                val char = source[index++]
                if (char.code > 127) throw IOException(tr("内嵌资源编码损坏", "Corrupted inline resource encoding"))
                return char.code
            }
            if (index == source.length) return -1
            if (source[index] == '%') {
                if (index + 2 >= source.length) throw IOException(tr("内嵌资源编码损坏", "Corrupted inline resource encoding"))
                val value = source.substring(index + 1, index + 3).toIntOrNull(16) ?: throw IOException(tr("内嵌资源编码损坏", "Corrupted inline resource encoding"))
                index += 3; return value
            }
            val size = Character.charCount(source.codePointAt(index))
            encoded = source.substring(index, index + size).toByteArray(Charsets.UTF_8)
            index += size; next = 1
            return encoded[0].toInt() and 255
        }
    }
}
