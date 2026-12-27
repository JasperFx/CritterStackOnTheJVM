package net.jasperfx.events.tags;

import java.util.List;

/**
 * One page of a {@link TagValueQuery}: JasperFx's {@code TagValuePage}.
 *
 * @param values the page's values, in the store's order of values, each once
 * @param nextAfter what {@link TagValueQuery#after()} is for the next page: the last value of this one. Null exactly
 *     when no value follows, so a full last page is not followed by an empty one
 */
public record TagValuePage(List<TagValueSummary> values, String nextAfter) {
    private static final TagValuePage EMPTY = new TagValuePage(List.of(), null);

    public TagValuePage {
        values = List.copyOf(values);
    }

    /** A page with no values and nothing after it. */
    public static TagValuePage empty() { return EMPTY; }
}
