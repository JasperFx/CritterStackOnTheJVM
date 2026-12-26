package net.jasperfx.projections.flattened;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * What one event does to a flat table, as data a store turns into one statement of its unit of work. Every
 * value is for a bound parameter.
 */
public sealed interface FlatTableStatement {
    /**
     * A call of the event type's function in the table's schema: the primary key first, then the value of each
     * column map that takes one, in the order the maps were declared. A value may be null.
     */
    record Upsert(String functionName, List<Object> parameterValues) implements FlatTableStatement {
        public Upsert {
            Objects.requireNonNull(functionName, "functionName");
            parameterValues = Collections.unmodifiableList(new ArrayList<>(parameterValues));
        }
    }

    /** The row whose primary key column holds the value is deleted. */
    record Delete(String primaryKeyColumn, Object primaryKeyValue) implements FlatTableStatement {
        public Delete {
            Objects.requireNonNull(primaryKeyColumn, "primaryKeyColumn");
        }
    }
}
