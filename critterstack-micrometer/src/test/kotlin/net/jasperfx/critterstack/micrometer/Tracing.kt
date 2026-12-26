package net.jasperfx.critterstack.micrometer

import brave.Tracing
import brave.handler.MutableSpan
import brave.handler.SpanHandler
import brave.propagation.ThreadLocalCurrentTraceContext
import brave.sampler.Sampler
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext
import io.micrometer.tracing.brave.bridge.BraveTracer
import io.micrometer.tracing.handler.DefaultTracingObservationHandler
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext
import io.micrometer.tracing.otel.bridge.OtelTracer
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList

/** A finished span, whichever bridge made it: its name, its ids and every text it carries. */
class FinishedSpan(val name: String, val traceId: String, val spanId: String, val parentId: String?, val tags: Map<String, String>, val texts: String)

/** One of Micrometer Tracing's two bridges on its real SDK, keeping the finished spans in memory. */
class TestTracing(val name: String, val tracer: Tracer, val spans: List<FinishedSpan>, private val closing: () -> Unit) : AutoCloseable {
    /** An observation registry whose observations become spans of [tracer], as Spring Boot sets one up. */
    fun observations(): ObservationRegistry = ObservationRegistry.create().also { it.observationConfig().observationHandler(DefaultTracingObservationHandler(tracer)) }

    /** Runs [body] in a new span, a child of the current one. */
    fun <T> inSpan(name: String, body: (io.micrometer.tracing.Span) -> T): T {
        val span = tracer.nextSpan().name(name).start()
        return try {
            tracer.withSpan(span).use { body(span) }
        } finally {
            span.end()
        }
    }

    override fun close() = closing()
    override fun toString(): String = name

    companion object {
        fun otel(sampler: io.opentelemetry.sdk.trace.samplers.Sampler = io.opentelemetry.sdk.trace.samplers.Sampler.alwaysOn()): TestTracing {
            val spans = CopyOnWriteArrayList<FinishedSpan>()
            val exporter = object : SpanExporter {
                override fun export(batch: MutableCollection<SpanData>): CompletableResultCode {
                    for (span in batch) {
                        val tags = HashMap<String, String>()
                        span.attributes.forEach { key, value -> tags[key.key] = value.toString() }
                        spans += FinishedSpan(span.name, span.traceId, span.spanId, span.parentSpanId.takeUnless { it.all { c -> c == '0' } }, tags, span.toString())
                    }
                    return CompletableResultCode.ofSuccess()
                }
                override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
                override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
            }
            val provider = SdkTracerProvider.builder().setSampler(sampler).addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
            return TestTracing("otel", OtelTracer(provider.get("test"), OtelCurrentTraceContext()) { }, spans) { provider.close() }
        }

        fun brave(sampler: Sampler = Sampler.ALWAYS_SAMPLE, traceId128Bit: Boolean = true): TestTracing {
            val spans = CopyOnWriteArrayList<FinishedSpan>()
            val current = ThreadLocalCurrentTraceContext.create()
            val tracing = Tracing.newBuilder().currentTraceContext(current).sampler(sampler).traceId128Bit(traceId128Bit).supportsJoin(false)
                .addSpanHandler(object : SpanHandler() {
                    override fun end(context: brave.propagation.TraceContext, span: MutableSpan, cause: Cause): Boolean {
                        spans += FinishedSpan(span.name() ?: "", span.traceId(), span.id(), span.parentId(), HashMap(span.tags()), "$span ${span.error()}")
                        return true
                    }
                }).build()
            return TestTracing("brave", BraveTracer(tracing.tracer(), BraveCurrentTraceContext(current)), spans) { tracing.close() }
        }
    }
}
