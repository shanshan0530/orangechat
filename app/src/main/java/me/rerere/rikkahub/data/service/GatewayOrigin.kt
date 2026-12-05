package me.rerere.rikkahub.data.service

import java.net.URI

internal fun sameGatewayOrigin(providerUrl: String, gatewayOrigin: String): Boolean {
    val provider = URI(providerUrl)
    val gateway = URI(gatewayOrigin)
    fun httpsPort(uri: URI) = if (uri.port == -1) 443 else uri.port
    return provider.scheme.equals("https", ignoreCase = true) &&
        gateway.scheme.equals("https", ignoreCase = true) &&
        gateway.host != null && gateway.host.equals(provider.host, ignoreCase = true) &&
        httpsPort(provider) == httpsPort(gateway)
}
