package net.jasperfx.projections;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;

/**
 * The identity of one asynchronous shard: JasperFx's {@code ShardName}. Its {@link #identity()} is the key of the
 * shard's progression row, so the text is JasperFx's exactly: {@code Name:ShardKey}, {@code Name:V{n}:ShardKey} from
 * version 2 on, each with {@code :Tenant} behind it for a shard bound to one tenant, and the bare
 * {@code HighWaterMark} or {@code HighWaterMark:Tenant} for the high-water rows.
 *
 * <p>The tenant is a slot of its own at the end and is never folded into the shard key; null means the shard is
 * the store's, not one tenant's. Two names are equal when their identities are.
 *
 * <p>The version is an {@code int} where .NET has a {@code uint}; a version below 1 is written as given, as in
 * .NET (a composite projection is version 0).
 */
public final class ShardName {
    /** The shard key of a projection that has one shard. */
    public static final String ALL = "All";

    // URI is immutable, so every shard shares the default instead of parsing its own
    private static final URI DEFAULT_DATABASE = URI.create("database://default");

    private final String name;
    private final String shardKey;
    private final int version;
    private final String tenantId;
    private final String identity;
    private URI database = DEFAULT_DATABASE;
    private Integer stageNumber;
    private String compositeParentName;
    private String relativeUrl;

    /** A name from all four parts. A null or empty tenant is the store-wide shard. */
    public ShardName(String name, String shardKey, int version, String tenantId) {
        this.name = Objects.requireNonNull(name, "name");
        this.shardKey = Objects.requireNonNull(shardKey, "shardKey");
        this.version = version;
        this.tenantId = tenantId == null || tenantId.isEmpty() ? null : tenantId;

        // The high-water mark has a bare, well-known identity and no shard key. Only the store-wide mark is the bare
        // constant: a tenant's mark is a row of its own (jasperfx#618).
        if (name.equals(ShardState.HIGH_WATER_MARK)) {
            this.identity = this.tenantId == null ? ShardState.HIGH_WATER_MARK : ShardState.HIGH_WATER_MARK + ":" + this.tenantId;
        } else {
            String suffix = this.tenantId == null ? "" : ":" + this.tenantId;
            this.identity = version > 1
                    ? name + ":V" + version + ":" + shardKey + suffix
                    : name + ":" + shardKey + suffix;
        }
    }

    public ShardName(String name, String shardKey, int version) {
        this(name, shardKey, version, null);
    }

    /** The one shard of a projection at version 1. */
    public ShardName(String name) {
        this(name, ALL, 1, null);
    }

    /** JasperFx's {@code ShardName.Compose} with its defaults: the shard {@code All}, no tenant, version 1. */
    public static ShardName compose(String name) {
        return new ShardName(name, ALL, 1, null);
    }

    /** The store-wide shard of a projection at {@code version}: {@code Compose(name, version: version)}. */
    public static ShardName compose(String name, int version) {
        return new ShardName(name, ALL, version, null);
    }

    public static ShardName compose(String name, String shardKey) {
        return compose(name, shardKey, null, 1);
    }

    public static ShardName compose(String name, String shardKey, String tenantId) {
        return compose(name, shardKey, tenantId, 1);
    }

    /** A name from its parts. A null or empty shard key is {@link #ALL}; a null or empty tenant is the store-wide shard. */
    public static ShardName compose(String name, String shardKey, String tenantId, int version) {
        return new ShardName(name, shardKey == null || shardKey.isEmpty() ? ALL : shardKey, version, tenantId);
    }

    /** The store-wide high-water row, {@code HighWaterMark}. */
    public static ShardName highWaterMarkFor() {
        return highWaterMarkFor(null);
    }

    /**
     * The high-water row of one tenant, {@code HighWaterMark:{tenant}}, which a store with per-tenant event
     * partitions writes; a null or empty tenant is the store-wide row. It round-trips through {@link #tryParse}.
     */
    public static ShardName highWaterMarkFor(String tenantId) {
        return new ShardName(ShardState.HIGH_WATER_MARK, ALL, 1, tenantId);
    }

    /**
     * True when this name is a high-water row, the store's or a tenant's, and not a projection or subscription
     * shard. A reader of the progression table leaves these out.
     */
    public boolean isHighWaterMark() {
        return name.equals(ShardState.HIGH_WATER_MARK);
    }

