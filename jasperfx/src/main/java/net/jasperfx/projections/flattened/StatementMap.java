package net.jasperfx.projections.flattened;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StreamIdentity;

/**
 * What one event type writes to a flat table: a list of column maps, each declaring its column on the table if
 * the table has none of that name. Marten's {@code StatementMap<T>}.
 *
 * <p>Where Marten takes a member expression, a call here takes a path of the names the event class declares
 * ({@code map("amount")}, {@code map("address.city")}), found by reflection when it is declared and refused
 * then if the class has no such member, or the column's name with the value's type and a function
 * ({@code map("amount", BigDecimal.class, OrderPlaced::amount)}), which reads nothing by reflection. A column
 * named by a path is Marten's name for the same member: {@link FlatTableNames#columnNameFor}.
 *
 * <p>Marten's {@code Increment} and {@code Decrement} each have a form that takes a member and one that takes a
 * column name and counts by one. A path and a column name are both a string here, so the form that reads a
 * value is {@code incrementBy} / {@code decrementBy} and the one that counts by one {@code increment} /
 * {@code decrement}.
 */
public final class StatementMap<T> implements FlatTableEventHandler {
    private final FlatTableProjection parent;
    private final Class<T> eventType;
    private final Function<Object, Object> primaryKey;
    private final List<ColumnMap> columnMaps = new ArrayList<>();

    /** A map for an event type whose row is its stream: the primary key is the stream's id or key. */
    public StatementMap(FlatTableProjection parent, Class<T> eventType) {
        this(parent, eventType, (Function<Object, Object>) null);
    }

    /** A map for an event type whose row is named by a member of the event. */
    public StatementMap(FlatTableProjection parent, Class<T> eventType, String primaryKeyMemberPath) {
        this(parent, eventType, MemberPath.resolve(eventType, primaryKeyMemberPath)::read);
    }

    StatementMap(FlatTableProjection parent, Class<T> eventType, Function<Object, Object> primaryKey) {
        this.parent = Objects.requireNonNull(parent, "parent");
        this.eventType = Objects.requireNonNull(eventType, "eventType");
        this.primaryKey = primaryKey;
    }

    @Override
    public Class<T> eventType() { return eventType; }

    @Override
    public boolean isStreamIdentified() { return primaryKey == null; }

    /** The column maps in the order they were declared. */
    public List<ColumnMap> columnMaps() { return Collections.unmodifiableList(columnMaps); }

    /**
     * The name of the function that writes this event type's values, in the table's schema: Marten's
     * {@code mt_upsert_<table>_<event>}.
     */
    public String functionName() {
        return FlatTableNames.upsertFunctionName(parent.table().name(), eventType);
    }

    /**
     * Whether this event type maps only some of the table's columns that are not the primary key. Its function
     * then only updates a row that is there, so it cannot make a row that breaks a not-null column it does not
     * write, as in Marten. Column names are compared without regard to case.
     */
    public boolean isPartialMapping() {
        var table = parent.table();
        for (var column : table.columns()) {
            if (column.isPrimaryKey()) continue;
            var mapped = false;
            for (var map : columnMaps) {
                if (map.columnName().equalsIgnoreCase(column.name())) {
                    mapped = true;
                    break;
                }
            }
            if (!mapped) return true;
        }
        return false;
    }

    // ---- a value of the event sets its column

    /** The member's value is written to the column Marten derives from the member's names. */
    public FlatTableColumn map(String memberPath) {
        return map(memberPath, null);
    }

    /** The member's value is written to the column; a null column name is the derived one. */
    public FlatTableColumn map(String memberPath, String columnName) {
        return addMember(ColumnMap.Kind.VALUE, memberPath, columnName);
    }

    /** The function's value is written to the column. Nothing is read by reflection. */
    public <V> FlatTableColumn map(String columnName, Class<V> valueType, Function<? super T, ? extends V> value) {
        return addMember(ColumnMap.Kind.VALUE, columnName, valueType, value);
    }

