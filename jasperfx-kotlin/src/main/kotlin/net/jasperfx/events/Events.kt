@file:JvmName("EventsKt")

package net.jasperfx.events

import net.jasperfx.events.tags.EventTagQuery

/** Wrap a value as an event: JasperFx's `data.AsEvent()`. */
fun <T : Any> T.asEvent(): Event<T> = Event.of(this)

/** Wrap a value as an event for a tenant. */
fun <T : Any> T.asEvent(tenantId: String): Event<T> = Event.of(tenantId, this)

/** The alias of an event type: `eventTypeName<InvoiceIssued>()` is `invoice_issued`. */
inline fun <reified T : Any> eventTypeName(style: EventNamingStyle = EventNamingStyle.CLASSIC_TYPE_NAME): String =
    EventTypeNames.forType(T::class.java, style)

/** The identity of an event's stream, typed: `event.identity<OrderId>()`. */
inline fun <reified ID : Any> EventEnvelope<*>.identity(): ID = EventIdentity.identityFor(ID::class.java, this)

/** Store a type under an alias decoupled from its class name: `registry.mapEventType<InvoiceIssued>("invoice_issued_v2")`. */
inline fun <reified T : Any> EventRegistry.mapEventType(alias: String): EventMapping<T> = mapEventType(T::class.java, alias)

/** Events of type [E] that carry [tag]: `EventTagQuery().orOf<StudentEnrolled>(student).orOf<StudentDropped>(student)`. */
inline fun <reified E : Any> EventTagQuery.orOf(tag: Any): EventTagQuery = or(E::class.java, tag)
