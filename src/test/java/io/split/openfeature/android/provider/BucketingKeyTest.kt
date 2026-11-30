package io.split.openfeature.android.provider

import dev.openfeature.kotlin.sdk.EvaluationContext
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.Value
import io.split.android.client.api.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BucketingKeyTest {

    private fun ctx(targetingKey: String = "u1", vararg attributes: Pair<String, Value>): EvaluationContext =
        ImmutableContext(targetingKey = targetingKey, attributes = mapOf(*attributes))

    private val secret = "secret-b1"

    /** Blank and non-string values (C8-3). */
    private val invalid: Map<String, Pair<Value, String>> = mapOf(
        "empty" to (Value.String("") to "blank"),
        "whitespace" to (Value.String("   ") to "blank"),
        "integer" to (Value.Integer(7) to "not a string"),
        "double" to (Value.Double(7.5) to "not a string"),
        "boolean" to (Value.Boolean(true) to "not a string"),
        "structure" to (Value.Structure(mapOf("k" to Value.String(secret))) to "not a string"),
        "list" to (Value.List(listOf(Value.String(secret))) to "not a string"),
    )

    @Test
    fun `valid bucketingKey builds Key with matching and bucketing key`() {
        val context = ctx("u1", "bucketingKey" to Value.String("b1"))

        assertEquals("b1", BucketingKey.of(context))
        assertEquals(Key("u1", "b1"), BucketingKey.splitKey("u1", context))
        assertNull(BucketingKey.warning(context))
    }

    @Test
    fun `absent or null bucketingKey builds the plain targeting key`() {
        listOf(ctx("u1"), ctx("u1", "bucketingKey" to Value.Null)).forEach { context ->
            val key = BucketingKey.splitKey("u1", context)
            assertEquals(Key("u1"), key)
            assertNull(key.bucketingKey())
            assertNull(BucketingKey.warning(context))
        }
    }

    @Test
    fun `blank or non-string bucketingKey is ignored with a warning naming the reason but not the value`() {
        invalid.forEach { (case, valueAndReason) ->
            val (value, reason) = valueAndReason
            val context = ctx("u1", "bucketingKey" to value)

            assertNull(case, BucketingKey.of(context))
            assertEquals(case, Key("u1"), BucketingKey.splitKey("u1", context))
            val warning = BucketingKey.warning(context)!!
            assertTrue("$case: $warning", warning.contains("bucketingKey"))
            assertTrue("$case: $warning", warning.contains(reason))
            assertTrue("$case: $warning", warning.contains("using the targeting key only"))
            assertFalse("$case: $warning", warning.contains(secret))
        }
    }

    @Test
    fun `padded bucketingKey is trimmed`() {
        val context = ctx("u1", "bucketingKey" to Value.String(" b1 "))

        assertEquals(Key("u1", "b1"), BucketingKey.splitKey("u1", context))
        assertNull(BucketingKey.warning(context))
    }

    @Test
    fun `over-length bucketingKey is passed through unchanged`() {
        val long = "b".repeat(251)
        val context = ctx("u1", "bucketingKey" to Value.String(long))

        assertEquals(Key("u1", long), BucketingKey.splitKey("u1", context))
        assertNull(BucketingKey.warning(context))
    }

    @Test
    fun `only the exact name is reserved`() {
        val context = ctx(
            "u1",
            "BucketingKey" to Value.String("x"),
            "bucketing_key" to Value.String("y"),
        )

        assertEquals(Key("u1"), BucketingKey.splitKey("u1", context))
        assertEquals(mapOf("BucketingKey" to "x", "bucketing_key" to "y"), BucketingKey.attributes(context))
    }

    @Test
    fun `bucketingKey is removed from attributes whether valid or not`() {
        (invalid.values.map { it.first } + Value.String("b1") + Value.Null).forEach { value ->
            val attributes = BucketingKey.attributes(
                ctx("u1", "bucketingKey" to value, "plan" to Value.String("pro"), "BucketingKey" to Value.String("x"))
            )
            assertFalse(attributes.containsKey("bucketingKey"))
            assertEquals("pro", attributes["plan"])
            assertEquals("x", attributes["BucketingKey"])
        }
        assertEquals(emptyMap<String, Any?>(), BucketingKey.attributes(null))
    }

    @Test
    fun `missing or empty targeting key ignores bucketingKey with a warning`() {
        listOf("", "   ").forEach { targetingKey ->
            val context = ctx(targetingKey, "bucketingKey" to Value.String(secret))

            assertNull(BucketingKey.splitKey(targetingKey, context).bucketingKey())
            val warning = BucketingKey.warning(context)!!
            assertTrue(warning, warning.contains("bucketingKey"))
            assertTrue(warning, warning.contains("no targetingKey"))
            assertFalse(warning, warning.contains(secret))
        }
        // An invalid value without a targeting key reports the value issue.
        val warning = BucketingKey.warning(ctx("", "bucketingKey" to Value.Integer(1)))!!
        assertTrue(warning, warning.contains("not a string"))
        assertNull(BucketingKey.warning(ctx("")))
    }
}