    /**
     * Read an {@link #identity()} back: JasperFx's {@code ShardName.TryParse}. Every form {@link #compose} writes is
     * understood: {@code Name:ShardKey}, {@code Name:ShardKey:Tenant}, {@code Name:V{n}:ShardKey} and
     * {@code Name:V{n}:ShardKey:Tenant}. A second segment of {@code V} and digits is a version; otherwise the last
     * of three segments is the tenant. The high-water rows are {@code HighWaterMark} and
     * {@code HighWaterMark:{tenant}}, and any other text that starts with {@code HighWaterMark:} is refused, because
     * the name would not write the same identity back.
     *
     * @return the name, or null where .NET's method returns false: for null, the empty text and a text of another
     *     shape
     */
    public static ShardName tryParse(String text) {
        if (text == null || text.isEmpty()) return null;
        if (text.equals(ShardState.HIGH_WATER_MARK)) return new ShardName(ShardState.HIGH_WATER_MARK);

        int c1 = text.indexOf(':');
        if (c1 < 0) return null;
        int c2 = text.indexOf(':', c1 + 1);
        int c3 = c2 < 0 ? -1 : text.indexOf(':', c2 + 1);
        if (c3 >= 0 && text.indexOf(':', c3 + 1) >= 0) return null; // five segments or more

        if (c1 == ShardState.HIGH_WATER_MARK.length() && text.startsWith(ShardState.HIGH_WATER_MARK)) {
            if (c2 >= 0 || c1 == text.length() - 1) return null;
            return highWaterMarkFor(text.substring(c1 + 1));
        }

        int segments = c2 < 0 ? 2 : c3 < 0 ? 3 : 4;
        switch (segments) {
            case 2:
                return new ShardName(text.substring(0, c1), text.substring(c1 + 1), 1, null);
            case 3: {
                long version = parseVersion(text, c1 + 1, c2);
                if (version >= 0) return new ShardName(text.substring(0, c1), text.substring(c2 + 1), (int) version, null);
                return new ShardName(text.substring(0, c1), text.substring(c1 + 1, c2), 1, text.substring(c2 + 1));
            }
            default: {
                long version = parseVersion(text, c1 + 1, c2);
                if (version < 0) return null;
                return new ShardName(text.substring(0, c1), text.substring(c2 + 1, c3), (int) version, text.substring(c3 + 1));
            }
        }
    }

    /**
     * The version in a {@code V{number}} segment, or -1 when the segment is not one. The number is read as .NET's
     * {@code uint.TryParse} reads it: digits, with white space allowed around them and a sign in front ({@code +},
     * or {@code -} before zero). The one difference is the range: a number above the largest {@code int} is a
     * version in .NET and is not one here, so the segment is then read as a shard key, as any other text is.
     */
    private static long parseVersion(String text, int from, int to) {
        if (to - from < 2 || text.charAt(from) != 'V') return -1;
        int i = from + 1;
        while (i < to && isNumberWhiteSpace(text.charAt(i))) i++;
        boolean negative = false;
        if (i < to && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
            negative = text.charAt(i) == '-';
            i++;
        }
        int digits = i;
        long value = 0;
        while (i < to && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
            value = value * 10 + (text.charAt(i) - '0');
            if (value > Integer.MAX_VALUE) return -1;
            i++;
        }
        if (i == digits) return -1;
        while (i < to && isNumberWhiteSpace(text.charAt(i))) i++;
        if (i != to || (negative && value != 0)) return -1;
        return value;
    }

    private static boolean isNumberWhiteSpace(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    /** The projection or subscription this shard belongs to. */
    public String name() {
        return name;
    }

    /** The shard within the projection; {@link #ALL} when the projection has one shard. */
    public String shardKey() {
        return shardKey;
    }

    /** The projection's version, 1 unless it was set. */
    public int version() {
        return version;
    }

    /** The tenant this shard is bound to, or null for the store-wide shard. */
    public String tenantId() {
        return tenantId;
    }

    /** The one text that names this shard in an application, and the key of its progression row. */
    public String identity() {
        return identity;
    }

    /** The database this shard runs against; {@code database://default} until {@link #cloneForDatabase} says otherwise. */
    public URI database() {
        return database;
    }

    /** {@code name/shardkey}, with {@code /v{n}} from version 2 on and the tenant last, in lower case. Built at first use. */
    public String relativeUrl() {
        String url = relativeUrl;
        if (url == null) {
            String suffix = tenantId == null ? "" : "/" + tenantId;
            url = (version > 1 ? name + "/" + shardKey + "/v" + version + suffix : name + "/" + shardKey + suffix)
                    .toLowerCase(Locale.ROOT);
            relativeUrl = url;
        }
        return url;
    }

    /** The same shard in another database. */
    public ShardName cloneForDatabase(URI database) {
        ShardName clone = new ShardName(name, shardKey, version, tenantId);
        clone.database = Objects.requireNonNull(database, "database");
        return clone;
    }

    /** The same shard bound to {@code tenantId}; null or empty gives the store-wide shard. */
    public ShardName forTenant(String tenantId) {
        ShardName bound = new ShardName(name, shardKey, version, tenantId);
        bound.database = database;
        return bound;
    }

    /**
     * For a member of a composite projection, the stage it runs in, from 1; null for any other shard. It is not
     * part of the {@link #identity()}, so the progression row's key does not change.
     */
    public Integer stageNumber() {
        return stageNumber;
    }

    /** For a member of a composite projection, the composite's name; null for any other shard. */
    public String compositeParentName() {
        return compositeParentName;
    }

    /** Say which composite and which of its stages this shard runs in. Returns this name. */
    public ShardName forCompositeStage(int stageNumber, String compositeParentName) {
        this.stageNumber = stageNumber;
        this.compositeParentName = compositeParentName;
        return this;
    }

    @Override
    public String toString() {
        return "Identity: " + identity;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || (other instanceof ShardName that && identity.equals(that.identity));
    }

    @Override
    public int hashCode() {
        return identity.hashCode();
    }
}
