package net.jasperfx.critterstack.micrometer

import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * What the two tracing bridges answer for the current trace, on their real SDKs: that Micrometer Tracing exposes the
 * parent span id was believed when #15 was planned, and is checked here. No database.
 */
class TraceContextCorrelationSourceTests {
    private fun tracing(bridge: String) = if (bridge == "otel") TestTracing.otel() else TestTracing.brave()

    @ParameterizedTest
    @ValueSource(strings = ["otel", "brave"])
    fun the_trace_id_and_the_w3c_parent_of_a_nested_span(bridge: String) = tracing(bridge).use { tracing ->
        val source = TraceContextCorrelationSource(tracing.tracer)
        tracing.inSpan("parent") { parent ->
            tracing.inSpan("child") { child ->
                assertEquals(child.context().traceId(), source.correlationId())
                assertEquals(32, source.correlationId()!!.length)
                assertEquals("00-${parent.context().traceId()}-${parent.context().spanId()}-01", source.causationId())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["otel", "brave"])
    fun a_root_span_has_no_causation_id(bridge: String) = tracing(bridge).use { tracing ->
        val source = TraceContextCorrelationSource(tracing.tracer)
        tracing.inSpan("root") { root ->
            assertEquals(root.context().traceId(), source.correlationId())
            assertNull(source.causationId())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["otel", "brave"])
    fun no_current_span_gives_nothing(bridge: String) = tracing(bridge).use { tracing ->
        val source = TraceContextCorrelationSource(tracing.tracer)
        assertNull(source.correlationId())
        assertNull(source.causationId())
    }

    @Test
    fun the_noop_tracer_gives_nothing() {
        val source = TraceContextCorrelationSource(Tracer.NOOP)
        assertNull(source.correlationId())
        assertNull(source.causationId())
    }

    /** What a server sees of a caller in another process, a .NET one included: the header's own text is the causation id. */
    @ParameterizedTest
    @ValueSource(strings = ["otel", "brave"])
    fun a_remote_parent_is_the_traceparent_it_sent(bridge: String) = tracing(bridge).use { tracing ->
        val source = TraceContextCorrelationSource(tracing.tracer)
        val remote = tracing.tracer.traceContextBuilder()
            .traceId("0af7651916cd43dd8448eb211c80319c").spanId("b7ad6b7169203331").sampled(true).build()
        val span = tracing.tracer.spanBuilder().setParent(remote).name("server").start()
        try {
            tracing.tracer.withSpan(span).use {
                assertEquals("0af7651916cd43dd8448eb211c80319c", source.correlationId())
                assertEquals("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01", source.causationId())
            }
        } finally {
            span.end()
        }
    }

    @Test
    fun a_64_bit_trace_id_is_padded_in_the_causation_id() = TestTracing.brave(traceId128Bit = false).use { tracing ->
        val source = TraceContextCorrelationSource(tracing.tracer)
        tracing.inSpan("parent") { parent ->
            tracing.inSpan("child") {
                assertEquals(16, source.correlationId()!!.length)
                assertEquals("00-0000000000000000${parent.context().traceId()}-${parent.context().spanId()}-01", source.causationId())
            }
        }
    }

    /**
     * The one difference between the bridges. A trace the sampler dropped keeps its ids on both, but OpenTelemetry's
     * SDK makes a span that does not record, which cannot name its parent; Brave's can, as .NET's `Activity` can.
     */
    @Test
    fun a_span_that_is_not_sampled_has_its_trace_id_and_on_brave_its_parent() {
        TestTracing.brave(brave.sampler.Sampler.NEVER_SAMPLE).use { tracing ->
            val source = TraceContextCorrelationSource(tracing.tracer)
            tracing.inSpan("parent") { parent ->
                tracing.inSpan("child") { child ->
                    assertEquals(child.context().traceId(), source.correlationId())
                    assertEquals("00-${parent.context().traceId()}-${parent.context().spanId()}-00", source.causationId())
                }
            }
        }
        TestTracing.otel(io.opentelemetry.sdk.trace.samplers.Sampler.alwaysOff()).use { tracing ->
            val source = TraceContextCorrelationSource(tracing.tracer)
            tracing.inSpan("parent") {
                tracing.inSpan("child") { child ->
                    assertEquals(child.context().traceId(), source.correlationId())
                    assertNull(source.causationId())
                }
            }
        }
    }
}
