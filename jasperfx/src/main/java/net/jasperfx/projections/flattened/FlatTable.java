package net.jasperfx.projections.flattened;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * The table a flat table projection writes, as a declaration: a schema, a name and columns. It is data for the
 * store, which builds the table and the functions from it; nothing here is SQL.
 */
public final class FlatTable {
    private final String name;
    private final List<FlatTableColumn> columns = new ArrayList<>();
    private String schema;

    FlatTable(String schema, String name) {
        this.schema = Objects.requireNonNull(schema, "schema");
        this.name = Objects.requireNonNull(name, "name");
    }

    public String schema() { return schema; }

    public String name() { return name; }

    /** {@code <schema>.<name>}, as declared and not quoted: a name for a message or a clean-up, not for SQL. */
    public String qualifiedName() { return schema + "." + name; }

    /** Moves the table to another schema, as a store does for a projection that follows one of its schemas. */
    public void moveToSchema(String schema) {
        this.schema = Objects.requireNonNull(schema, "schema");
    }

    /** The columns in the order they were declared. */
    public List<FlatTableColumn> columns() { return Collections.unmodifiableList(columns); }

    /** The column of that name, whatever the case of its letters, or null. */
    public FlatTableColumn columnFor(String columnName) {
        for (var column : columns) {
            if (column.name().equalsIgnoreCase(columnName)) return column;
        }
        return null;
    }

    /**
     * Declares a column for values of a JVM type.
     *
     * @throws IllegalArgumentException when the table already has a column of that name
     */
    public FlatTableColumn addColumn(String columnName, Class<?> valueType) {
        if (columnFor(columnName) != null) {
            throw new IllegalArgumentException("Table " + qualifiedName() + " already has a column '" + columnName + "'");
        }
        var column = new FlatTableColumn(columnName, valueType);
        columns.add(column);
        return column;
    }

    /** The names of the primary key columns, in the order they were declared. */
    public List<String> primaryKeyColumns() {
        var names = new ArrayList<String>();
        for (var column : columns) {
            if (column.isPrimaryKey()) names.add(column.name());
        }
        return names;
    }

    @Override
    public String toString() { return qualifiedName(); }
}
