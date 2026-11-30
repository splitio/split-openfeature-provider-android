package io.split.openfeature.android.provider

import dev.openfeature.kotlin.sdk.EvaluationContext
import io.split.android.client.SplitClient
import io.split.android.client.SplitFactory

/**
 * Internal state holder for SplitProvider.
 */
internal data class SplitProviderState(
    val initialized: Boolean = false,
    val defaultContext: EvaluationContext? = null,
    val splitFactory: SplitFactory? = null,
    val splitClient: SplitClient? = null,
    /** Targeting (matching) key of the bound [splitClient]. */
    val activeKey: String? = null,
    /** Bucketing key of the bound [splitClient], or null when it was created with the targeting key only. */
    val activeBucketingKey: String? = null,
)
