package io.github.morphstage.app.runtime

import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/** Redacts credentials before logs are persisted or diagnostics are exported. */
class LogSanitizer {

    /** Copy-on-write so concurrent kernel/agent threads can sanitize without a global lock. */
    private val runtimeSecrets = CopyOnWriteArraySet<String>()

    fun registerSecret(secret: String?) {
        if (secret.isNullOrEmpty() || secret.length < 8) return
        if (!runtimeSecrets.contains(secret) && runtimeSecrets.size >= MAX_REGISTERED_SECRETS) {
            // Bound memory for long-lived kernels: CopyOnWriteArraySet's iterator.remove()
            // throws UnsupportedOperationException, so evict via set.remove().
            runtimeSecrets.firstOrNull()?.let { runtimeSecrets.remove(it) }
        }
        runtimeSecrets.add(secret)
    }

    fun sanitize(input: String): String {
        var out = input
        for (secret in runtimeSecrets) {
            if (out.contains(secret)) out = out.replace(secret, REDACTED)
        }
        for ((pattern, replacement) in PATTERNS) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    fun sanitize(value: Any?): Any? = when (value) {
        null -> null
        is String -> sanitize(value)
        is Number, is Boolean -> value
        is Map<*, *> -> value.entries.associate { (k, v) ->
            val key = k?.toString() ?: ""
            if (isSensitiveKey(key)) key to REDACTED else key to sanitize(v)
        }
        is Iterable<*> -> value.map { sanitize(it) }
        else -> sanitize(value.toString())
    }

    fun sanitizeMap(map: Map<String, Any?>): Map<String, Any?> =
        map.entries.associate { (k, v) ->
            if (isSensitiveKey(k)) k to REDACTED else k to sanitize(v)
        }

    private fun isSensitiveKey(key: String): Boolean {
        val normalized = key.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
        return normalized in SENSITIVE_KEYS || SENSITIVE_SUFFIXES.any(normalized::endsWith)
    }

    companion object {
        const val REDACTED = "[REDACTED]"

        private const val MAX_REGISTERED_SECRETS = 256
        private val SENSITIVE_KEYS = setOf(
            "authorization", "proxyauthorization", "sessionid", "otp",
            "verificationcode", "captcha",
        )
        private val SENSITIVE_SUFFIXES = listOf(
            "token", "apikey", "secret", "password", "passwd", "pwd",
            "cookie", "credential", "privatekey",
        )
        private const val SENSITIVE_ASSIGNMENT_KEY =
            "(?:proxy-authorization|authorization|set-cookie|cookie|x-api-key|api[_-]?key|auth[_-]?token|access[_-]?token|refresh[_-]?token|client[_-]?secret|token|secret|password|passwd|pwd|private[_-]?key|otp|verification[_-]?code|验证码|密码)"

        private val PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("(?im)(^\\s*(?:cookie|set-cookie)\\s*:\\s*)[^\\r\\n]+") to "\$1$REDACTED",
            Regex("(?im)(^\\s*(?:authorization|proxy-authorization)\\s*:\\s*)[^\\r\\n]+") to "\$1$REDACTED",
            Regex("Bearer\\s+[A-Za-z0-9._~+/-]+=*", RegexOption.IGNORE_CASE) to "Bearer $REDACTED",
            Regex("\\bsk-[A-Za-z0-9_-]{12,}\\b") to REDACTED,
            Regex("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b") to REDACTED,
            Regex("\\bAIza[0-9A-Za-z_-]{20,}\\b") to REDACTED,
            Regex("\\bAKIA[0-9A-Z]{16}\\b") to REDACTED,
            Regex("(morphstage_stage_session=)[^;\\s]+", RegexOption.IGNORE_CASE) to "\$1$REDACTED",
            Regex("(?i)([\"']?$SENSITIVE_ASSIGNMENT_KEY[\"']?\\s*[:=]\\s*)\"(?:\\\\.|[^\"\\\\])*\"") to "\$1\"$REDACTED\"",
            Regex("(?i)([\"']?$SENSITIVE_ASSIGNMENT_KEY[\"']?\\s*[:=]\\s*)'(?:\\\\.|[^'\\\\])*'") to "\$1'$REDACTED'",
            Regex("(?i)([\"']?$SENSITIVE_ASSIGNMENT_KEY[\"']?\\s*[:=]\\s*)[^\\s\"',;}{&]+") to "\$1$REDACTED",
        )
    }
}
