package net.jasperfx.projections.flattened;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * A member of an event class named by a path of declared names ({@code "amount"}, {@code "address.city"}), the
 * JVM form of the member expression Marten takes. The members are found once, when the path is declared: a
 * record component, a method of that name with no parameter, a getter ({@code getX}, or {@code isX} for a
 * boolean) or a field, in that order. Reading a path whose member on the way is null gives null.
 */
final class MemberPath {
    private final List<String> names;
    private final List<Function<Object, Object>> readers;
    private final Class<?> valueType;

    private MemberPath(List<String> names, List<Function<Object, Object>> readers, Class<?> valueType) {
        this.names = List.copyOf(names);
        this.readers = List.copyOf(readers);
        this.valueType = valueType;
    }

    static MemberPath resolve(Class<?> root, String path) {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("A member path cannot be empty");

        var names = new ArrayList<String>();
        var readers = new ArrayList<Function<Object, Object>>();
        var current = root;
        for (var name : path.split("\\.", -1)) {
            var member = find(current, name);
            if (member == null) {
                throw new IllegalArgumentException(
                    current.getName() + " has no member '" + name + "' (member path '" + path + "' of " + root.getName() + ")");
            }
            names.add(name);
            readers.add(member.reader);
            current = member.type;
        }
        return new MemberPath(names, readers, current);
    }

    List<String> names() { return names; }

    Class<?> valueType() { return valueType; }

    Object read(Object root) {
        var value = root;
        for (var reader : readers) {
            if (value == null) return null;
            value = reader.apply(value);
        }
        return value;
    }

    private record Member(Class<?> type, Function<Object, Object> reader) {
    }

    private static Member find(Class<?> type, String name) {
        if (name.isEmpty()) return null;

        if (type.isRecord()) {
            for (var component : type.getRecordComponents()) {
                if (component.getName().equals(name)) return method(component.getAccessor());
            }
        }

        var capitalized = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        var method = getter(type, name);
        if (method == null) method = getter(type, "get" + capitalized);
        if (method == null) {
            method = getter(type, "is" + capitalized);
            if (method != null && method.getReturnType() != boolean.class && method.getReturnType() != Boolean.class) method = null;
        }
        if (method != null) return method(method);

        for (var declaring = type; declaring != null && declaring != Object.class; declaring = declaring.getSuperclass()) {
            for (var field : declaring.getDeclaredFields()) {
                if (field.getName().equals(name) && !Modifier.isStatic(field.getModifiers())) return field(field);
            }
        }
        return null;
    }

    private static Method getter(Class<?> type, String name) {
        try {
            var method = type.getMethod(name);
            return method.getReturnType() == void.class || Modifier.isStatic(method.getModifiers()) ? null : method;
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static Member method(Method method) {
        method.trySetAccessible();
        return new Member(method.getReturnType(), target -> {
            try {
                return method.invoke(target);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException runtime) throw runtime;
                if (e.getCause() instanceof Error error) throw error;
                throw new IllegalStateException(e.getCause());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static Member field(Field field) {
        if (!field.trySetAccessible()) return null;
        return new Member(field.getType(), target -> {
            try {
                return field.get(target);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        });
    }
}
