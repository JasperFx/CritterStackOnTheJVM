package net.jasperfx.events.daemon.parking;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import net.jasperfx.events.daemon.ParkedIdentity;
import net.jasperfx.events.daemon.ParkedIdentityKey;
import net.jasperfx.events.daemon.ParkedIdentityQuery;
import net.jasperfx.events.daemon.ParkedIdentityText;
import net.jasperfx.events.daemon.ParkedSelection;
import net.jasperfx.events.daemon.ShardFailureCategory;
import net.jasperfx.projections.IdentityEventsRequest;
import org.junit.jupiter.api.Test;

/** JVM only: the records of the parked identities, which .NET has as classes with init-only properties. */
class ParkedIdentityModelTests {
    record OrderNumber(UUID value) {}

    @Test
    void a_parked_identity_is_built_with_the_stored_form_of_its_identity() {
        var id = UUID.fromString("8b1d3e0c-5a5b-4c1e-9a0e-2a3b4c5d6e7f");
        var parkedAt = Instant.parse("2026-12-26T00:00:00Z");

        var parked = ParkedIdentity.builder("Orders", "All", "red", new OrderNumber(id))
                .firstFailingSequence(40)
                .resumeAfter(39)
                .category(ShardFailureCategory.APPLY_EVENT)
                .exceptionType("java.lang.IllegalStateException")
                .exceptionMessage("boom")
                .parkedAt(parkedAt)
                .build();

        assertEquals("Orders", parked.projectionName());
        assertEquals(1, parked.projectionVersion());
        assertEquals("8b1d3e0c-5a5b-4c1e-9a0e-2a3b4c5d6e7f", parked.identityText());
        assertEquals("guid", parked.identityType());
        assertEquals(new OrderNumber(id), parked.identity());
        assertEquals(new ParkedIdentityKey("Orders", 1, "All", "red", "8b1d3e0c-5a5b-4c1e-9a0e-2a3b4c5d6e7f"), parked.key());
        assertEquals(0, parked.replayAttempts());

        var retried = parked.toBuilder().replayAttempts(2).lastAttemptError("still failing").build();
        assertEquals(2, retried.replayAttempts());
        assertEquals(parked.key(), retried.key());
        assertEquals(parkedAt, retried.parkedAt());
    }

    @Test
    void a_selection_is_everything_or_the_oldest_few() {
        assertNull(ParkedSelection.all().oldest());
        assertEquals(5, ParkedSelection.oldestFirst(5).oldest());
        assertThrows(IllegalArgumentException.class, () -> ParkedSelection.oldestFirst(0));
    }

    @Test
    void a_query_starts_with_no_filter_and_a_limit_of_one_hundred() {
        var query = new ParkedIdentityQuery();
        assertNull(query.projectionName());
        assertNull(query.tenantId());
        assertEquals(100, query.limit());

        var narrowed = query.withProjectionName("Orders").withProjectionVersion(2).withShardKey("All").withTenantId("red").withLimit(10);
        assertEquals(new ParkedIdentityQuery("Orders", 2, "All", "red", 10), narrowed);
    }

    @Test
    void a_request_for_an_identitys_events_reads_five_hundred_at_a_time() {
        var request = new IdentityEventsRequest("Orders", "order/12");

        assertEquals(500, request.limit());
        assertEquals(20, request.withLimit(20).limit());
        assertEquals("red", request.withTenantId("red").tenantId());
    }

    @Test
    void an_identity_that_is_no_stored_kind_is_refused() {
        var refused = assertThrows(IllegalArgumentException.class, () -> ParkedIdentityText.format(java.time.LocalDate.of(2026, 12, 26)));
        assertEquals("java.time.LocalDate is not an identity a parked row can hold.", refused.getMessage());
    }
}
