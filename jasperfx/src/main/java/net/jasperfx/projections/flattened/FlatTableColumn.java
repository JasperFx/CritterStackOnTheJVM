package net.jasperfx.projections.flattened;

import java.util.Objects;

/**
 * One column of a flat table as the projection declares it: its name, the JVM type of the values written to it,
 * whether it is the primary key and whether it takes nulls. The store decides the column's database type from
 * the value type.
 */
public final class FlatTableColumn {
    private final String name;
    private final Class<?> valueType;
    private boolean primaryKey;
    private boolean allowNulls = true;

    FlatTableColumn(String name, Class<?> valueType) {
        this.name = Objects.requireNonNull(name, "name");
        this.valueType = Objects.requireNonNull(valueType, "valueType");
    }

    public String name() { return name; }

    /** The JVM type of the values of this column; a primitive type for a member declared as one. */
    public Class<?> valueType() { return valueType; }

    public boolean isPrimaryKey() { return primaryKey; }

    /** Makes this column the table's primary key. A flat table has exactly one. */
    public FlatTableColumn asPrimaryKey() {
        primaryKey = true;
        allowNulls = false;
        return this;
    }

    public boolean allowsNulls() { return allowNulls; }

    /** The column refuses nulls. An event that maps only some of the table's columns then only updates a row. */
    public FlatTableColumn notNull() {
        allowNulls = false;
        return this;
    }

    public FlatTableColumn allowNulls() {
        if (primaryKey) throw new IllegalStateException("The primary key column '" + name + "' cannot take nulls");
        allowNulls = true;
        return this;
    }

    @Override
    public String toString() {
        return name + " (" + valueType.getSimpleName() + ")" + (primaryKey ? " primary key" : "");
    }
}
