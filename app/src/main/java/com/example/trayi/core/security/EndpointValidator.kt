package com.example.trayi.core.security

import com.example.trayi.ai.contracts.ProviderType
import java.net.URI

data class EndpointValidationResult(
    val isValid: Boolean,
    val normalizedUrl: String? = null,
    val errorMessage: String? = null,
    val securityWarning: String? = null,
)

data class HeaderValidationResult(
    val isValid: Boolean,
    val sanitizedHeaders: Map<String, String> = emptyMap(),
    val errorMessage: String? = null,
)

data class RedirectValidationResult(
    val allowed: Boolean,
    val resolvedUrl: String? = null,
    val rejectionReason: String? = null,
)

/**
 * Security validation utilities for BYOK provider endpoints, custom headers,
 * redirect boundaries, and secret-safe diagnostics.
 */
object EndpointValidator {

    const val MAX_CUSTOM_HEADERS = 10
    const val MAX_HEADER_NAME_LENGTH = 128
    const val MAX_HEADER_VALUE_LENGTH = 1024
    const val MAX_REQUEST_BODY_BYTES = 512 * 1024 // 512 KB
    const val MAX_RESPONSE_BODY_BYTES = 2 * 1024 * 1024 // 2 MB
    const val MAX_SSE_LINE_CHARS = 128 * 1024 // 128 KB

    // Protected transport and authentication headers that custom headers must never override
    private val forbiddenCustomHeaders = setOf(
        "authorization",
        "proxy-authorization",
        "x-api-key",
        "api-key",
        "x-goog-api-key",
        "anthropic-version",
        "anthropic-beta",
        "host",
        "cookie",
        "set-cookie",
        "content-length",
        "content-type",
        "transfer-encoding",
        "connection",
        "upgrade",
        "te",
        "trailer",
    )

    private val sensitiveHeaderNames = setOf(
        "authorization",
        "x-api-key",
        "api-key",
        "x-goog-api-key",
        "proxy-authorization",
        "cookie",
        "set-cookie",
    )

    private val secretTokenRegex = Regex(
        pattern = """(sk-or-v1-[A-Za-z0-9_\-]{12,}|sk-ant-[A-Za-z0-9_\-]{12,}|sk-[A-Za-z0-9_\-]{12,}|AIza[0-9A-Za-z\-_]{20,}|or-v1-[A-Za-z0-9]{16,}|Bearer\s+[A-Za-z0-9._\-]{8,}|([?&]key=)[A-Za-z0-9_\-]{8,})""",
        option = RegexOption.IGNORE_CASE,
    )

