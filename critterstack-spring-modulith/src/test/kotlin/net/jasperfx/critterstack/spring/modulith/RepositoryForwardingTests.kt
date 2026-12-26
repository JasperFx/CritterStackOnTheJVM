package net.jasperfx.critterstack.spring.modulith

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.modulith.events.EventPublication.Status
import org.springframework.modulith.events.core.EventPublicationRepository
import org.springframework.modulith.events.core.EventPublicationRepository.FailedCriteria
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.modulith.events.core.PublicationTargetIdentifier
import org.springframework.modulith.events.core.TargetEventPublication
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * #13: the fold-in is in front of Modulith's repository for `create` and for nothing else. Every other method of the
 * interface reaches Modulith's, the default methods included: they are where Modulith keeps a publication's status.
 */
class RepositoryForwardingTests {
    private val serializer = object : EventSerializer {
        override fun serialize(event: Any): Any = event.toString()
        override fun <T : Any> deserialize(serialized: Any, type: Class<T>): T = throw UnsupportedOperationException()
    }

    private val publication = TargetEventPublication.of("an event", PublicationTargetIdentifier.of("a listener"), Instant.now())

    private val arguments: Map<Class<*>, Any> = mapOf(
        TargetEventPublication::class.java to publication, UUID::class.java to publication.identifier, Instant::class.java to Instant.now(),
        Any::class.java to "an event", PublicationTargetIdentifier::class.java to publication.targetIdentifier, List::class.java to listOf(publication.identifier),
        Status::class.java to Status.FAILED, FailedCriteria::class.java to FailedCriteria.ALL,
    )

    /** Modulith's side: remembers what was called and answers what no default method of the interface answers. */
    private class Behind {
        val called = ArrayList<Method>()

        val repository = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(EventPublicationRepository::class.java)) { _, method, args ->
            called.add(method)
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> true
                Int::class.javaPrimitiveType -> 42
                List::class.java -> ANSWER
                Optional::class.java -> Optional.empty<TargetEventPublication>()
                TargetEventPublication::class.java -> args[0]
                else -> null
            }
        } as EventPublicationRepository
    }

    private companion object { val ANSWER: List<TargetEventPublication> = ArrayList() }

    private fun folding(behind: EventPublicationRepository): EventPublicationRepository = PublicationFoldIn(serializer).wrap(behind)

    @Test
    fun every_method_reaches_modulith() {
        val missed = ArrayList<String>()
        for (method in EventPublicationRepository::class.java.methods.filter { !Modifier.isStatic(it.modifiers) }) {
            val behind = Behind()
            val args = method.parameterTypes.map { arguments[it] ?: error("no argument for ${it.name} of $method") }.toTypedArray()
            try { method.invoke(folding(behind.repository), *args) } catch (_: java.lang.reflect.InvocationTargetException) { }
            if (behind.called != listOf(method)) missed.add(method.name)
        }
        assertEquals(emptyList<String>(), missed.sorted(), "methods that did not reach Modulith's repository")
    }
}
