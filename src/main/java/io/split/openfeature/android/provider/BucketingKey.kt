package io.split.openfeature.android.provider

import dev.openfeature.kotlin.sdk.EvaluationContext
import dev.openfeature.kotlin.sdk.Value
import io.split.android.client.api.Key

/**
 * Reserved `bucketingKey` evaluation context attribute (exact, case-sensitive name).
 *
 * A non-blank string is trimmed and used as the Split bucketing key: `Key(targetingKey, bucketingKey)`.
 * Absent or null means no bucketing key. Blank or non-string values are ignored with a warning.
 * The length is left to the Split SDK. `bucketingKey` is never forwarded as an attribute.
 */
internal object BucketingKey {
    const val ATTRIBUTE = "bucketingKey"

    private const val LOG_PREFIX = "[Split OpenFeature provider]"

    /** Trimmed bucketing key, or the reason it cannot be used. The reason never contains the value. */
    data class Read(val value: String? = null, val issue: String? = null)

    fun read(context: EvaluationContext?): Read {
        val value = context?.getValue(ATTRIBUTE)
        if (value == null || value is Value.Null) return Read()
        if (value !is Value.String) return Read(issue = "it is not a string")
        val trimmed = value.string.trim()
        if (trimmed.isEmpty()) return Read(issue = "it is blank")
        return Read(value = trimmed)
    }

    /** Valid, trimmed bucketing key of [context], or null. */
    fun of(context: EvaluationContext?): String? = read(context).value

    /** Split key for [targetingKey]: with the context's bucketing key when it is valid, plain otherwise. */
    fun splitKey(targetingKey: String, context: EvaluationContext?): Key =
        Key(targetingKey, if (targetingKey.isBlank()) null else of(context))

    /**
     * Warning for a `bucketingKey` in [context] that will not be used, or null when there is nothing to report.
     * Names `bucketingKey` and the reason, never the value.
     */
    fun warning(context: EvaluationContext?): String? {
        val (value, issue) = read(context)
        val hasTargetingKey = !context?.getTargetingKey().isNullOrBlank()
        return when {
            issue != null && hasTargetingKey -> "$LOG_PREFIX bucketingKey ignored because $issue; using the targeting key only."
            issue != null -> "$LOG_PREFIX bucketingKey ignored because $issue."
            value != null && !hasTargetingKey -> "$LOG_PREFIX bucketingKey ignored because the context has no targetingKey."
            else -> null
        }
    }

    /** Attributes forwarded to Split: the context without the reserved `bucketingKey`, valid or not. */
    fun attributes(context: EvaluationContext?): Map<String, Any?> =
        context?.asObjectMap()?.minus(ATTRIBUTE) ?: emptyMap()
}