    fun validateEndpointUrl(rawUrl: String, providerType: ProviderType): EndpointValidationResult {
        val trimmed = rawUrl.trim()
        if (providerType == ProviderType.DEVELOPMENT_MOCK) {
            return EndpointValidationResult(
                isValid = true,
                normalizedUrl = ProviderType.DEVELOPMENT_MOCK.defaultBaseUrl,
            )
        }
        if (trimmed.isEmpty()) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Enter a valid base URL for ${providerType.displayName}.",
            )
        }

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "URL format is invalid. Example: https://api.example.com/v1",
            )
        }

        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()

        if (scheme == null || (scheme != "https" && scheme != "http")) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Only HTTPS (or HTTP for local Ollama) URLs are supported.",
            )
        }

        if (host.isNullOrBlank()) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Endpoint URL must include a valid host name.",
            )
        }

        if (!uri.userInfo.isNullOrEmpty()) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Embedded credentials in URLs (user:pass@host) are blocked for security. Store keys in the credential vault instead.",
            )
        }

        val isPrivateOrLocal = isLoopbackOrPrivateHost(host)

        // Deliberate, restricted local-network exception ONLY for Ollama server profiles
        if (providerType == ProviderType.OLLAMA) {
            val warning = when {
                scheme == "http" && isPrivateOrLocal ->
                    "Unencrypted HTTP on a local network can be observed by other devices on the same LAN. Prefer HTTPS or an encrypted tunnel for non-trusted networks."
                scheme == "http" && !isPrivateOrLocal ->
                    return EndpointValidationResult(
                        isValid = false,
                        errorMessage = "Remote Ollama servers must use HTTPS. Never expose an unencrypted Ollama server over the public internet.",
                    )
                else -> null
            }
            return EndpointValidationResult(
                isValid = true,
                normalizedUrl = trimmed.trimEnd('/'),
                securityWarning = warning,
            )
        }

        // All remote cloud & OpenAI-compatible endpoints require HTTPS and block internal/private hosts
        if (scheme != "https") {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Remote endpoints must use HTTPS to protect your API key and prompts in transit.",
            )
        }

        if (isPrivateOrLocal) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Private, loopback, or link-local addresses are blocked for remote endpoints to prevent unintended internal network requests. Use the Ollama profile for local-network servers.",
            )
        }

        return EndpointValidationResult(
            isValid = true,
            normalizedUrl = trimmed.trimEnd('/'),
        )
    }

    /**
     * Validates an HTTP redirect target so credentials are never forwarded across
     * hosts, across ports, over downgraded HTTP, or onto internal/private addresses.
     */
    fun validateRedirectTarget(
        originalUrl: String,
        locationHeader: String?,
        providerType: ProviderType,
    ): RedirectValidationResult {
        val rawLocation = locationHeader?.trim()
        if (rawLocation.isNullOrEmpty()) {
            return RedirectValidationResult(
                allowed = false,
                rejectionReason = "Server returned a redirect without a valid Location header.",
            )
        }

        val originUri = try {
            URI(originalUrl)
        } catch (_: Exception) {
            return RedirectValidationResult(
                allowed = false,
                rejectionReason = "Original endpoint URL could not be parsed for redirect validation.",
            )
        }

        val resolvedUri = try {
            originUri.resolve(rawLocation)
        } catch (_: Exception) {
            return RedirectValidationResult(
                allowed = false,
                rejectionReason = "Server returned a malformed redirect Location.",
            )
        }

        val resolvedUrl = resolvedUri.toString()
        val endpointCheck = validateEndpointUrl(resolvedUrl, providerType)
        if (!endpointCheck.isValid) {
            return RedirectValidationResult(
                allowed = false,
                rejectionReason = endpointCheck.errorMessage ?: "Redirect destination failed endpoint security validation.",
            )
        }

        val originScheme = originUri.scheme?.lowercase()
        val targetScheme = resolvedUri.scheme?.lowercase()
        if (originScheme == "https" && targetScheme != "https") {
            return RedirectValidationResult(
                allowed = false,
                rejectionReason = "Blocked insecure HTTPS-to-HTTP redirect to protect credentials.",
            )
        }

        val originHost = originUri.host?.lowercase()
        val targetHost = resolvedUri.host?.lowercase()
        val originPort = effectivePort(originUri)
        val targetPort = effectivePort(resolvedUri)

        if (originHost != targetHost || originPort != targetPort) {
            return RedirectValidationResult(
                allowed = false,
                rejectionReason = "Blocked cross-host redirect to protect your API key from leaking to another host.",
            )
        }

        return RedirectValidationResult(
            allowed = true,
            resolvedUrl = resolvedUrl,
        )
    }

    // Keywords indicating a header name may carry secrets/credentials that must never be stored in plaintext SQLite
    private val secretBearingHeaderKeywords = listOf(
        "auth",
        "key",
        "token",
        "secret",
        "pass",
        "pwd",
        "cred",
        "cookie",
        "session",
        "bearer",
        "signature",
    )

    fun validateCustomHeaders(headers: Map<String, String>): HeaderValidationResult {
        val cleaned = linkedMapOf<String, String>()
        for ((rawKey, rawValue) in headers) {
            val key = rawKey.trim()
            val value = rawValue.trim()
            if (key.isEmpty()) continue

            if (cleaned.size >= MAX_CUSTOM_HEADERS) {
                return HeaderValidationResult(
                    isValid = false,
                    errorMessage = "At most $MAX_CUSTOM_HEADERS custom headers are allowed.",
                )
            }
            if (key.length > MAX_HEADER_NAME_LENGTH || value.length > MAX_HEADER_VALUE_LENGTH) {
                return HeaderValidationResult(
                    isValid = false,
                    errorMessage = "Header '$key' exceeds maximum allowed length.",
                )
            }
            if (key.contains('\r') || key.contains('\n') || value.contains('\r') || value.contains('\n')) {
                return HeaderValidationResult(
                    isValid = false,
                    errorMessage = "Custom headers cannot contain newline characters.",
                )
            }
            if (!key.matches(Regex("^[A-Za-z0-9\\-]+$"))) {
                return HeaderValidationResult(
                    isValid = false,
                    errorMessage = "Header name '$key' contains invalid characters.",
                )
            }
            val lowerKey = key.lowercase()
            if (lowerKey in forbiddenCustomHeaders) {
                return HeaderValidationResult(
                    isValid = false,
                    errorMessage = "Header '$key' is a protected authentication or transport header and cannot be overridden.",
                )
            }
            if (secretBearingHeaderKeywords.any { lowerKey.contains(it) }) {
                return HeaderValidationResult(
                    isValid = false,
                    errorMessage = "Header '$key' appears to carry credentials or secrets. Secret-bearing custom headers are blocked from plaintext storage; store API keys in the encrypted vault instead.",
                )
            }
            if (secretTokenRegex.containsMatchIn(value)) {
                return HeaderValidationResult(
                    isValid = false,
                    errorMessage = "Header '$key' value looks like an API key or bearer token and cannot be stored in plaintext custom headers.",
                )
            }
            cleaned[key] = value
        }
        return HeaderValidationResult(isValid = true, sanitizedHeaders = cleaned)
    }

    fun parseCustomHeadersText(rawText: String): Result<Map<String, String>> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return Result.success(emptyMap())
        val parsed = linkedMapOf<String, String>()
        for (line in trimmed.lines()) {
            val cleanLine = line.trim()
            if (cleanLine.isEmpty()) continue
            val colonIndex = cleanLine.indexOf(':')
            if (colonIndex <= 0) {
                return Result.failure(
                    IllegalArgumentException("Custom headers must use 'Header-Name: value' format, one per line."),
                )
            }
            val key = cleanLine.substring(0, colonIndex).trim()
            val value = cleanLine.substring(colonIndex + 1).trim()
            parsed[key] = value
        }
        val check = validateCustomHeaders(parsed)
        return if (check.isValid) {
            Result.success(check.sanitizedHeaders)
        } else {
            Result.failure(IllegalArgumentException(check.errorMessage ?: "Invalid custom headers."))
        }
    }

    fun redactHeaders(headers: Map<String, String>): Map<String, String> {
        return headers.mapValues { (key, value) ->
            if (key.lowercase() in sensitiveHeaderNames) "[REDACTED]" else redactSecretsInText(value)
        }
    }

    fun redactSecretsInText(input: String): String {
        return secretTokenRegex.replace(input) { "[REDACTED_CREDENTIAL]" }
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port > 0) return uri.port
        return when (uri.scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }

    internal fun isLoopbackOrPrivateHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host == "::1" ||
            host == "0:0:0:0:0:0:0:1" ||
            host == "0.0.0.0" ||
            host.startsWith("fc") ||
            host.startsWith("fd") ||
            host.startsWith("fe80:")
        ) {
            return true
        }

        val ipv4Parts = host.split(".")
        if (ipv4Parts.size == 4 && ipv4Parts.all { it.toIntOrNull() in 0..255 }) {
            val a = ipv4Parts[0].toInt()
            val b = ipv4Parts[1].toInt()
            return when {
                a == 10 -> true // 10.0.0.0/8
                a == 127 -> true // 127.0.0.0/8 loopback
                a == 0 -> true // 0.0.0.0/8
                a == 169 && b == 254 -> true // 169.254.0.0/16 link-local / cloud metadata
                a == 172 && b in 16..31 -> true // 172.16.0.0/12
                a == 192 && b == 168 -> true // 192.168.0.0/16
                a == 100 && b in 64..127 -> true // 100.64.0.0/10 CGNAT
                else -> false
            }
        }
        return false
    }
}
