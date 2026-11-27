package io.split.openfeature.android.provider

import android.content.Context
import dev.openfeature.kotlin.sdk.EvaluationContext
import dev.openfeature.kotlin.sdk.exceptions.OpenFeatureError
import io.split.android.client.SplitClient
import io.split.android.client.SplitFactory
import io.split.android.client.api.Key
import io.split.android.client.utils.logger.Logger
import io.split.openfeature.android.provider.EvaluationContextExt.getTrafficType
import io.split.openfeature.android.provider.EvaluationContextExt.withTrafficType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

interface InitializerDelegate {
    @Throws(OpenFeatureError::class, CancellationException::class)
    suspend fun initialize(initialContext: EvaluationContext?)

    @Throws(OpenFeatureError::class, CancellationException::class)
    suspend fun onContextSet(oldContext: EvaluationContext?, newContext: EvaluationContext)
    fun shutdown()
}

/**
 * Handles initialization, context changes and shutdown for SplitProvider.
 */
internal class DefaultInitializerDelegate(
    private val stateRef: AtomicReference<SplitProviderState>,
    private val config: SplitProvider.Config,
    private val sdkManager: SdkDelegate,
    /** Warning channel (Split SDK logger, follows the SDK log level). */
    private val warn: (String) -> Unit = { Logger.w(it) },
) : InitializerDelegate {
    private val initMutex = Mutex()

    @Throws(OpenFeatureError::class, CancellationException::class)
    override suspend fun initialize(initialContext: EvaluationContext?) {
        if (stateRef.get().initialized) {
            return
        }

        initMutex.withLock {
            val current = stateRef.get()
            if (current.initialized) {
                return
            }

            val baseContext = current.defaultContext ?: initialContext
            val ctxToStore = if (baseContext?.getTrafficType() == null) {
                baseContext?.withTrafficType(Constants.DEFAULT_TRAFFIC_TYPE)
            } else {
                baseContext
            }
            val targetingKey = requireTargetingKey(ctxToStore)
            warnIfBucketingKeyIgnored(ctxToStore)
            val key = BucketingKey.splitKey(targetingKey, ctxToStore)

            val (factory, client) = initializeSdkOrThrow(
                appContext = config.applicationContext,
                sdkKey = config.sdkKey,
                key = key
            )

            stateRef.set(
                SplitProviderState(
                    initialized = true,
                    defaultContext = ctxToStore,
                    splitFactory = factory,
                    splitClient = client,
                    activeKey = key.matchingKey(),
                    activeBucketingKey = key.bucketingKey()
                )
            )
        }
    }

    @Throws(OpenFeatureError::class, CancellationException::class)
    override suspend fun onContextSet(
        oldContext: EvaluationContext?,
        newContext: EvaluationContext
    ) {
        if (!stateRef.get().initialized) {
            return
        }

        initMutex.withLock {
            val current = stateRef.get()
            if (!current.initialized) {
                return
            }

            if (newContext == oldContext) {
                return
            }

            warnIfBucketingKeyIgnored(newContext)
            val newTargetingKey: String = newContext.getTargetingKey()
            // The Split key changes when the targeting key or the effective bucketing key changes.
            val newKey = BucketingKey.splitKey(newTargetingKey, newContext)
            val boundKey = current.activeKey?.let { Key(it, current.activeBucketingKey) }

            if (newTargetingKey.isBlank() || newKey == boundKey) {
                stateRef.set(current.copy(defaultContext = newContext))
                return
            }

            val currentFactory = current.splitFactory
                ?: throw OpenFeatureError.ProviderFatalError()

            // Create a new ready client for this key
            val newClient = getReadyClientOrThrow(
                factory = currentFactory,
                key = newKey
            )

            stateRef.set(
                current.copy(
                    splitClient = newClient,
                    defaultContext = newContext,
                    activeKey = newKey.matchingKey(),
                    activeBucketingKey = newKey.bucketingKey()
                )
            )
        }
    }

    override fun shutdown() {
        stateRef.get().splitFactory?.destroy()
    }

    private fun requireTargetingKey(ctx: EvaluationContext?): String {
        return ctx?.getTargetingKey() ?: throw OpenFeatureError.ProviderFatalError()
    }

    /** Once per context set (not per evaluation). */
    private fun warnIfBucketingKeyIgnored(ctx: EvaluationContext?) {
        BucketingKey.warning(ctx)?.let(warn)
    }

    private suspend fun initializeSdkOrThrow(
        appContext: Context,
        sdkKey: String,
        key: Key,
    ): Pair<SplitFactory, SplitClient> {
        return mapSdkInitializerExceptions {
            sdkManager.initialize(
                appContext = appContext,
                sdkKey = sdkKey,
                key = key,
                timeoutMs = config.timeoutMs
            )
        }
    }

    private suspend fun getReadyClientOrThrow(
        factory: SplitFactory,
        key: Key,
    ): SplitClient {
        return mapSdkInitializerExceptions {
            sdkManager.getReadyClient(
                factory = factory,
                key = key,
                timeoutMs = config.timeoutMs
            )
        }
    }

    private suspend fun <T> mapSdkInitializerExceptions(block: suspend () -> T): T {
        return try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IllegalStateException) {
            throw OpenFeatureError.ProviderNotReadyError()
        } catch (t: Throwable) {
            throw OpenFeatureError.ProviderFatalError()
        }
    }
}
