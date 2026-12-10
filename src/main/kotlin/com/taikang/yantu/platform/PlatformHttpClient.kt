package com.taikang.yantu.platform

import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Trusted loopback/RFC1918 API URLs bypass workstation proxies. Public HTTPS keeps the JVM route. */
class PlatformHttpClient {
    private val ordinary = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val direct = HttpClient.newBuilder()
        .proxy(ProxySelector.of(null))
        .connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build()

    private val productionDirect by lazy {
        HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER)
            .apply { if (WindowsPlatformConfig.enabled()) sslContext(windowsSslContext()) }.build()
    }

    fun route(uri: URI): String = if (isProduction(uri) || isPrivateHost(uri.host))
        "内网直连（绕过系统代理）" else "JVM 默认路由"

    fun <T> send(request: HttpRequest, bodyHandler: HttpResponse.BodyHandler<T>): HttpResponse<T> {
        val client = when {
            isProduction(request.uri()) -> productionDirect
            isPrivateHost(request.uri().host) -> direct
            else -> ordinary
        }
        return client.send(request, bodyHandler)
    }

    private fun isProduction(uri: URI): Boolean = uri.scheme.equals("https", ignoreCase = true) &&
        uri.host.equals(URI.create(WindowsPlatformConfig.Environment.PRODUCTION.webBaseUrl).host, ignoreCase = true) &&
        uri.userInfo == null && (uri.port == -1 || uri.port == 443)

    private fun windowsSslContext(): SSLContext {
        val defaultTrust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        defaultTrust.init(null as KeyStore?)
        val certificates = defaultTrust.trustManagers.filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }.toMutableSet()

        // Windows-ROOT is available on Java 11. Some JBR versions also expose the machine store separately.
        val storeTypes = listOf("Windows-ROOT", "Windows-ROOT-LOCALMACHINE")
        for (type in storeTypes) {
            val roots = try { KeyStore.getInstance(type) } catch (_: java.security.KeyStoreException) { continue }
            roots.load(null, null)
            for (alias in roots.aliases()) (roots.getCertificate(alias) as? X509Certificate)?.let(certificates::add)
        }
        val merged = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        certificates.forEachIndexed { index, certificate -> merged.setCertificateEntry("root-$index", certificate) }
        defaultTrust.init(merged)
        return SSLContext.getInstance("TLS").apply { init(null, defaultTrust.trustManagers, null) }
    }

    companion object {
        fun isPrivateHost(host: String?): Boolean {
            if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
            val parts = host?.split('.')?.map { it.toIntOrNull() ?: return false } ?: return false
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            return parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
                (parts[0] == 192 && parts[1] == 168)
        }
    }
}
