package net.jasperfx.events.tags;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import net.jasperfx.events.EventTag;

/**
 * The tags of an event from the members of its data, for an event appended through a boundary with no tag of its own:
 * JasperFx's {@code EventTagInference}. A registered tag type is inferred when exactly one public member of the event
 * type is declared as it and holds a value.
 *
 * <p>A public member is a record component, a public field, a {@code getX()} method, or a method with no parameters
 * named as a field of the class. A Kotlin {@code value class} member is erased to what it wraps, so its tag cannot be
 * inferred: annotate it with {@link net.jasperfx.events.DcbTag}, which names the type.
 */
public final class EventTagInference {
    // shared-state: derived from the event class alone, so the same for every store; a ClassValue is collected with its class
    private static final ClassValue<Map<Class<?>, Function<Object, Object>>> MEMBERS = new ClassValue<>() {
        @Override
        protected Map<Class<?>, Function<Object, Object>> computeValue(Class<?> type) { return resolve(type); }
    };

    private EventTagInference() {}

    /** The tags inferred, one at most of each registered type and in the order the types are registered. */
    public static List<EventTag> inferTags(Object eventData, List<TagTypeRegistration> registeredTagTypes) {
        var members = MEMBERS.get(Objects.requireNonNull(eventData, "eventData").getClass());
        var tags = new ArrayList<EventTag>();
        for (var registration : registeredTagTypes) {
            var member = members.get(registration.tagType());
            if (member == null) continue;
            var tag = member.apply(eventData);
            if (tag != null) tags.add(new EventTag(registration.tagType(), tag));
        }
        return tags;
    }

    /** The members that are the only one of their type. */
    private static Map<Class<?>, Function<Object, Object>> resolve(Class<?> type) {
        var members = type.isRecord() ? componentsOf(type) : propertiesOf(type);
        var single = new HashMap<Class<?>, Function<Object, Object>>();
        var counts = new HashMap<Class<?>, Integer>();
        for (var member : members.values()) {
            var memberType = TagWrapper.box(member.type());
            single.put(memberType, member.read());
            counts.merge(memberType, 1, Integer::sum);
        }
        single.keySet().removeIf(memberType -> counts.get(memberType) != 1);
        return Map.copyOf(single);
    }

    private record Member(Class<?> type, Function<Object, Object> read) {}

    private static Map<String, Member> componentsOf(Class<?> type) {
        var members = new LinkedHashMap<String, Member>();
        for (var component : type.getRecordComponents()) {
            var accessor = component.getAccessor();
            if (accessor.trySetAccessible()) members.put(component.getName(), member(type, accessor));
        }
        return members;
    }

    private static Map<String, Member> propertiesOf(Class<?> type) {
        var members = new LinkedHashMap<String, Member>();
        for (var field : type.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) || !open(field)) continue;
            members.put(field.getName(), new Member(field.getType(), data -> read(type, field.getName(), () -> field.get(data))));
        }
        for (var method : type.getMethods()) {
            if (Modifier.isStatic(method.getModifiers()) || method.isSynthetic() || method.isBridge() || method.getParameterCount() > 0
                || method.getReturnType() == void.class || method.getDeclaringClass() == Object.class) continue;
            var name = propertyName(type, method);
            if (name == null || members.containsKey(name) || !open(method)) continue;
            members.put(name, member(type, method));
        }
        return members;
    }

    private static Member member(Class<?> type, Method method) {
        return new Member(method.getReturnType(), data -> read(type, method.getName(), () -> method.invoke(data)));
    }

    /** {@code getStudent} is {@code student}, and so is {@code student()} beside a field of that name. */
    private static String propertyName(Class<?> type, Method method) {
        var name = method.getName();
        if (name.length() > 3 && name.startsWith("get") && Character.isUpperCase(name.charAt(3))) {
            return Character.toLowerCase(name.charAt(3)) + name.substring(4);
        }
        for (var current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (var field : current.getDeclaredFields()) if (field.getName().equals(name)) return name;
        }
        return null;
    }

    private static boolean open(AccessibleObject member) { return member.trySetAccessible(); }

    private interface Reflective {
        Object run() throws ReflectiveOperationException;
    }

    private static Object read(Class<?> type, String name, Reflective action) {
        try {
            return action.run();
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException thrown) throw thrown;
            throw new IllegalStateException("Could not read " + type.getName() + "." + name, e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read " + type.getName() + "." + name, e);
        }
    }
}
