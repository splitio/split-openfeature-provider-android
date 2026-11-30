package io.split.openfeature.android.provider.integration

import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.OpenFeatureAPI
import dev.openfeature.kotlin.sdk.Value
import dev.openfeature.kotlin.sdk.exceptions.ErrorCode
import io.split.android.client.ServiceEndpoints
import io.split.android.client.SplitClientConfig
import io.split.android.client.SplitFactory
import io.split.android.client.SplitFactoryBuilder
import io.split.android.client.api.Key
import io.split.android.client.impressions.Impression
import io.split.android.client.impressions.ImpressionListener
import io.split.android.client.utils.logger.LogPrinter
import io.split.android.client.utils.logger.Logger
import io.split.android.client.utils.logger.SplitLogLevel
import io.split.openfeature.android.provider.SplitProvider
import io.split.openfeature.android.provider.createTestSplitProvider
import io.split.openfeature.android.provider.verifyEventSent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * `bucketingKey` end to end through the OpenFeature API with the real Split Android SDK (mock backend).
 * Impressions are captured with an impression listener, warnings with the Split logger printer.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class BucketingKeyIntegrationTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var splitFactory: SplitFactory
    private val recordedRequests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private val impressions = Collections.synchronizedList(mutableListOf<Impression>())
    private val warnings = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
        mockWebServer = MockWebServer()
        mockWebServer.dispatcher = dispatcher()
        mockWebServer.start()
        Logger.instance().setLevel(SplitLogLevel.WARNING)
        Logger.instance().setPrinter(object : LogPrinter {
            override fun v(tag: String?, msg: String?, tr: Throwable?) = Unit
            override fun d(tag: String?, msg: String?, tr: Throwable?) = Unit
            override fun i(tag: String?, msg: String?, tr: Throwable?) = Unit
            override fun w(tag: String?, msg: String?, tr: Throwable?) {
                msg?.let { warnings.add(it) }
            }
            override fun e(tag: String?, msg: String?, tr: Throwable?) = Unit
            override fun wtf(tag: String?, msg: String?, tr: Throwable?) = Unit
        })
    }

    @After
    fun tearDown() {
        runBlocking { OpenFeatureAPI.shutdown() }
        if (::splitFactory.isInitialized) {
            splitFactory.destroy()
        }
        mockWebServer.shutdown()
    }

    @Test
    fun `initial context bucketingKey is used for bucketing and not forwarded as attribute`() = runBlocking {
        start(context("test-user", "bucketingKey" to Value.String("b1"), "plan" to Value.String("pro")))

        assertTrue(OpenFeatureAPI.getClient().getBooleanValue("boolean-flag", false))

        val impression = lastImpression("boolean-flag")
        assertEquals("test-user", impression.key())
        assertEquals("b1", impression.bucketingKey())
        assertFalse(impression.attributes().orEmpty().containsKey("bucketingKey"))
        assertEquals("pro", impression.attributes()?.get("plan"))
    }

    @Test
    fun `context without bucketingKey evaluates with the targeting key only`() = runBlocking {
        start(context("test-user", "BucketingKey" to Value.String("x"), "bucketing_key" to Value.String("y")))

        OpenFeatureAPI.getClient().getBooleanValue("boolean-flag", false)

        val impression = lastImpression("boolean-flag")
        assertNull(impression.bucketingKey())
        assertEquals("x", impression.attributes()?.get("BucketingKey"))
        assertEquals("y", impression.attributes()?.get("bucketing_key"))
    }

    @Test
    fun `padded bucketingKey is trimmed`() = runBlocking {
        start(context("test-user", "bucketingKey" to Value.String(" b1 ")))

        OpenFeatureAPI.getClient().getBooleanValue("boolean-flag", false)

        assertEquals("b1", lastImpression("boolean-flag").bucketingKey())
    }

    @Test
    fun `bucketingKey-only context change switches the bucketing key`() = runBlocking {
        start(context("test-user", "bucketingKey" to Value.String("b1")))

        OpenFeatureAPI.setEvaluationContextAndWait(context("test-user", "bucketingKey" to Value.String("b2")))
        OpenFeatureAPI.getClient().getBooleanValue("boolean-flag", false)
        assertEquals("b2", lastImpression("boolean-flag").bucketingKey())

        OpenFeatureAPI.setEvaluationContextAndWait(context("test-user"))
        OpenFeatureAPI.getClient().getBooleanValue("boolean-flag", false)
        assertNull(lastImpression("boolean-flag").bucketingKey())
    }

    @Test
    fun `blank bucketingKey is ignored with a warning that does not contain the value`() = runBlocking {
        start(context("test-user", "bucketingKey" to Value.String("   ")))

        assertTrue(OpenFeatureAPI.getClient().getBooleanValue("boolean-flag", false))

        assertNull(lastImpression("boolean-flag").bucketingKey())
        val warning = warnings.single { it.contains("bucketingKey") }
        assertTrue(warning, warning.contains("blank"))
    }

    @Test
    fun `over-length bucketingKey is passed to the SDK which returns control`() = runBlocking {
        start(context("test-user", "bucketingKey" to Value.String("b".repeat(251))))

        val details = OpenFeatureAPI.getClient().getBooleanDetails("boolean-flag", false)

        assertFalse(details.value)
        assertEquals(ErrorCode.FLAG_NOT_FOUND, details.errorCode)
    }

    @Test
    fun `track with bucketingKey sends the targeting key only`() = runBlocking {
        start(context("test-user", "bucketingKey" to Value.String("b1")))
        recordedRequests.clear()

        OpenFeatureAPI.getClient().track("button_clicked")
        delay(1000)

        val body = recordedRequests.toList().filter { it.path?.contains("/events/bulk") == true }
            .joinToString { it.body.clone().readUtf8() }
        assertFalse(body.contains("b1"))
        verifyEventSent(recordedRequests.toList(), eventName = "button_clicked", userKey = "test-user")
    }

    private fun context(targetingKey: String, vararg attributes: Pair<String, Value>) =
        ImmutableContext(targetingKey = targetingKey, attributes = mapOf(*attributes))

    private suspend fun start(initialContext: ImmutableContext) {
        splitFactory = buildFactory(initialContext.getTargetingKey())
        val splitClient = splitFactory.client(Key(initialContext.getTargetingKey()))
        withTimeout(15000) {
            while (!splitClient.isReady) delay(100)
        }
        val provider = createTestSplitProvider(
            splitFactory = splitFactory,
            config = SplitProvider.Config(
                applicationContext = ApplicationProvider.getApplicationContext(),
                sdkKey = "test-api-key"
            )
        )
        withTimeout(15000) {
            OpenFeatureAPI.setProviderAndWait(provider, initialContext = initialContext)
        }
    }

    private suspend fun lastImpression(flag: String): Impression {
        withTimeout(5000) {
            while (impressions.none { it.split() == flag }) delay(50)
        }
        return impressions.last { it.split() == flag }.also { impressions.clear() }
    }

    private fun buildFactory(userKey: String): SplitFactory {
        val baseUrl = mockWebServer.url("/").toString()
        val endpoints = ServiceEndpoints.builder()
            .apiEndpoint(baseUrl)
            .eventsEndpoint(baseUrl)
            .telemetryServiceEndpoint(baseUrl)
            .build()
        val config = SplitClientConfig.Builder()
            .serviceEndpoints(endpoints)
            .streamingEnabled(false)
            .featuresRefreshRate(999999)
            .segmentsRefreshRate(999999)
            .impressionsRefreshRate(999999)
            .eventsQueueSize(1)
            .eventFlushInterval(1)
            .logLevel(SplitLogLevel.WARNING)
            .impressionListener(object : ImpressionListener {
                override fun log(impression: Impression) {
                    impressions.add(impression)
                }

                override fun close() = Unit
            })
            .build()
        return SplitFactoryBuilder.build(
            "test-api-key",
            Key(userKey),
            config,
            ApplicationProvider.getApplicationContext()
        )
    }

    private fun dispatcher() = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            recordedRequests.add(request)
            val path = request.path.orEmpty()
            return when {
                path.contains("/memberships") -> MockResponse().setResponseCode(200)
                    .setBody("""{"ms":{"k":[],"cn":null},"ls":{"k":[],"cn":1702507130121}}""")

                path.contains("/splitChanges") -> {
                    val since = request.requestUrl?.queryParameter("since") ?: "-1"
                    val body = if (since == "-1") loadSplitChanges() else
                        """{"ff":{"splits":[],"since":1506703262916,"till":1506703262916},"rbs":{"d":[],"s":1506703262916,"t":1506703262916}}"""
                    MockResponse().setResponseCode(200).setBody(body)
                }

                path.contains("/v2/auth") -> MockResponse().setResponseCode(200).setBody("""{"pushEnabled":false}""")
                else -> MockResponse().setResponseCode(200).setBody("{}")
            }
        }
    }

    private fun loadSplitChanges(): String {
        val inputStream = javaClass.classLoader?.getResourceAsStream("split_changes_test.json")
            ?: throw IllegalStateException("Could not find split_changes_test.json")
        return inputStream.bufferedReader().use { it.readText() }
    }
}
