package net.jasperfx.events.tags;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import net.jasperfx.events.DcbTag;

/** The {@link DcbTag} members of event types: JasperFx's {@code DcbTagMembers}, read by reflection once per class. */
public final class DcbTagMembers {
    // shared-state: derived from the event class alone, so the same for every store; a ClassValue is collected with its class
    private static final ClassValue<List<DcbTagMember>> MEMBERS = new ClassValue<>() {
        @Override
        protected List<DcbTagMember> computeValue(Class<?> type) { return resolve(type); }
    };

    private DcbTagMembers() {}

    /** One tagged member. */
    public static final class DcbTagMember {
        private final Class<?> declaringType;
        private final String memberName;
        private final Class<?> tagType;
        private final Function<Object, Object> reader;

        DcbTagMember(Class<?> declaringType, String memberName, Class<?> tagType, Function<Object, Object> reader) {
            this.declaringType = declaringType;
            this.memberName = memberName;
            this.tagType = tagType;
            this.reader = reader;
        }

        public Class<?> declaringType() { return declaringType; }

        public String memberName() { return memberName; }

        /** The type of tag it adds. */
        public Class<?> tagType() { return tagType; }

        /** The tag the member of this event is, or null. */
        public Object read(Object eventData) { return reader.apply(eventData); }

        @Override
        public String toString() { return declaringType.getName() + "." + memberName + " (" + tagType.getSimpleName() + ")"; }
    }

    /**
     * The tagged members of an event type in the order they are declared, those of a base class first.
     *
     * @throws IllegalStateException when a tagged member cannot be read
     */
    public static List<DcbTagMember> of(Class<?> eventType) {
        return MEMBERS.get(Objects.requireNonNull(eventType, "eventType"));
    }

    /** The tag types of the members, each once. */
    public static List<Class<?>> tagTypesOf(Class<?> eventType) {
        var types = new ArrayList<Class<?>>();
        for (var member : of(eventType)) if (!types.contains(member.tagType())) types.add(member.tagType());
        return types;
    }

    private static List<DcbTagMember> resolve(Class<?> eventType) {
        var chain = new ArrayList<Class<?>>();
        for (var type = eventType; type != null && type != Object.class; type = type.getSuperclass()) chain.add(type);
        Collections.reverse(chain);

        var members = new ArrayList<DcbTagMember>();
        for (var type : chain) {
            if (type.isPrimitive() || type.isArray() || type.getPackageName().startsWith("java.")) continue;
            // A record component's annotation is on the component's field too, and a Kotlin property's on its backing field
            var names = new ArrayList<String>();
            for (var field : type.getDeclaredFields()) {
                var tag = field.getAnnotation(DcbTag.class);
                if (tag == null) continue;
                if (Modifier.isStatic(field.getModifiers())) throw invalid(type, field, "is static");
                open(type, field, field);
                names.add(field.getName());
                members.add(member(type, field.getName(), field.getType(), tag, data -> invoke(type, field.getName(), () -> field.get(data))));
            }
            for (var method : type.getDeclaredMethods()) {
                var tag = method.getAnnotation(DcbTag.class);
                if (tag == null || method.isSynthetic()) continue;
                var name = propertyName(method);
                if (names.contains(name) || names.contains(method.getName())) continue;
                if (Modifier.isStatic(method.getModifiers())) throw invalid(type, method, "is static");
                if (method.getParameterCount() > 0 || method.getReturnType() == void.class) {
                    throw invalid(type, method, "takes a parameter, or returns nothing");
                }
                open(type, method, method);
                members.add(member(type, name, method.getReturnType(), tag, data -> invoke(type, name, () -> method.invoke(data))));
            }
        }
        return List.copyOf(members);
    }

    private static DcbTagMember member(Class<?> type, String name, Class<?> declared, DcbTag tag, Function<Object, Object> read) {
        var declaredType = TagWrapper.box(declared);
        var tagType = tag.value() == void.class ? declaredType : TagWrapper.box(tag.value());
        if (tagType == declaredType) return new DcbTagMember(type, name, tagType, read);

        // The member holds what the tag type wraps: a Kotlin value class is erased to it
        var wrapper = TagWrapper.of(tagType);
        if (wrapper == null || wrapper.wrap() == null || wrapper.simpleType() != declaredType) {
            throw new IllegalStateException("@DcbTag on " + type.getName() + "." + name + " cannot be read: it names the tag type "
                + tagType.getName() + ", which does not wrap a " + declaredType.getName() + ", the type of the member.");
        }
        return new DcbTagMember(type, name, tagType, data -> {
            var value = read.apply(data);
            return value == null ? null : wrapper.wrap().apply(value);
        });
    }

    /** {@code getStudent} is the property {@code student}, whose field a Kotlin annotation is on. */
    private static String propertyName(Method method) {
        var name = method.getName();
        if (name.length() > 3 && name.startsWith("get") && Character.isUpperCase(name.charAt(3))) {
            return Character.toLowerCase(name.charAt(3)) + name.substring(4);
        }
        return name;
    }

    private static void open(Class<?> type, AccessibleObject accessible, Member member) {
        if (!accessible.trySetAccessible()) throw invalid(type, member, "is not open to reflection");
    }

    private static IllegalStateException invalid(Class<?> type, Member member, String problem) {
        return new IllegalStateException("@DcbTag on " + type.getName() + "." + member.getName() + " cannot be read: the member " + problem
            + ". A DCB tag is read from a record component, an instance field or an instance method with no parameters.");
    }

    private interface Reflective {
        Object run() throws ReflectiveOperationException;
    }

    private static Object invoke(Class<?> type, String name, Reflective action) {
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
