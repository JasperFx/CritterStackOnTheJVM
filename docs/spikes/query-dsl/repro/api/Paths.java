package q;

import java.io.Serializable;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;

/** Java front door: method references, read through SerializedLambda. */
public final class Paths {
    public interface Getter<T, V> extends Serializable { V get(T instance); }

    public static String memberOf(Serializable lambda) {
        try {
            Method writeReplace = lambda.getClass().getDeclaredMethod("writeReplace");
            writeReplace.setAccessible(true);
            SerializedLambda s = (SerializedLambda) writeReplace.invoke(lambda);
            String name = s.getImplMethodName();
            if (name.startsWith("lambda$")) return "NOT-A-METHOD-REFERENCE(" + name + ")";
            String owner = s.getImplClass().substring(s.getImplClass().lastIndexOf('/') + 1);
            return owner + "#" + name;
        } catch (ReflectiveOperationException e) {
            return "UNREADABLE(" + e + ")";
        }
    }

    // one factory, one path class
    public static <T, V> JPath<T, V> path(Getter<T, V> getter) { return new JPath<>(List.of(memberOf(getter))); }

    // a factory per kind, overloaded by the getter's return type
    public interface StringGetter<T> extends Serializable { String get(T instance); }
    public interface ComparableGetter<T, V extends Comparable<? super V>> extends Serializable { V get(T instance); }
    public interface CollectionGetter<T, E> extends Serializable { Collection<E> get(T instance); }
    public static <T> StringPath<T> typed(StringGetter<T> getter) { return new StringPath<>(List.of(memberOf(getter))); }
    public static <T, V extends Comparable<V>> ComparablePath<T, V> typed(ComparableGetter<T, V> getter) { return new ComparablePath<>(List.of(memberOf(getter))); }
    public static <T, E> CollectionPath<T, E> typed(CollectionGetter<T, E> getter) { return new CollectionPath<>(List.of(memberOf(getter))); }
    public static <T, V> ObjectPath<T, V> typed(Getter<T, V> getter) { return new ObjectPath<>(List.of(memberOf(getter))); }

    /** A nested object: its members are reached with then(), each overload answering the path class of the member's type. */
    public static final class ObjectPath<T, V> extends MemberPath<T, V> {
        public ObjectPath(List<String> names) { super(names, "object"); }
        private List<String> plus(Serializable next) { var all = new java.util.ArrayList<>(getNames()); all.add(memberOf(next)); return all; }
        public StringPath<T> then(StringGetter<V> next) { return new StringPath<>(plus(next)); }
        public <N extends Comparable<N>> ComparablePath<T, N> then(ComparableGetter<V, N> next) { return new ComparablePath<>(plus(next)); }
        public <E> CollectionPath<T, E> then(CollectionGetter<V, E> next) { return new CollectionPath<>(plus(next)); }
        public <N> ObjectPath<T, N> then(Getter<V, N> next) { return new ObjectPath<>(plus(next)); }
    }

    // a factory per kind, by name
    public static <T> StringPath<T> string(StringGetter<T> getter) { return new StringPath<>(List.of(memberOf(getter))); }
    public static <T, V extends Comparable<V>> ComparablePath<T, V> number(ComparableGetter<T, V> getter) { return new ComparablePath<>(List.of(memberOf(getter))); }
    public static <T, E> CollectionPath<T, E> items(CollectionGetter<T, E> getter) { return new CollectionPath<>(List.of(memberOf(getter))); }

    public static <T, E> Filter<T> any(Getter<T, ? extends Iterable<E>> collection, Filter<E> filter) {
        return new CollectionPath<T, E>(List.of(memberOf(collection))).any(filter);
    }

    /** One path class for Java with every operator as a member: nothing but the value type is checked by javac. */
    public static final class JPath<T, V> extends MemberPath<T, V> {
        public JPath(List<String> names) { super(names, "jpath"); }
        public <N> JPath<T, N> then(Getter<V, N> next) {
            var all = new java.util.ArrayList<>(getNames()); all.add(memberOf(next)); return new JPath<>(all);
        }
        public Filter<T> gt(V value) { return new Filter<>(getText() + " > " + ApiKt.show(value)); }
        public Filter<T> startsWith(String value) { return new Filter<>(getText() + " like " + value + "%"); }
        public <E> Filter<T> anyOf(Filter<E> filter) { return new Filter<>("any(" + getText() + ": " + filter + ")"); }
    }
}
