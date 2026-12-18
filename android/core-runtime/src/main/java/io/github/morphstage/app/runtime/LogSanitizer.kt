package io.github.morphstage.app.runtime

/** Redacts credentials before logs are persisted or diagnostics are exported. */
class LogSanitizer {

    private val runtimeSecrets = LinkedHashSet<String>()

    fun registerSecret(secret: String?) {
        if (!secret.isNullOrEmpty() && secret.length >= 8) runtimeSecrets.add(secret)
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
            if (SENSITIVE_KEY.containsMatchIn(key)) key to REDACTED else key to sanitize(v)
        }
        is Iterable<*> -> value.map { sanitize(it) }
        else -> sanitize(value.toString())
    }

    fun sanitizeMap(map: Map<String, Any?>): Map<String, Any?> =
        map.entries.associate { (k, v) ->
            if (SENSITIVE_KEY.containsMatchIn(k)) k to REDACTED else k to sanitize(v)
        }

    companion object {
        const val REDACTED = "[REDACTED]"

        private val SENSITIVE_KEY = Regex(
            "^(authorization|cookie|set-cookie|token|auth_?token|access_?token|refresh_?token|session_?id|api_?key|secret|password|passwd|pwd|otp|verification_?code|captcha|credential|private_?key)$",
            RegexOption.IGNORE_CASE,
        )

        private val PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("Bearer\\s+[A-Za-z0-9._~+/-]+=*", RegexOption.IGNORE_CASE) to "Bearer $REDACTED",
            Regex("\\bsk-[A-Za-z0-9_-]{12,}\\b") to REDACTED,
            Regex("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b") to REDACTED,
            Regex("\\bAIza[0-9A-Za-z_-]{20,}\\b") to REDACTED,
            Regex("\\bAKIA[0-9A-Z]{16}\\b") to REDACTED,
            Regex("(morphstage_stage_session=)[^;\\s]+", RegexOption.IGNORE_CASE) to "\$1$REDACTED",
            Regex("(?i)((?:password|passwd|pwd|api[_-]?key|auth[_-]?token|access[_-]?token|refresh[_-]?token|secret|otp|验证码|密码)\\s*[:=]\\s*[\"']?)[^\\s\"',;}{]+") to "\$1$REDACTED",
        )
    }
}