    // ---- a value of the event is added to its column

    /** The member's value is added to the column Marten derives from the member's names. */
    public FlatTableColumn incrementBy(String memberPath) {
        return incrementBy(memberPath, null);
    }

    public FlatTableColumn incrementBy(String memberPath, String columnName) {
        return addMember(ColumnMap.Kind.INCREMENT, memberPath, columnName);
    }

    public <V> FlatTableColumn incrementBy(String columnName, Class<V> valueType, Function<? super T, ? extends V> value) {
        return addMember(ColumnMap.Kind.INCREMENT, columnName, valueType, value);
    }

    /** The column goes up by one for each event of this type. */
    public FlatTableColumn increment(String columnName) {
        return add(new ColumnMap.Increment(columnName), int.class);
    }

    // ---- a value of the event is subtracted from its column

    /** The member's value is subtracted from the column Marten derives from the member's names. */
    public FlatTableColumn decrementBy(String memberPath) {
        return decrementBy(memberPath, null);
    }

    public FlatTableColumn decrementBy(String memberPath, String columnName) {
        return addMember(ColumnMap.Kind.DECREMENT, memberPath, columnName);
    }

    public <V> FlatTableColumn decrementBy(String columnName, Class<V> valueType, Function<? super T, ? extends V> value) {
        return addMember(ColumnMap.Kind.DECREMENT, columnName, valueType, value);
    }

    /** The column goes down by one for each event of this type. */
    public FlatTableColumn decrement(String columnName) {
        return add(new ColumnMap.Decrement(columnName), int.class);
    }

    // ---- the event type alone sets its column

    /** The column takes this text whenever an event of this type is written. */
    public FlatTableColumn setValue(String columnName, String value) {
        return add(new ColumnMap.SetString(columnName, Objects.requireNonNull(value, "value")), String.class);
    }

    /** The column takes this number whenever an event of this type is written. */
    public FlatTableColumn setValue(String columnName, int value) {
        return add(new ColumnMap.SetInt(columnName, value), int.class);
    }

    private FlatTableColumn addMember(ColumnMap.Kind kind, String memberPath, String columnName) {
        var path = MemberPath.resolve(eventType, memberPath);
        var column = columnName != null ? columnName : FlatTableNames.columnNameFor(path.names());
        return add(new ColumnMap.Member(column, kind, path.valueType(), path::read), path.valueType());
    }

    private <V> FlatTableColumn addMember(
        ColumnMap.Kind kind, String columnName, Class<V> valueType, Function<? super T, ? extends V> value) {
        Objects.requireNonNull(value, "value");
        return add(new ColumnMap.Member(columnName, kind, valueType, data -> value.apply(eventType.cast(data))), valueType);
    }

    private FlatTableColumn add(ColumnMap map, Class<?> valueType) {
        columnMaps.add(map);
        var column = parent.table().columnFor(map.columnName());
        return column != null ? column : parent.table().addColumn(map.columnName(), valueType);
    }

    /**
     * The values of one event for the function's parameters: the primary key, then the value of each column map
     * that takes one, in the order the maps were declared. A value is as the event holds it; the store turns an
     * enum or a wrapped identifier into what its column takes.
     */
    public List<Object> parameterValues(EventEnvelope<?> event, StreamIdentity streamIdentity) {
        var values = new ArrayList<>(columnMaps.size() + 1);
        values.add(FlatTableEventHandler.primaryKeyOf(event, streamIdentity, primaryKey));
        for (var map : columnMaps) {
            if (map instanceof ColumnMap.Member member) values.add(member.valueOf(event.data()));
        }
        return values;
    }

    @Override
    public FlatTableStatement statementFor(EventEnvelope<?> event, StreamIdentity streamIdentity) {
        return new FlatTableStatement.Upsert(functionName(), parameterValues(event, streamIdentity));
    }
}
