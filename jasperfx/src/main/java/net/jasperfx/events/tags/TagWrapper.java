package net.jasperfx.events.tags;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * How a tag type wraps its one value: what .NET's {@code ValueTypeInfo} finds. A wrapper is a record with one
 * component or a class with exactly one instance field, which a Kotlin {@code value class} is too. What the value may
 * be is the tag table's to decide, so {@link #simpleType} can be any type.
 *
 * @param simpleType what is wrapped, boxed
 * @param member the wrapped member's name
 * @param unwrap reads the value
 * @param wrap builds the tag from the value, or null when the type has no constructor that takes it alone
 */
record TagWrapper(Class<?> simpleType, String member, Function<Object, Object> unwrap, Function<Object, Object> wrap) {
    /** How {@code type} wraps one value, or null when it does not. */
    static TagWrapper of(Class<?> type) {
        if (type.isPrimitive() || type.isArray() || type.isEnum() || type.isInterface()
            || type.getPackageName().startsWith("java.")) return null;

        if (type.isRecord()) {
            var components = type.getRecordComponents();
            if (components.length != 1) return null;
            var accessor = components[0].getAccessor();
            if (!accessor.trySetAccessible()) return null;
            return new TagWrapper(box(components[0].getType()), components[0].getName(),
                tag -> read(type, () -> accessor.invoke(tag)), wrapping(type, components[0].getType()));
        }

        var fields = instanceFields(type);
        if (fields.size() != 1) return null;
        var field = fields.get(0);
        if (!field.trySetAccessible()) return null;
        return new TagWrapper(box(field.getType()), field.getName(), tag -> read(type, () -> field.get(tag)),
            wrapping(type, field.getType()));
    }

    static Class<?> box(Class<?> type) {
        if (!type.isPrimitive()) return type;
        return java.lang.invoke.MethodType.methodType(type).wrap().returnType();
    }

    private static List<Field> instanceFields(Class<?> type) {
        var fields = new ArrayList<Field>();
        for (var current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (var field : current.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) fields.add(field);
            }
        }
        return fields;
    }

    private static Function<Object, Object> wrapping(Class<?> type, Class<?> simpleType) {
        if (Modifier.isAbstract(type.getModifiers())) return null;
        Constructor<?> constructor;
        try {
            constructor = type.getDeclaredConstructor(simpleType);
        } catch (NoSuchMethodException e) {
            return null;
        }
        if (!constructor.trySetAccessible()) return null;
        return value -> read(type, () -> constructor.newInstance(value));
    }

    private interface Reflective {
        Object run() throws ReflectiveOperationException;
    }

    private static Object read(Class<?> type, Reflective action) {
        try {
            return action.run();
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException thrown) throw thrown;
            throw new IllegalStateException("Could not read or build a " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read or build a " + type.getName(), e);
        }
    }
}
