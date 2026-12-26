package net.jasperfx.projections.flattened;

import java.util.Objects;
import java.util.function.Function;

/**
 * What one event type does to one column of a flat table. Marten's {@code IColumnMap}, as data: the store writes
 * the function that carries these out.
 */
public sealed interface ColumnMap {
    String columnName();

    /** Whether the write takes a value from the event, which is then a parameter of the function. */
    boolean requiresInput();

    /** How a value read from the event changes its column. Marten's {@code ColumnMapType}. */
    enum Kind {
        /** The column takes the value. */
        VALUE,
        /** The value is added to the column. */
        INCREMENT,
        /** The value is subtracted from the column; a new row starts at its negative. */
        DECREMENT
    }

    /** A value read from the event: set, added or subtracted. Marten's {@code MemberMap}. */
    record Member(String columnName, Kind kind, Class<?> valueType, Function<Object, Object> value) implements ColumnMap {
        public Member {
            Objects.requireNonNull(columnName, "columnName");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(valueType, "valueType");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public boolean requiresInput() { return true; }

        /** The event's value for the column; null when the member, or one on the way to it, is null. */
        public Object valueOf(Object eventData) { return value.apply(eventData); }
    }

    /** The column goes up by one; a new row starts at 1. Marten's {@code IncrementMap}. */
    record Increment(String columnName) implements ColumnMap {
        @Override
        public boolean requiresInput() { return false; }
    }

    /** The column goes down by one; a new row starts at 0, as in Marten. Marten's {@code DecrementMap}. */
    record Decrement(String columnName) implements ColumnMap {
        @Override
        public boolean requiresInput() { return false; }
    }

    /** The column takes a text written in the projection. Marten's {@code SetStringValueMap}. */
    record SetString(String columnName, String value) implements ColumnMap {
        @Override
        public boolean requiresInput() { return false; }
    }

    /** The column takes a number written in the projection. Marten's {@code SetIntValueMap}. */
    record SetInt(String columnName, int value) implements ColumnMap {
        @Override
        public boolean requiresInput() { return false; }
    }
}
