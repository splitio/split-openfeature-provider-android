package io.split.openfeature.android.provider

import androidx.test.core.app.ApplicationProvider
import dev.openfeature.kotlin.sdk.EvaluationContext
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.Value
import dev.openfeature.kotlin.sdk.exceptions.OpenFeatureError.ProviderNotReadyError
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.split.android.client.SplitClient
import io.split.android.client.SplitFactory
import io.split.android.client.SplitResult
import io.split.android.client.api.Key
import io.split.android.client.events.SplitEvent
import io.split.openfeature.android.provider.EvaluationContextExt.withTrafficType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertFailsWith

/**
 * `bucketingKey` in the delegates: key binding on initialize / context change (client-side C7),
 * attribute removal and key checks on evaluation, tracking unchanged (C5).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class BucketingKeyDelegatesTest : BaseMockkTest() {

    private val testDispatcher = StandardTestDispatcher()
    private val warnings = mutableListOf<String>()
    private val secret = "secret-b1"

    private val factory = mockk<SplitFactory>()
    private val initialClient = mockk<SplitClient>(relaxed = true)
    private val sdkManager = mockk<SdkDelegate>()
    private val stateRef = AtomicReference(SplitProviderState())

    private fun ctx(targetingKey: String = "u1", vararg attributes: Pair<String, Value>): EvaluationContext =
        ImmutableContext(targetingKey = targetingKey, attributes = mapOf(*attributes))

    private fun bk(value: String) = "bucketingKey" to Value.String(value)

    private fun initializer() = DefaultInitializerDelegate(
        stateRef = stateRef,
        config = SplitProvider.Config(
            applicationContext = ApplicationProvider.getApplicationContext(),
            sdkKey = "test-api-key"
        ),
        sdkManager = sdkManager,
        warn = { warnings.add(it) },
    )

    /** Initializes with [initialContext]; returns the key passed to the SDK. */
    private suspend fun initialize(initializer: DefaultInitializerDelegate, initialContext: EvaluationContext): Key {
        val key = slot<Key>()
        coEvery { sdkManager.initialize(any(), any(), capture(key), any()) } returns (factory to initialClient)
        initializer.initialize(initialContext)
        return key.captured
    }

    // region initialize

    @Test
    fun `initial context with bucketingKey binds matching and bucketing key`() = runTest(testDispatcher) {
        val key = initialize(initializer(), ctx("u1", bk("b1")))

        assertEquals(Key("u1", "b1"), key)
        assertEquals("u1", stateRef.get().activeKey)
        assertEquals("b1", stateRef.get().activeBucketingKey)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `initial context without bucketingKey binds the plain targeting key`() = runTest(testDispatcher) {
        val key = initialize(initializer(), ctx("u1"))

        assertEquals(Key("u1"), key)
        assertNull(key.bucketingKey())
        assertNull(stateRef.get().activeBucketingKey)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `initial context with padded bucketingKey binds the trimmed value`() = runTest(testDispatcher) {
        assertEquals(Key("u1", "b1"), initialize(initializer(), ctx("u1", bk(" b1 "))))
    }

    @Test
    fun `initial context with invalid bucketingKey binds the targeting key and warns once`() =
        runTest(testDispatcher) {
            val key = initialize(initializer(), ctx("u1", "bucketingKey" to Value.Structure(mapOf("k" to Value.String(secret)))))

            assertEquals(Key("u1"), key)
            assertEquals(1, warnings.size)
            assertTrue(warnings[0].contains("bucketingKey") && warnings[0].contains("not a string"))
            assertFalse(warnings[0].contains(secret))
        }

    @Test
    fun `initial context with over-length bucketingKey passes it to the SDK`() = runTest(testDispatcher) {
        val long = "b".repeat(251)

        assertEquals(Key("u1", long), initialize(initializer(), ctx("u1", bk(long))))
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `initial context with empty targeting key ignores bucketingKey with a warning`() = runTest(testDispatcher) {
        val key = initialize(initializer(), ctx("", bk(secret)))

        assertNull(key.bucketingKey())
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].contains("no targetingKey"))
        assertFalse(warnings[0].contains(secret))
    }

    // endregion

    // region onContextSet (C7)

    @Test
    fun `bucketingKey-only change creates a new client for the new key`() = runTest(testDispatcher) {
        val initializer = initializer()
        val oldCtx = ctx("u1", bk("b1"))
        initialize(initializer, oldCtx)
        val newClient = mockk<SplitClient>()
        coEvery { sdkManager.getReadyClient(factory, Key("u1", "b2"), any()) } returns newClient

        initializer.onContextSet(oldCtx, ctx("u1", bk("b2")))

        coVerify(exactly = 1) { sdkManager.getReadyClient(factory, Key("u1", "b2"), any()) }
        assertSame(newClient, stateRef.get().splitClient)
        assertEquals("u1", stateRef.get().activeKey)
        assertEquals("b2", stateRef.get().activeBucketingKey)
    }

    @Test
    fun `adding a bucketingKey creates a new client`() = runTest(testDispatcher) {
        val initializer = initializer()
        val oldCtx = ctx("u1")
        initialize(initializer, oldCtx)
        coEvery { sdkManager.getReadyClient(factory, Key("u1", "b1"), any()) } returns mockk()

        initializer.onContextSet(oldCtx, ctx("u1", bk("b1")))

        coVerify(exactly = 1) { sdkManager.getReadyClient(factory, Key("u1", "b1"), any()) }
    }

    @Test
    fun `attributes-only change keeps the client`() = runTest(testDispatcher) {
        val initializer = initializer()
        val oldCtx = ctx("u1", bk("b1"))
        initialize(initializer, oldCtx)
        val newCtx = ctx("u1", bk("b1"), "plan" to Value.String("pro"))

        initializer.onContextSet(oldCtx, newCtx)
        // Same effective key after trimming.
        initializer.onContextSet(newCtx, ctx("u1", bk(" b1 ")))

        coVerify(exactly = 0) { sdkManager.getReadyClient(any(), any(), any()) }
        assertSame(initialClient, stateRef.get().splitClient)
        assertEquals("b1", stateRef.get().activeBucketingKey)
    }

    @Test
    fun `removing the bucketingKey switches to the targeting-key client`() = runTest(testDispatcher) {
        val initializer = initializer()
        val oldCtx = ctx("u1", bk("b1"))
        initialize(initializer, oldCtx)
        val plainClient = mockk<SplitClient>()
        coEvery { sdkManager.getReadyClient(factory, Key("u1"), any()) } returns plainClient

        initializer.onContextSet(oldCtx, ctx("u1"))

        coVerify(exactly = 1) { sdkManager.getReadyClient(factory, Key("u1"), any()) }
        assertSame(plainClient, stateRef.get().splitClient)
        assertNull(stateRef.get().activeBucketingKey)
    }

    @Test
    fun `invalid bucketingKey on change switches to the targeting-key client with a warning and no error`() =
        runTest(testDispatcher) {
            val initializer = initializer()
            val oldCtx = ctx("u1", bk("b1"))
            initialize(initializer, oldCtx)
            coEvery { sdkManager.getReadyClient(factory, Key("u1"), any()) } returns mockk()

            initializer.onContextSet(oldCtx, ctx("u1", bk("   ")))

            coVerify(exactly = 1) { sdkManager.getReadyClient(factory, Key("u1"), any()) }
            assertEquals(1, warnings.size)
            assertTrue(warnings[0].contains("bucketingKey") && warnings[0].contains("blank"))
        }

    @Test
    fun `targeting key change with bucketingKey binds both`() = runTest(testDispatcher) {
        val initializer = initializer()
        val oldCtx = ctx("u1", bk("b1"))
        initialize(initializer, oldCtx)
        coEvery { sdkManager.getReadyClient(factory, Key("u2", "b1"), any()) } returns mockk()

        initializer.onContextSet(oldCtx, ctx("u2", bk("b1")))

        coVerify(exactly = 1) { sdkManager.getReadyClient(factory, Key("u2", "b1"), any()) }
        assertEquals("u2", stateRef.get().activeKey)
    }

    @Test
    fun `missing or empty targeting key keeps the current client and warns about bucketingKey`() =
        runTest(testDispatcher) {
            val initializer = initializer()
            val oldCtx = ctx("u1", bk("b1"))
            initialize(initializer, oldCtx)

            initializer.onContextSet(oldCtx, ImmutableContext(attributes = mapOf(bk(secret))))
            initializer.onContextSet(oldCtx, ctx("", bk("b2")))

            coVerify(exactly = 0) { sdkManager.getReadyClient(any(), any(), any()) }
            assertSame(initialClient, stateRef.get().splitClient)
            assertEquals("u1", stateRef.get().activeKey)
            assertEquals("b1", stateRef.get().activeBucketingKey)
            assertEquals(2, warnings.size)
            assertTrue(warnings.all { it.contains("bucketingKey") && it.contains("no targetingKey") })
            assertFalse(warnings.any { it.contains(secret) })
        }

    @Test
    fun `over-length bucketingKey on change is passed to the SDK without a warning`() = runTest(testDispatcher) {
        val initializer = initializer()
        val oldCtx = ctx("u1")
        initialize(initializer, oldCtx)
        val long = "b".repeat(251)
        coEvery { sdkManager.getReadyClient(factory, Key("u1", long), any()) } returns mockk()

        initializer.onContextSet(oldCtx, ctx("u1", bk(long)))

        coVerify(exactly = 1) { sdkManager.getReadyClient(factory, Key("u1", long), any()) }
        assertTrue(warnings.isEmpty())
    }

    // endregion

    // region evaluation

    private fun evaluator(client: SplitClient, activeKey: String = "u1", activeBucketingKey: String? = null) =
        DefaultEvaluator(
            AtomicReference(
                SplitProviderState(
                    initialized = true,
                    splitClient = client,
                    activeKey = activeKey,
                    activeBucketingKey = activeBucketingKey
                )
            )
        )

    @Test
    fun `evaluation never forwards bucketingKey as an attribute`() {
        listOf<Value>(Value.String("b1"), Value.String("   "), Value.Integer(1), Value.Null).forEach { value ->
            val client = mockk<SplitClient>()
            val attributes = slot<Map<String, Any?>>()
            every { client.getTreatmentWithConfig("flag", capture(attributes)) } returns SplitResult("on", null)
            val context = ctx(
                "u1",
                "bucketingKey" to value,
                "BucketingKey" to Value.String("x"),
                "bucketing_key" to Value.String("y"),
                "plan" to Value.String("pro"),
            )

            evaluator(client, activeBucketingKey = BucketingKey.of(context))
                .getBooleanEvaluation("flag", false, context)

            assertFalse(attributes.captured.containsKey("bucketingKey"))
            assertEquals("x", attributes.captured["BucketingKey"])
            assertEquals("y", attributes.captured["bucketing_key"])
            assertEquals("pro", attributes.captured["plan"])
        }
    }

    @Test
    fun `evaluation with the bound bucketingKey uses the bound client`() {
        val client = mockk<SplitClient>()
        every { client.getTreatmentWithConfig("flag", any()) } returns SplitResult("on", null)

        val result = evaluator(client, activeBucketingKey = "b1")
            .getBooleanEvaluation("flag", false, ctx("u1", bk(" b1 ")))

        assertTrue(result.value)
    }

    @Test
    fun `evaluation with a different bucketingKey than the bound one is not ready`() {
        val client = mockk<SplitClient>(relaxed = true)

        val error = assertFailsWith<ProviderNotReadyError> {
            evaluator(client, activeBucketingKey = "b1").getBooleanEvaluation("flag", false, ctx("u1", bk(secret)))
        }
        assertTrue(error.message!!.contains("Call setContext first to switch."))
        assertFalse(error.message!!.contains(secret))
        assertFailsWith<ProviderNotReadyError> {
            evaluator(client, activeBucketingKey = "b1").getBooleanEvaluation("flag", false, ctx("u1"))
        }
        assertFailsWith<ProviderNotReadyError> {
            evaluator(client, activeBucketingKey = null).getBooleanEvaluation("flag", false, ctx("u1", bk("b1")))
        }
        verify(exactly = 0) { client.getTreatmentWithConfig(any(), any()) }
    }

    // endregion

    // region tracking (C5) and SDK delegate

    @Test
    fun `track with bucketingKey sends only the traffic type, event and properties`() {
        val client = mockk<SplitClient>(relaxed = true)
        val context = ctx("u1", bk("b1")).withTrafficType("user")
        val state = AtomicReference(
            SplitProviderState(
                initialized = true,
                defaultContext = context,
                splitClient = client,
                activeKey = "u1",
                activeBucketingKey = "b1"
            )
        )

        DefaultTrackingDelegate(state).track("evt", context, null)

        verify(exactly = 1) { client.track("user", "evt", null as Map<String, Any?>?) }
    }

    @Test
    fun `getReadyClient asks the factory for the full key`() = runTest(testDispatcher) {
        val client = TestHelperClient()
        every { factory.client(Key("u1", "b1")) } returns client
        val delegate = SplitSdkDelegate(testDispatcher, SplitEventsRegistry())

        val deferred = async { delegate.getReadyClient(factory, Key("u1", "b1"), timeoutMs = 5_000) }
        runCurrent()
        client.fire(SplitEvent.SDK_READY)

        assertSame(client, deferred.await())
        verify(exactly = 1) { factory.client(Key("u1", "b1")) }
    }

    // endregion
}
