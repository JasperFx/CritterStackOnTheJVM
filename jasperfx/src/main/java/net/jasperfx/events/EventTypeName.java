package net.jasperfx.events;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The alias an event type is stored under (the {@code type} column), instead of one derived from its class name. Use
 * it to keep the alias stable when the class is renamed or moved, or to match the alias an existing .NET Marten store
 * already wrote. {@link EventRegistry#mapEventType} does the same without touching the class.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface EventTypeName {
    String value();
}
