package net.jasperfx.events.tags;

/**
 * Which values of one tag type to list, a page at a time, ordered by value: JasperFx's {@code TagValueQuery}.
 * {@code TagValueQuery.of("StudentId")} is the first page of every value, and a query with more to it comes from
 * {@link #builder(String)}. It cannot be changed; {@link #toBuilder()} makes the query of the next page.
 */
public final class TagValueQuery {
    /** The page size of a query that names none. */
    public static final int DEFAULT_PAGE_SIZE = 100;

    private final String tagName;
    private final String tenantId;
    private final String after;
    private final int pageSize;
    private final String prefix;

    private TagValueQuery(Builder builder) {
        tagName = builder.tagName;
        tenantId = builder.tenantId;
        after = builder.after;
        pageSize = builder.pageSize;
        prefix = builder.prefix;
    }

    /** The first page of every value of the tag type called {@code tagName}. */
    public static TagValueQuery of(String tagName) { return builder(tagName).build(); }

    /** A query over the tag type called {@code tagName}; see {@link #tagName()}. */
    public static Builder builder(String tagName) { return new Builder(tagName); }

    /** A builder that starts from this query. */
    public Builder toBuilder() { return new Builder(tagName).tenantId(tenantId).after(after).pageSize(pageSize).prefix(prefix); }

    /**
     * The tag type by its simple name ({@code StudentId}) or its table suffix ({@code student}), whatever the case. A
     * name no registered tag type has is refused, never answered with an empty page.
     */
    public String tagName() { return tagName; }

    /**
     * The tenant whose events count, where events carry a tenant (conjoined tenancy). Null is every tenant's events,
     * counted together.
     */
    public String tenantId() { return tenantId; }

    /**
     * List the values behind this one, which is not listed itself: the previous page's
     * {@link TagValuePage#nextAfter()}. Null starts at the first value. A value no event carries is still a position.
     */
    public String after() { return after; }

    /** The most values a page holds, at least 1. */
    public int pageSize() { return pageSize; }

    /** List only the values whose text starts with this, whatever the case. Null or empty lists every value. */
    public String prefix() { return prefix; }

    /**
     * What a store checks before it reads anything: a tag type is named, and a page holds at least one value.
     *
     * @throws IllegalArgumentException when either is not so
     */
    public void assertIsWellFormed() {
        if (tagName == null || tagName.isBlank()) {
            throw new IllegalArgumentException("A tag value listing needs the name of a registered tag type.");
        }
        if (pageSize < 1) {
            throw new IllegalArgumentException("A tag value listing page holds at least one value, not " + pageSize + ".");
        }
    }

    @Override
    public String toString() {
        return "TagValueQuery(tagName=" + tagName + ", pageSize=" + pageSize + ")";
    }

    /** Makes a {@link TagValueQuery}. */
    public static final class Builder {
        private final String tagName;
        private String tenantId;
        private String after;
        private int pageSize = DEFAULT_PAGE_SIZE;
        private String prefix;

        private Builder(String tagName) { this.tagName = tagName; }

        /** See {@link TagValueQuery#tenantId()}. */
        public Builder tenantId(String tenantId) { this.tenantId = tenantId; return this; }

        /** See {@link TagValueQuery#after()}. */
        public Builder after(String after) { this.after = after; return this; }

        /** See {@link TagValueQuery#pageSize()}. */
        public Builder pageSize(int pageSize) { this.pageSize = pageSize; return this; }

        /** See {@link TagValueQuery#prefix()}. */
        public Builder prefix(String prefix) { this.prefix = prefix; return this; }

        public TagValueQuery build() { return new TagValueQuery(this); }
    }
}
