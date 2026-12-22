package net.jasperfx.spikes

import io.usethesource.capsule.core.PersistentTrieMap
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import net.jasperfx.internal.ClassLookup
import net.jasperfx.internal.KeyLookup
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.streams.asSequence

/*
 * Issue #27: which structure holds the store's read-mostly lookups (where .NET uses ImHashMap). Three benchmarks:
 *
 *   ClassKeyLookupBenchmark    one lookup by Class, at 16 / 64 / 256 entries
 *   StringKeyLookupBenchmark   one lookup by String, at 16 / 64 / 256 entries
 *   LookupWriteBenchmark       add one entry and take it out again, at 16 / 256 entries
 *
 * Every lookup hits (a miss happens once per key in the store, then the key is registered). One invocation looks up
 * a fixed pseudo-random sequence of 1,024 keys, one after another, and the score is divided by 1,024
 * (@OperationsPerInvocation): nanoseconds per lookup, back to back. A first version looked up one key per invocation;
 * at 1 to 2 ns that sat on the harness's own floor and could not tell the candidates apart. `baseline` walks the
 * sequence without looking anything up.
 *
 * The copy-on-write candidates are read through a volatile field on every lookup, as the store would hold them.
 * ConcurrentHashMap sits in a final field. ClassValue is measured twice: in an instance field, and in a static final
 * field as the store would really hold one.
 *
 *   ./gradlew :spikes:jmh -Pjmh.includes=Lookup
 *
 * The numbers and what was decided from them: docs/core/INTERNAL_LOOKUPS.md.
 */

private const val PROBES = 1024

/** `count` classes of java.base, loaded without initializing them: real Class objects with real identity hashes. */
internal fun jdkClasses(count: Int): List<Class<*>> {
    val root = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules/java.base/java/util")
    val names = Files.walk(root).use { paths ->
        paths.asSequence()
            .map { root.parent.parent.relativize(it).toString() }
            .filter { it.endsWith(".class") && !it.contains("module-info") }
            .map { it.removeSuffix(".class").replace('/', '.') }
            .sorted()
            .toList()
    }
    val classes = ArrayList<Class<*>>(count)
    for (name in names) {
        if (classes.size == count) break
        try { classes += Class.forName(name, false, null) } catch (_: Throwable) { /* not loadable here: skip */ }
    }
    check(classes.size == count) { "only ${classes.size} classes found" }
    return classes
}

/** `count` alias-shaped strings (snake case, 12 to 35 characters), as an event type alias or a tenant id would be. */
internal fun aliasKeys(count: Int): List<String> {
    val subjects = listOf("order", "invoice", "shipment", "customer_account", "payment", "inventory_item", "subscription", "support_ticket")
    val verbs = listOf("created", "updated", "cancelled", "line_item_added", "approved", "archived", "reassigned", "status_changed")
    return List(count) { i -> "${subjects[i % 8]}_${verbs[(i / 8) % 8]}" + if (i >= 64) "_v${i / 64 + 1}" else "" }
        .also { check(it.toSet().size == count) }
}

/** A ClassValue as the store would hold one: in a static final field, which the JIT treats as a constant. */
private val STATIC_CLASS_VALUE: ClassValue<Any> = object : ClassValue<Any>() {
    override fun computeValue(type: Class<*>): Any = type.name
}

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(2)
open class ClassKeyLookupBenchmark {
    @Param("16", "64", "256")
    @JvmField var size = 0

    private lateinit var probes: Array<Class<*>>

    private val classLookup = ClassLookup<Any>()
    private lateinit var classValue: ClassValue<Any>
    @Volatile private var jdkImmutable: Map<Class<*>, Any> = emptyMap()
    @Volatile private var hashMap: HashMap<Class<*>, Any> = HashMap()
    @Volatile private var identityMap: IdentityHashMap<Class<*>, Any> = IdentityHashMap()
    @Volatile private var kotlinx: PersistentMap<Class<*>, Any> = persistentHashMapOf()
    @Volatile private var capsule: io.usethesource.capsule.Map.Immutable<Class<*>, Any> = PersistentTrieMap.of()
    private val concurrent = ConcurrentHashMap<Class<*>, Any>()

