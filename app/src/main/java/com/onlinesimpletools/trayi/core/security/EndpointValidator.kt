package com.onlinesimpletools.trayi.core.security

import com.onlinesimpletools.trayi.ai.contracts.ProviderType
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
    const val MAX_REQUEST_BODY_BYTES = 512 * 1024 // 512 KB (text-only requests)
    const val MAX_MULTIMODAL_REQUEST_BODY_BYTES = 18 * 1024 * 1024 // 18 MB (multimodal binary/base64 requests)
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

    internal enum class HostClassification {
        LOOPBACK,
        PRIVATE_LAN,
        LINK_LOCAL,
        CLOUD_METADATA,
        MDNS_LOCAL,
        UNSPECIFIED,
        PUBLIC_IP,
        PUBLIC_HOSTNAME,
        INVALID,
    }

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
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Endpoint URL cannot contain spaces or control characters.",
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
        val rawHost = uri.host?.lowercase()

        if (scheme == null || (scheme != "https" && scheme != "http")) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Only HTTPS (or local-network HTTP for Ollama) URLs are supported.",
            )
        }

        if (rawHost.isNullOrBlank()) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Endpoint URL must include a valid host name or IP address.",
            )
        }

        if (!uri.userInfo.isNullOrEmpty() || uri.rawUserInfo != null) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Embedded credentials in URLs (user:pass@host) are blocked for security. Store keys in the credential vault instead.",
            )
        }

        if (uri.port != -1 && uri.port !in 1..65535) {
            return EndpointValidationResult(
                isValid = false,
                errorMessage = "Endpoint URL port must be between 1 and 65535.",
            )
        }

        val classification = classifyHost(rawHost)
        when (classification) {
            HostClassification.INVALID -> {
                return EndpointValidationResult(
                    isValid = false,
                    errorMessage = "Endpoint host '$rawHost' is malformed or uses an unsupported numeric IP format.",
                )
            }
            HostClassification.UNSPECIFIED -> {
                return EndpointValidationResult(
                    isValid = false,
                    errorMessage = "Unspecified address ($rawHost) is a bind address, not a valid target server URL.",
                )
            }
            HostClassification.CLOUD_METADATA -> {
                return EndpointValidationResult(
                    isValid = false,
                    errorMessage = "Link-local metadata address (169.254.169.254) is blocked for security.",
                )
            }
            else -> Unit
        }

        val isPrivateOrLocal = classification in setOf(
            HostClassification.LOOPBACK,
            HostClassification.PRIVATE_LAN,
            HostClassification.LINK_LOCAL,
            HostClassification.MDNS_LOCAL,
        )

        // Deliberate, restricted local-network exception ONLY for Ollama server profiles
        if (providerType == ProviderType.OLLAMA) {
            if (scheme == "http") {
                val warning = when (classification) {
                    HostClassification.LOOPBACK ->
                        "Loopback HTTP ($rawHost) targets this Android device or emulator itself—not your computer unless forwarded via adb reverse. Prefer HTTPS if exposed beyond loopback."
                    HostClassification.PRIVATE_LAN, HostClassification.LINK_LOCAL ->
                        "Unencrypted HTTP on a local network can be observed by other devices on the same LAN, and an unauthenticated Ollama server on LAN may be accessible to other devices. Never expose unauthenticated Ollama to the public internet."
                    HostClassification.MDNS_LOCAL ->
                        "Unencrypted HTTP to a .local hostname can be observed on the local network and relies on local mDNS/DNS resolution. Prefer HTTPS or an encrypted tunnel on untrusted Wi-Fi, and never expose unauthenticated Ollama to the public internet."
                    else ->
                        return EndpointValidationResult(
                            isValid = false,
                            errorMessage = "Public hostnames and public IP addresses must use HTTPS for Ollama. HTTP is permitted only for explicit loopback, private LAN, link-local, or .local hosts.",
                        )
                }
                return EndpointValidationResult(
                    isValid = true,
                    normalizedUrl = trimmed.trimEnd('/'),
                    securityWarning = warning,
                )
            }

            // HTTPS Ollama endpoint (private or public authenticated reverse proxy)
            return EndpointValidationResult(
                isValid = true,
                normalizedUrl = trimmed.trimEnd('/'),
                securityWarning = null,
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
     * Validates an HTTP redirect target so credentials and private-network access
     * are never forwarded across hosts, across ports, over downgraded HTTP, or onto
     * disallowed addresses.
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

        val originHost = normalizeHostForComparison(originUri.host)
        val targetHost = normalizeHostForComparison(resolvedUri.host)
        val originPort = effectivePort(originUri)
        val targetPort = effectivePort(resolvedUri)

        if (originHost == null || targetHost == null || originHost != targetHost || originPort != targetPort) {
            return RedirectValidationResult(
                allowed = false,
                rejectionReason = "Blocked cross-host redirect to protect credentials and prevent unintended host pivoting.",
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

    private fun normalizeHostForComparison(rawHost: String?): String? {
        if (rawHost.isNullOrBlank()) return null
        val trimmed = rawHost.trim().lowercase().removeSuffix(".")
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val inner = trimmed.substring(1, trimmed.length - 1)
            val ipv6Bytes = parseIpv6Bytes(inner) ?: return null
            return ipv6Bytes.joinToString(":") { "%02x".format(it) }
        }
        return trimmed
    }

    internal fun isLoopbackOrPrivateHost(rawHost: String): Boolean {
        return classifyHost(rawHost) in setOf(
            HostClassification.LOOPBACK,
            HostClassification.PRIVATE_LAN,
            HostClassification.LINK_LOCAL,
            HostClassification.CLOUD_METADATA,
            HostClassification.MDNS_LOCAL,
            HostClassification.UNSPECIFIED,
        )
    }

    /**
     * Classifies literal IPv4, literal IPv6 (including IPv4-mapped IPv6), loopback hostnames,
     * mDNS `.local` hostnames, and public DNS hostnames purely syntactically (zero DNS I/O).
     * Rejects octal/hex/integer/shorthand IPv4 obfuscation and malformed bracketed hosts.
     */
    internal fun classifyHost(rawHost: String): HostClassification {
        val trimmed = rawHost.trim().lowercase()
        if (trimmed.isEmpty()) return HostClassification.INVALID

        // 1. Bracketed IPv6 literal (standard URI syntax, e.g., [::1], [fd00::1], [fe80::1%25wlan0])
        if (trimmed.startsWith("[") || trimmed.endsWith("]")) {
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
                return HostClassification.INVALID
            }
            val inner = trimmed.substring(1, trimmed.length - 1)
            val bytes = parseIpv6Bytes(inner) ?: return HostClassification.INVALID
            return classifyIpv6Bytes(bytes)
        }

        // 2. Bare IPv6 literal passed directly to classifyHost/isLoopbackOrPrivateHost
        if (trimmed.contains(':')) {
            val bytes = parseIpv6Bytes(trimmed) ?: return HostClassification.INVALID
            return classifyIpv6Bytes(bytes)
        }

        val hostNoTrailingDot = trimmed.removeSuffix(".")
        if (hostNoTrailingDot.isEmpty()) return HostClassification.INVALID

        // 3. Strict dotted-quad IPv4 literal (rejects octal/hex/leading-zero/shorthand numeric hosts)
        val ipv4Bytes = parseStrictIpv4Bytes(hostNoTrailingDot)
        if (ipv4Bytes != null) {
            return classifyIpv4Bytes(ipv4Bytes)
        }
        if (looksLikeObfuscatedNumericIp(hostNoTrailingDot)) {
            return HostClassification.INVALID
        }

        // 4. Validate standard DNS hostname labels (RFC 1123)
        if (!isValidHostname(hostNoTrailingDot)) {
            return HostClassification.INVALID
        }

        return when {
            hostNoTrailingDot == "localhost" || hostNoTrailingDot.endsWith(".localhost") ->
                HostClassification.LOOPBACK
            hostNoTrailingDot.endsWith(".local") && hostNoTrailingDot.length > ".local".length ->
                HostClassification.MDNS_LOCAL
            else ->
                HostClassification.PUBLIC_HOSTNAME
        }
    }

    private fun parseStrictIpv4Bytes(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            // Reject octal-like leading zeros (e.g. "0177" or "010")
            if (part.length > 1 && part.startsWith('0')) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return octets
    }

    private fun looksLikeObfuscatedNumericIp(host: String): Boolean {
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4) return false
        // All labels numeric / hex (e.g., 2130706433, 0x7f000001, 0177.0.0.1, 127.1, 192.168.1)
        val isAllNumericOrHex = parts.all { label ->
            label.isNotEmpty() && (
                label.all { it in '0'..'9' } ||
                    (label.startsWith("0x") && label.length > 2 && label.drop(2).all { it in '0'..'9' || it in 'a'..'f' })
                )
        }
        if (isAllNumericOrHex) return true
        // Last label purely numeric in a dotted name is invalid in RFC 1123 TLDs and often an IP typo/obfuscation
        val last = parts.last()
        return last.isNotEmpty() && last.all { it in '0'..'9' }
    }

    private fun isValidHostname(host: String): Boolean {
        if (host.length > 253) return false
        val labels = host.split('.')
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.startsWith('-') || label.endsWith('-')) return false
            if (!label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) return false
        }
        return true
    }

    private fun classifyIpv4Bytes(octets: IntArray): HostClassification {
        val a = octets[0]
        val b = octets[1]
        val c = octets[2]
        val d = octets[3]
        return when {
            a == 0 -> HostClassification.UNSPECIFIED // 0.0.0.0/8
            a == 127 -> HostClassification.LOOPBACK // 127.0.0.0/8
            a == 169 && b == 254 && c == 169 && d == 254 -> HostClassification.CLOUD_METADATA
            a == 169 && b == 254 -> HostClassification.LINK_LOCAL // 169.254.0.0/16
            a == 10 -> HostClassification.PRIVATE_LAN // 10.0.0.0/8 (includes emulator 10.0.2.2)
            a == 172 && b in 16..31 -> HostClassification.PRIVATE_LAN // 172.16.0.0/12
            a == 192 && b == 168 -> HostClassification.PRIVATE_LAN // 192.168.0.0/16
            a == 100 && b in 64..127 -> HostClassification.PRIVATE_LAN // 100.64.0.0/10 CGNAT / Tailscale
            else -> HostClassification.PUBLIC_IP
        }
    }

    /**
     * Parses a literal IPv6 address (with optional `%zone` / `%25zone` suffix and optional
     * embedded IPv4 tail such as `::ffff:192.168.1.10`) into 16 unsigned bytes.
     */
    private fun parseIpv6Bytes(raw: String): ByteArray? {
        if (raw.isEmpty()) return null
        val zoneIndex = raw.indexOf('%')
        val addrPart = if (zoneIndex >= 0) {
            val zone = raw.substring(zoneIndex + 1)
            if (zone.isEmpty()) return null
            raw.substring(0, zoneIndex)
        } else {
            raw
        }

        if (addrPart.isEmpty() || addrPart.contains(":::")) return null
        val doubleColonParts = addrPart.split("::")
        if (doubleColonParts.size > 2) return null

        val headGroups = mutableListOf<Int>()
        val tailGroups = mutableListOf<Int>()

        fun parseSegmentList(segment: String, target: MutableList<Int>, allowIpv4Tail: Boolean): Boolean {
            if (segment.isEmpty()) return true
            val parts = segment.split(':')
            for (i in parts.indices) {
                val p = parts[i]
                if (p.isEmpty()) return false
                if (allowIpv4Tail && i == parts.lastIndex && p.contains('.')) {
                    val v4 = parseStrictIpv4Bytes(p) ?: return false
                    target.add((v4[0] shl 8) or v4[1])
                    target.add((v4[2] shl 8) or v4[3])
                } else {
                    if (p.length > 4 || !p.all { it in '0'..'9' || it in 'a'..'f' }) return false
                    val value = p.toIntOrNull(16) ?: return false
                    if (value !in 0..0xFFFF) return false
                    target.add(value)
                }
            }
            return true
        }

        if (doubleColonParts.size == 1) {
            if (!parseSegmentList(doubleColonParts[0], headGroups, allowIpv4Tail = true)) return null
            if (headGroups.size != 8) return null
        } else {
            if (!parseSegmentList(doubleColonParts[0], headGroups, allowIpv4Tail = false)) return null
            if (!parseSegmentList(doubleColonParts[1], tailGroups, allowIpv4Tail = true)) return null
            if (headGroups.size + tailGroups.size >= 8) return null
        }

        val fullGroups = IntArray(8)
        for (i in headGroups.indices) {
            fullGroups[i] = headGroups[i]
        }
        val tailStart = 8 - tailGroups.size
        for (i in tailGroups.indices) {
            fullGroups[tailStart + i] = tailGroups[i]
        }

        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = ((fullGroups[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (fullGroups[i] and 0xFF).toByte()
        }
        return out
    }

    private fun classifyIpv6Bytes(bytes: ByteArray): HostClassification {
        // Check :: (unspecified)
        if (bytes.all { it == 0.toByte() }) {
            return HostClassification.UNSPECIFIED
        }
        // Check ::1 (loopback)
        if ((0 until 15).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()) {
            return HostClassification.LOOPBACK
        }
        // Check IPv4-mapped IPv6 ::ffff:a.b.c.d
        val isIpv4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() &&
            bytes[11] == 0xFF.toByte()
        if (isIpv4Mapped) {
            val v4 = intArrayOf(
                bytes[12].toInt() and 0xFF,
                bytes[13].toInt() and 0xFF,
                bytes[14].toInt() and 0xFF,
                bytes[15].toInt() and 0xFF,
            )
            return classifyIpv4Bytes(v4)
        }

        val firstByte = bytes[0].toInt() and 0xFF
        val secondByte = bytes[1].toInt() and 0xFF

        // Unique Local Address (ULA): fc00::/7 (first byte 0xFC or 0xFD)
        if ((firstByte and 0xFE) == 0xFC) {
            return HostClassification.PRIVATE_LAN
        }
        // Link-Local unicast: fe80::/10 (first byte 0xFE, top 2 bits of second byte 10 -> 0x80..0xBF)
        if (firstByte == 0xFE && (secondByte and 0xC0) == 0x80) {
            return HostClassification.LINK_LOCAL
        }

        return HostClassification.PUBLIC_IP
    }
}
