package net.jasperfx.events.tags;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * JasperFx's {@code EventTests/Tags/TagValueListingDefaultsTests.cs} at 3.38.1. Not ported:
 * {@code the_default_throws_rather_than_answering_an_empty_page}, which is about the default member of a .NET
 * interface other stores implement; the JVM has no such interface.
 */
class TagValueListingDefaultsTests {
    @Test
    void a_query_starts_at_the_first_value_with_the_default_page_size() {
        var query = TagValueQuery.of("StudentId");

        assertEquals("StudentId", query.tagName());
        assertNull(query.tenantId());
        assertNull(query.after());
        assertNull(query.prefix());
        assertEquals(TagValueQuery.DEFAULT_PAGE_SIZE, query.pageSize());
        assertEquals(100, TagValueQuery.DEFAULT_PAGE_SIZE);

        query.assertIsWellFormed();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -5})
    void a_page_size_below_one_is_refused(int pageSize) {
        assertThrows(IllegalArgumentException.class, () -> TagValueQuery.builder("StudentId").pageSize(pageSize).build().assertIsWellFormed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void a_blank_tag_name_is_refused(String tagName) {
        assertThrows(IllegalArgumentException.class, () -> TagValueQuery.of(tagName).assertIsWellFormed());
    }

    @Test
    void the_empty_page_has_nothing_after_it() {
        assertTrue(TagValuePage.empty().values().isEmpty());
        assertNull(TagValuePage.empty().nextAfter());
    }

    @Test
    void a_summary_carries_its_counts() {
        var summary = new TagValueSummary("c-12", 4, 10, 48);

        assertEquals(new TagValueSummary("c-12", 4, 10, 48), summary);
        assertEquals(4, summary.eventCount());
        assertEquals(10, summary.firstSequence());
        assertEquals(48, summary.lastSequence());
    }

    /** The JVM's own: the builder keeps every member, and a page does not change with the list it was made of. */
    @Test
    void a_query_for_the_next_page_keeps_the_rest() {
        var next = TagValueQuery.builder("route").tenantId("acme").prefix("north").pageSize(3).build().toBuilder().after("north03").build();
        assertEquals(List.of("route", "acme", "north", "north03"), List.of(next.tagName(), next.tenantId(), next.prefix(), next.after()));
        assertEquals(3, next.pageSize());

        var values = new ArrayList<>(List.of(new TagValueSummary("a", 1, 1, 1)));
        var page = new TagValuePage(values, "a");
        values.clear();
        assertEquals(1, page.values().size());
    }
}