    @Setup
    fun setup() {
        val keys = jdkClasses(size)
        val source = HashMap<Class<*>, Any>()
        for (k in keys) source[k] = k.name
        for ((k, v) in source) {
            classLookup.put(k, v)
            concurrent[k] = v
            kotlinx = kotlinx.put(k, v)
            capsule = capsule.__put(k, v)
        }
        hashMap = HashMap(source)
        identityMap = IdentityHashMap(source)
        jdkImmutable = java.util.Map.copyOf(source)
        classValue = object : ClassValue<Any>() {
            override fun computeValue(type: Class<*>): Any = source.getValue(type)
        }
        for (k in keys) { classValue.get(k); STATIC_CLASS_VALUE.get(k) }

        val random = Random(27)
        probes = Array(PROBES) { keys[random.nextInt(size)] }
    }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun baseline(bh: Blackhole) { for (k in probes) bh.consume(k) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun classLookup(bh: Blackhole) { for (k in probes) bh.consume(classLookup.get(k)) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun classValue(bh: Blackhole) { for (k in probes) bh.consume(classValue.get(k)) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun classValueStaticFinal(bh: Blackhole) { for (k in probes) bh.consume(STATIC_CLASS_VALUE.get(k)) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun jdkImmutableMap(bh: Blackhole) { for (k in probes) bh.consume(jdkImmutable[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun hashMapCopyOnWrite(bh: Blackhole) { for (k in probes) bh.consume(hashMap[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun identityHashMapCopyOnWrite(bh: Blackhole) { for (k in probes) bh.consume(identityMap[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun kotlinxPersistentHashMap(bh: Blackhole) { for (k in probes) bh.consume(kotlinx[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun capsuleTrieMap(bh: Blackhole) { for (k in probes) bh.consume(capsule[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun concurrentHashMap(bh: Blackhole) { for (k in probes) bh.consume(concurrent[k]) }
}

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(2)
open class StringKeyLookupBenchmark {
    @Param("16", "64", "256")
    @JvmField var size = 0

    private lateinit var probes: Array<String>

    private val keyLookup = KeyLookup<String, Any>()
    @Volatile private var jdkImmutable: Map<String, Any> = emptyMap()
    @Volatile private var hashMap: HashMap<String, Any> = HashMap()
    @Volatile private var kotlinx: PersistentMap<String, Any> = persistentHashMapOf()
    @Volatile private var capsule: io.usethesource.capsule.Map.Immutable<String, Any> = PersistentTrieMap.of()
    private val concurrent = ConcurrentHashMap<String, Any>()

    @Setup
    fun setup() {
        val keys = aliasKeys(size)
        val source = HashMap<String, Any>()
        for (k in keys) source[k] = k.length
        for ((k, v) in source) {
            keyLookup.put(k, v)
            concurrent[k] = v
            kotlinx = kotlinx.put(k, v)
            capsule = capsule.__put(k, v)
        }
        hashMap = HashMap(source)
        jdkImmutable = java.util.Map.copyOf(source)

        // The store looks up a string it just read (a `type` column, a tenant id): equal to the key, never the same
        // instance. So every probe is a copy, and equals() compares the characters. Its hash is cached after the first
        // use, as it is for every candidate alike.
        val copies = keys.map { String(it.toCharArray()) }
        val random = Random(27)
        probes = Array(PROBES) { copies[random.nextInt(size)] }
    }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun baseline(bh: Blackhole) { for (k in probes) bh.consume(k) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun keyLookup(bh: Blackhole) { for (k in probes) bh.consume(keyLookup.get(k)) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun jdkImmutableMap(bh: Blackhole) { for (k in probes) bh.consume(jdkImmutable[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun hashMapCopyOnWrite(bh: Blackhole) { for (k in probes) bh.consume(hashMap[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun kotlinxPersistentHashMap(bh: Blackhole) { for (k in probes) bh.consume(kotlinx[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun capsuleTrieMap(bh: Blackhole) { for (k in probes) bh.consume(capsule[k]) }

    @Benchmark @OperationsPerInvocation(PROBES)
    fun concurrentHashMap(bh: Blackhole) { for (k in probes) bh.consume(concurrent[k]) }
}

/**
 * The price of a write: add one entry to a lookup of `size` and take it out again, so the structure is the same size
 * on every invocation. For the copy-on-write candidates that is two copies of the whole table; for the tries, two
 * paths; for ConcurrentHashMap, two in-place updates.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(2)
open class LookupWriteBenchmark {
    @Param("16", "256")
    @JvmField var size = 0

    private val extraKey = "refund_issued_to_customer"
    private val extraClass: Class<*> = LookupWriteBenchmark::class.java
    private val value = Any()

    private val classLookup = ClassLookup<Any>()
    private val keyLookup = KeyLookup<String, Any>()
    @Volatile private var jdkImmutable: Map<String, Any> = emptyMap()
    @Volatile private var hashMap: HashMap<String, Any> = HashMap()
    @Volatile private var kotlinx: PersistentMap<String, Any> = persistentHashMapOf()
    @Volatile private var capsule: io.usethesource.capsule.Map.Immutable<String, Any> = PersistentTrieMap.of()
    private val concurrent = ConcurrentHashMap<String, Any>()

    @Setup
    fun setup() {
        for (k in jdkClasses(size)) classLookup.put(k, value)
        val source = HashMap<String, Any>()
        for (k in aliasKeys(size)) source[k] = value
        for ((k, v) in source) {
            keyLookup.put(k, v)
            concurrent[k] = v
            kotlinx = kotlinx.put(k, v)
            capsule = capsule.__put(k, v)
        }
        hashMap = HashMap(source)
        jdkImmutable = java.util.Map.copyOf(source)
    }

    @Benchmark fun classLookup(): Any? {
        classLookup.put(extraClass, value)
        return classLookup.remove(extraClass)
    }

    @Benchmark fun keyLookup(): Any? {
        keyLookup.put(extraKey, value)
        return keyLookup.remove(extraKey)
    }

    @Benchmark fun jdkImmutableMap(): Any {
        val added = HashMap(jdkImmutable); added[extraKey] = value
        jdkImmutable = java.util.Map.copyOf(added)
        val removed = HashMap(jdkImmutable); removed.remove(extraKey)
        jdkImmutable = java.util.Map.copyOf(removed)
        return jdkImmutable
    }

    @Benchmark fun hashMapCopyOnWrite(): Any {
        val added = HashMap(hashMap); added[extraKey] = value
        hashMap = added
        val removed = HashMap(hashMap); removed.remove(extraKey)
        hashMap = removed
        return removed
    }

    @Benchmark fun kotlinxPersistentHashMap(): Any {
        kotlinx = kotlinx.put(extraKey, value)
        kotlinx = kotlinx.remove(extraKey)
        return kotlinx
    }

    @Benchmark fun capsuleTrieMap(): Any {
        capsule = capsule.__put(extraKey, value)
        capsule = capsule.__remove(extraKey)
        return capsule
    }

    @Benchmark fun concurrentHashMap(): Any? {
        concurrent[extraKey] = value
        return concurrent.remove(extraKey)
    }
}
