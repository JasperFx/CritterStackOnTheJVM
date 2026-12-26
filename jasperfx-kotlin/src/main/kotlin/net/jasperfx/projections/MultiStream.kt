package net.jasperfx.projections

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventSlice
import net.jasperfx.events.References
import net.jasperfx.events.grouping.FanoutMode
import net.jasperfx.events.grouping.SliceGroup

/**
 * Kotlin forms of the grouping rules of a [MultiStreamProjection], which read the event class from the type
 * argument as JasperFx's `Identity<TEvent>(...)` does. The forms that name the class
 * ([MultiStreamProjection.identity] and the others) are the ones Java calls, and do the same.
 */

/** An event whose data is an [E] applies to the document its data names. */
inline fun <reified E : Any, ID : Any> MultiStreamProjection<*, ID>.identity(noinline identity: (E) -> ID?) =
    identity(E::class.java, identity)

/** An event whose data is an [E] applies to the document the event names, its metadata included. */
inline fun <reified E : Any, ID : Any> MultiStreamProjection<*, ID>.identityFromEvent(noinline identity: (EventEnvelope<E>) -> ID?) =
    identityFromEvent(E::class.java, identity)

/** An event whose data is an [E] applies to each document its data names. */
inline fun <reified E : Any, ID : Any> MultiStreamProjection<*, ID>.identities(noinline identities: (E) -> Iterable<ID>) =
    identities(E::class.java, identities)

/** An event whose data is an [E] applies to the document its stream names. */
inline fun <reified E : Any> MultiStreamProjection<*, *>.identityFromStream() = identityFromStream(E::class.java)

/** An event applies to the document of each stored tag of type [TAG] it carries. */
inline fun <reified TAG : Any> MultiStreamProjection<*, *>.identityFromTag() = identityFromTag(TAG::class.java)

/** The children an [E] holds become events of their own, behind their parent. */
inline fun <reified E : Any, CHILD : Any> MultiStreamProjection<*, *>.fanOut(
    mode: FanoutMode = FanoutMode.AFTER_GROUPING,
    noinline fanOut: (E) -> Iterable<CHILD>,
) = fanOut(E::class.java, fanOut, mode)

/** An event whose data is an [E] deletes the document. */
inline fun <reified E : Any> MultiStreamProjection<*, *>.deleteEvent() = deleteEvent(E::class.java)

/** Starts an enrichment of the group's slices with entities of type [ENTITY]. */
inline fun <S, ID, reified ENTITY : Any> SliceGroup<S, ID>.enrichWith(): SliceGroup<S, ID>.EntityStep<ENTITY> =
    enrichWith(ENTITY::class.java)

/** The entity of type [T] that a slice's events refer to, or null. */
inline fun <reified T : Any> EventSlice<*, *>.referenced(): T? = References.tryFind(events(), T::class.java)
