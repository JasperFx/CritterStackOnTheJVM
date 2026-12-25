package m;
import q.*;
import java.util.List;
public final class Target_ {
    public static final ComparablePath<Target, Integer> number = new ComparablePath<>(List.of("number"));
    public static final StringPath<Target> name = new StringPath<>(List.of("name"));
    public static final InnerPath<Target> inner = new InnerPath<>(List.of("inner"));
    public static final CollectionPath<Target, Child> children = new CollectionPath<>(List.of("children"));
    public static final CollectionPath<Target, String> tags = new CollectionPath<>(List.of("tags"));
    public static final class InnerPath<R> extends MemberPath<R, Inner> {
        public final ComparablePath<R, Integer> number;
        public final StringPath<R> name;
        public InnerPath(List<String> names) {
            super(names, "object");
            number = new ComparablePath<>(plus(names, "number"));
            name = new StringPath<>(plus(names, "name"));
        }
    }
    public static final class Child_ {
        public static final ComparablePath<Child, Integer> number = new ComparablePath<>(List.of("number"));
        public static final StringPath<Child> name = new StringPath<>(List.of("name"));
    }
    static List<String> plus(List<String> names, String name) { var all = new java.util.ArrayList<>(names); all.add(name); return all; }
}
