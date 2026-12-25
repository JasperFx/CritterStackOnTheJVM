# Query DSL spike findings (draft, handed over)

**Date:** 2026-12-25. **Issue:** [#28](https://github.com/JasperFx/CritterStackOnTheJVM/issues/28). **Plan node:**
`query-dsl-spike` of `jvm-marten`.

> **This is a draft and a hand-over, not a verdict.** The spike stopped after its first piece, the call-shape repro,
> and continues in another session. Nothing here is to be merged as a decision. No code of the store changed: this
> folder is a document and a throwaway repro, outside every Gradle module.

**Legend.** Everything is **measured** unless it is marked *(inferred)* or *(proposed)*. "Measured" here means
compiled and run by the repro in [`repro/`](repro), whose kept outputs are
[`repro/call-shapes.txt`](repro/call-shapes.txt) and [`repro/module-path.txt`](repro/module-path.txt).

**Tools.** JDK 25 (Temurin 25.0.5.1+2; `java` and `javac` 25.0.5.1). Kotlin 2.5.0: `kotlin-compiler-embeddable` 2.5.0
(`K2JVMCompiler`), the compiler this repository's build uses, with `kotlin-stdlib` 2.5.0. On the compiler's own class
path only: `kotlin-reflect` 1.6.10, `kotlin-script-runtime` 2.5.0, `kotlin-daemon-embeddable` 2.5.0, `annotations`
23.0.0, `kotlinx-coroutines-core-jvm` 1.8.0. The shapes are compiled with `-no-reflect` and run with
**no `kotlin-reflect` on the class path**. No Gradle, no KSP, no compiler plugin, no database. Read, never run:
Marten 10.7.0 (tag `V10.7.0`) and JasperFx 3.35.0 (tag `v3.35.0`).

## Where the spike stands

| Piece of the brief | State |
|---|---|
| Call shapes from Kotlin and from Java: what binds, what the compiler refuses | **Done.** 66 Kotlin and 58 Java shapes, below |
| Reading a Java method reference on the module path | **Done.** Below |
| What an IDE completes for each candidate | Not measured: no IDE was driven. The readings below are *(inferred)* from the types |
| A ported slice of Marten's member and filter model | Not started. Marten's source is read; notes below |
| Three canonical queries end to end, SQL and rows compared with Marten 10.7.0 through the interop console | Not started |
| Naming through `serializer.jsonNames(type)`, with a renamed and a nested member | Not started |
| Replace or sit beside the mapping's member naming (indexes, duplicated fields, metadata members) | A leaning only, *(proposed)*, below |
| The nine `Linq*Compliance` suites (210 facts) as a translation table | Not started: the suites are not read yet |
| Cost (JMH time and allocations against the raw-JDBC floor) | Not started; it waits for the lead's go-ahead by the brief |
| Go or reshape verdict | **None yet.** Nothing measured so far argues for a reshape |

## What the repro is

A stub API with no SQL in it: a `Filter<T>` that prints itself, a `MemberPath<T, V>` with typed sub-classes
(`ComparablePath`, `StringPath`, `CollectionPath`, `ObjectPath`), and three front doors onto them.

| Front door | Looks like | Where |
|---|---|---|
| Kotlin property references | `Target::inner / Inner::number gt 5` | extension functions on `KProperty1` in [`repro/api/Api.kt`](repro/api/Api.kt) |
| Java method references | `typed(JavaTarget::getInner).then(JavaInner::getNumber).gt(5)` | a `Serializable` getter read through `SerializedLambda`, [`repro/api/Paths.java`](repro/api/Paths.java) |
| A metamodel class | `Target_.inner.number.gt(5)` | written by hand in [`repro/model/Target_.java`](repro/model/Target_.java); nothing generates it |
| A string path, the escape hatch | `path(Target::class.java, "inner.number", Int::class.javaObjectType) gt 5` | `Api.kt` |

Each shape is one file with one expression (`repro/shapes/k/*.kt`, `repro/shapes/j/*.java`), compiled on its own, so
a refusal is that shape's and nobody else's. The model classes ([`repro/model/`](repro/model)) are a Kotlin class with
a value-class id, nullable members, an enum, nested objects, lists, an array and a set, a Kotlin sub-class, a Java
bean with a public field and a sub-class, and a Java record.

### Running it again

From `docs/spikes/query-dsl/repro`, with a JDK 25 on the `PATH` and this repository built once (any Gradle task puts
the Kotlin 2.5.0 compiler in Gradle's module cache, which is where the script takes it from):

```bash
./build.sh > out/call-shapes.txt && diff out/call-shapes.txt call-shapes.txt
```

```bash
./module-path.sh > out/module-path.txt && diff out/module-path.txt module-path.txt
```

Both take a few seconds and write only under `repro/out/`, which Git ignores. The commands the first one runs, with
`$KC` the compiler's class path and `$STDLIB` the standard library's jar (both spelled out in
[`repro/build.sh`](repro/build.sh)):

```bash
# the stub API and the models
java -Xmx1g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 25 -nowarn \
    -cp "$STDLIB" -d out/base api/Api.kt model/Model.kt api/Paths.java model/*.java
javac -nowarn -cp "out/base:$STDLIB" -d out/base api/Paths.java model/*.java

# every Kotlin shape at once, to collect the refusals by file; then again without the refused files
java -Xmx1g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 25 -nowarn \
    -cp "out/base:$STDLIB" -d out/k-try shapes/k/*.kt 2> out/k.errors.log

# every Java shape, the same two passes
javac -Xmaxerrs 500 -cp "out/base:$STDLIB" -d out/j-try shapes/j/*.java 2> out/j.errors.log

# run what compiled, with no kotlin-reflect on the class path
javac -d out/run Run.java && java -cp "out/run:out/base:out/k:out/j:$STDLIB" Run
```

`Run.java` prints, for each line of `shapes/kotlin.txt` and `shapes/java.txt`, either the first error the compiler
gave for that file or what the expression evaluated to. One line can differ between two machines: `j08` prints an
object's identity hash.

## Settled: Kotlin property references

No compiler plugin, no KSP and no `kotlin-reflect`: a property reference's `name` is all the API reads, and it is the
name as declared (`isOpen`, `URL`; rows k50, k51).

1. **A comparison is checked by the compiler.** `Target::number gt 5` binds; `gt "x"` and `gt 5L` are refused (k02,
   k05); an `Int` literal against a `Long` member binds as a `Long` (k06); a nullable member compares with a
   non-null value (k07). `startsWith` on a number and `any` on a scalar are refused (k12, k38). This comes from the
   extension's bound: `infix fun <T, V : Comparable<V>> KProperty1<T, V?>.gt(value: V)`.
2. **`eq`, `ne`, `isOneOf`, `contains` and a projection's `from` on a bare reference are not checked.**
   `Target::number eq "x"`, `Target::number eq null`, `Target::number isOneOf listOf("a")`, `Target::tags contains 5`
   and `Summary::name from Target::number` all compile (k04, k09, k17, k37, k72): `KProperty1<T, out V>` is covariant
   in its value, so the compiler widens `V` until the call fits. **The value has to be checked against the member's
   type when the query is built**, with a message that names the member. This is the main weakness of the form.
   Two things are strict without that check: a nested path (next point) and the metamodel (k85).
3. **Nesting with `/` works and is checked.** `Target::inner / Inner::number gt 5`, a nullable parent and three levels
   bind (k20, k24, k25). `/` returns a `MemberPath`, which is invariant, so `Target::inner / Inner::number eq "x"` is
   refused (k22). A member of another class, a step through a scalar and a step through a list are refused (k23, k26,
   k27), all three with the same unhelpful message (`cannot infer type for type parameter 'V'`).
4. **`any` over a child collection** binds as an infix call taking a filter and as a call taking a lambda
   (`Target::children any (Child::number gt 5)`, `Target::children.any { Child::number gt 5 }`; k30, k31), over a
   list, an array and a set (k33, k34; the array needs an overload of its own with a `@JvmName`), with a compound
   filter inside (k35). A filter over another class is refused (k32).
5. **`and`, `or`, `!`** bind (k40, k42), and a filter over another root is refused both in `and` and in `where` (k43,
   k44). `Target::number gt 5 and (Target::name eq "a")` reads as intended (k41). A right-hand side with no
   parentheses was not tried; by Kotlin's rule for infix calls it would group from the left and not compile
   *(inferred)*.
6. **A hierarchy works.** `Sub::baseNumber gt 5` is a `Filter<Sub>` and is taken by a query on `Sub` (k45, k46, k53).
7. **A projection is typed.** `select(Target::name, Target::number)` is a `List<Row2<String, Int>>` (k70), and
   `selectInto(Summary::class.java, Summary::name from Target::name, …)` a `List<Summary>` (k71); the pairs are not
   checked against each other (k72, point 2).
8. **Three things compile that must be refused when the query is built**, each with a message of its own:
   - an **extension property** reference (`Target::computed`, k52): it has a name and is no member of the document;
   - a **Kotlin reference handed to the Java factory** (`Paths.path(Target::number)`, `Paths.path(JavaTarget::getNumber)`
     written in Kotlin; k65, k66): Kotlin compiles the reference to a synthetic method of the calling file, and that
     method (`…$lambda$0`, `…$getNumber`) is what `SerializedLambda` names, not the member. Kotlin code must use the
     Kotlin form;
   - the lenient values of point 2.
9. **A Java class seen from Kotlin.** A getter is a function reference (`JavaTarget::getNumber gt 5`, a
   `KFunction1`, k60) whose name is `getNumber` or `isOpen` (k64), so the prefix has to be taken off; a record
   accessor's name is the member's (k63). `JavaTarget::number` does not compile ("references to synthetic java
   properties" is unsupported, k61). A public field is a `KProperty1` and works as it is (k62).
10. **A gotcha for this repository's own fixtures:** with only a star import, `Target::number` does not resolve for a
    class named `Target`, because `kotlin.annotation.Target` wins in a callable reference (k00). An explicit
    `import …Target` fixes it. Marten's test document is called `Target`.
11. **The metamodel and the string path from Kotlin** are strict everywhere they were tried (k80 to k85, k90, k91).

| Shape | Expression | Bound to, or the compiler's refusal |
|---|---|---|
| `k00_class_named_target_star_import_only` | `` Target::number gt 5   // with `import m.*` only `` | `DOES NOT COMPILE: unresolved reference 'number'.` |
| `k01_ref_gt_int` | `Target::number gt 5` | `number > 5:Integer` |
| `k02_ref_gt_wrong_type` | `Target::number gt "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int' was expected.` |
| `k03_ref_eq_int` | `Target::number eq 5` | `number = 5:Integer` |
| `k04_ref_eq_wrong_type` | `Target::number eq "x"` | `number = x:String` |
| `k05_ref_gt_long_literal_on_int` | `Target::number gt 5L` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Long', but 'Int' was expected.` |
| `k06_ref_long_member_gt_int_literal` | `Target::long gt 5` | `long > 5:Long` |
| `k07_ref_nullable_gt` | `Target::nullableNumber gt 5` | `nullableNumber > 5:Integer` |
| `k08_ref_nullable_eq_null` | `Target::nullableNumber eq null` | `nullableNumber = null` |
| `k09_ref_notnull_eq_null` | `Target::number eq null` | `number = null` |
| `k10_ref_is_null` | `Target::nullableName.isNull()` | `nullableName is null` |
| `k11_ref_string_starts_with` | `Target::name startsWith "A"` | `name like A%` |
| `k12_ref_int_starts_with` | `Target::number startsWith "A"` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k13_ref_enum_eq` | `Target::color eq Color.RED` | `color = RED:Color` |
| `k14_ref_value_class_eq` | `Target::id eq TargetId(java.util.UUID(0, 1))` | `id = TargetId(value=00000000-0000-0000-0000-000000000001):TargetId` |
| `k15_ref_value_class_eq_raw_uuid` | `Target::id eq java.util.UUID(0, 1)` | `id = 00000000-0000-0000-0000-000000000001:UUID` |
| `k16_ref_is_one_of` | `Target::number isOneOf listOf(1, 2)` | `number in [1, 2]` |
| `k17_ref_is_one_of_wrong_type` | `Target::number isOneOf listOf("a")` | `number in [a]` |
| `k18_ref_decimal_gt` | `Target::amount gt java.math.BigDecimal.ONE` | `amount > 1:BigDecimal` |
| `k19_ref_boolean_eq` | `Target::isOpen eq true` | `isOpen = true:Boolean` |
| `k20_nested_gt` | `Target::inner / Inner::number gt 5` | `inner.number > 5:Integer` |
| `k21_nested_eq` | `Target::inner / Inner::name eq "x"` | `inner.name = x:String` |
| `k22_nested_eq_wrong_type` | `Target::inner / Inner::number eq "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int' was expected.` |
| `k23_nested_wrong_owner` | `Target::inner / Child::number gt 5` | `DOES NOT COMPILE: cannot infer type for type parameter 'V'. Specify it explicitly.` |
| `k24_nested_nullable_parent` | `Target::innerOrNull / Inner::number gt 5` | `innerOrNull.number > 5:Integer` |
| `k25_nested_three_levels` | `Target::inner / Inner::deeper / Deeper::level gt 5` | `inner.deeper.level > 5:Integer` |
| `k26_nested_through_scalar` | `Target::number / Inner::number gt 5` | `DOES NOT COMPILE: cannot infer type for type parameter 'V'. Specify it explicitly.` |
| `k27_nested_through_list` | `Target::children / Child::number gt 5` | `DOES NOT COMPILE: cannot infer type for type parameter 'V'. Specify it explicitly.` |
| `k30_any_infix` | `Target::children any (Child::number gt 5)` | `any(children: number > 5:Integer)` |
| `k31_any_lambda` | `Target::children.any { Child::number gt 5 }` | `any(children: number > 5:Integer)` |
| `k32_any_wrong_element` | `Target::children any (Target::number gt 5)` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k33_any_array` | `Target::childArray any (Child::number gt 5)` | `any(childArray: number > 5:Integer)` |
| `k34_any_set` | `Target::childSet any (Child::number gt 5)` | `any(childSet: number > 5:Integer)` |
| `k35_any_compound` | `Target::children any ((Child::number gt 5) and (Child::name eq "a"))` | `any(children: (number > 5:Integer and name = a:String))` |
| `k36_value_collection_contains` | `Target::tags contains "x"` | `tags contains x:String` |
| `k37_value_collection_contains_wrong_type` | `Target::tags contains 5` | `tags contains 5:Integer` |
| `k38_any_on_scalar` | `Target::number any (Child::number gt 5)` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k40_and` | `(Target::number gt 5) and (Target::name eq "a")` | `(number > 5:Integer and name = a:String)` |
| `k41_and_without_parentheses` | `Target::number gt 5 and (Target::name eq "a")` | `(number > 5:Integer and name = a:String)` |
| `k42_not` | `!(Target::number gt 5)` | `not number > 5:Integer` |
| `k43_and_other_root` | `(Target::number gt 5) and (Child::number gt 5)` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Filter<Child>', but 'Filter<Target>' was expected.` |
| `k44_where_other_root` | `Query<Target>().where(Child::number gt 5)` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Filter<Child>', but 'Filter<in Target>' was expected.` |
| `k45_where_base_member_on_sub` | `Query<Sub>().where(Sub::baseNumber gt 5)` | `query where baseNumber > 5:Integer` |
| `k46_where_own_member_on_sub` | `Query<Sub>().where(Sub::own eq "a")` | `query where own = a:String` |
| `k50_name_of_is_prefixed` | `nameOf(Target::isOpen)` | `isOpen` |
| `k51_name_of_upper_case` | `nameOf(Target::URL)` | `URL` |
| `k52_extension_property` | `Target::computed gt 5` | `computed > 5:Integer` |
| `k53_base_member_reference_type` | `(Sub::baseNumber gt 5).let { f: Filter<Sub> -> "Filter<Sub>: " + f }` | `Filter<Sub>: baseNumber > 5:Integer` |
| `k60_java_getter_function_reference` | `JavaTarget::getNumber gt 5` | `fn:getNumber > 5:Integer` |
| `k61_java_synthetic_property_reference` | `JavaTarget::number gt 5` | `DOES NOT COMPILE: the feature "references to synthetic java properties" is unsupported.` |
| `k62_java_public_field` | `JavaTarget::field gt 5` | `field > 5:Integer` |
| `k63_java_record_accessor` | `TargetRecord::number gt 5` | `fn:number > 5:Integer` |
| `k64_java_getter_name` | `nameOf(JavaTarget::getNumber) + " / " + nameOf(JavaTarget::isOpen) + " / " + nameOf(TargetRecord::number)` | `getNumber / isOpen / number` |
| `k65_java_method_reference_factory_from_kotlin` | `q.Paths.path(JavaTarget::getNumber).gt(5)` | `K65_java_method_reference_factory_from_kotlinKt#k65_java_method_reference_factory_from_kotlin$getNumber > 5:Integer` |
| `k66_java_factory_with_kotlin_property` | `q.Paths.path(Target::number).gt(5)` | `K66_java_factory_with_kotlin_propertyKt#k66_java_factory_with_kotlin_property$lambda$0 > 5:Integer` |
| `k70_select_two_members` | `Query<Target>().select(Target::name, Target::number).let { r: List<Row2<String, Int>> -> "List<Row2<String, Int>>" }` | `List<Row2<String, Int>>` |
| `k71_select_into` | `Query<Target>().selectInto(Summary::class.java, Summary::name from Target::name, Summary::number from Target::number).let { "List<Summary>" }` | `List<Summary>` |
| `k72_select_into_wrong_type` | `Query<Target>().selectInto(Summary::class.java, Summary::name from Target::number)` | `[]` |
| `k80_meta_gt` | `Target_.number gt 5` | `number > 5:Integer` |
| `k81_meta_gt_wrong_type` | `Target_.number gt "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int!' was expected.` |
| `k82_meta_nested` | `Target_.inner.number gt 5` | `inner.number > 5:Integer` |
| `k83_meta_any` | `Target_.children any (Target_.Child_.number gt 5)` | `any(children: number > 5:Integer)` |
| `k84_meta_string_op_on_number` | `Target_.number startsWith "A"` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k85_meta_eq_wrong_type` | `Target_.name eq 5` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Int', but 'String' was expected.` |
| `k90_string_path` | `path(Target::class.java, "inner.number", Int::class.javaObjectType) gt 5` | `inner.number > 5:Integer` |
| `k91_string_path_wrong_value` | `path(Target::class.java, "inner.number", Int::class.javaObjectType) gt "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int' was expected.` |

## Settled: Java method references through a `Serializable` getter

The factory takes `interface Getter<T, V> extends Serializable { V get(T instance); }`; the lambda javac makes for it
carries a `SerializedLambda`, which names the class and the method the reference points at.

1. **The value's type is checked.** `path(JavaTarget::getNumber).gt(5)` binds; `gt("x")`, `gt(5L)` and `eq(5)` on a
   `String` member are refused (j02, j03, j05).
2. **With one path class the operations are not checked:** `startsWith` on a number, `gt` on an object and an
   `anyOf` with a filter over the wrong class all compile (j07, j08, j14).
3. **One factory overloaded by the getter's return type fixes that.** `typed(...)` has four overloads, taking a getter
   that returns a `String`, a `Comparable`, a `Collection` or anything else, and answering a `StringPath`, a
   `ComparablePath`, a `CollectionPath` or an `ObjectPath`. For an exact method reference javac picked the right one
   in every case tried: a `String`, an `int`, an `Integer`, a `boolean`, a nested object, a list of objects, a list
   of strings, a set, a record's accessors and a Kotlin class's getters (j30 to j32, j39a to j39l). The operations are
   then checked: `typed(JavaTarget::getInner).gt(…)` is refused (j39g). **An array falls to the object overload**
   (j39k) and needs an overload of its own. Factories with a name per kind (`string`, `number`, `items`; j33 to j38)
   work too and are the fallback if an overload ever turns out ambiguous; none did.
4. **Nesting is `.then(...)`,** overloaded the same way, and checked: a getter of another class is refused (j11; the
   message, `invalid method reference`, does not say why). Two levels of Java beans, of records and of Kotlin classes
   bind (j10, j18, j39e, j39f, j39h, j39i).
5. **`any`** binds as `typed(JavaTarget::getChildren).any(filter)` and as a static `any(getter, filter)`, and a
   filter over the wrong class is refused in both (j12, j13, j32, j37, j38).
6. **`and`** binds, and a filter over another root is refused (j15, j16).
7. **Records and Kotlin classes work from Java** (`TargetRecord::number`, `Target::getNumber`, `Target::isOpen`; j17,
   j19, j20). **A Kotlin member whose type is a value class cannot be referenced from Java:** its getter has a
   mangled name (j21). That member needs the string path or a metamodel.
8. **An inherited getter** referenced through the sub-class (`JavaSub::getNumber`) binds to a query on the sub-class
   (j22, j23), and `SerializedLambda` names the **declaring** class (`JavaTarget#getNumber`): the document type must
   come from the query, never from the reference.
9. **A lambda cannot be read.** `(JavaTarget t) -> t.getNumber()`, a chain `t.getInner().getNumber()` and a public
   field `t.field` compile and give `lambda$run$…` (j24, j25, j27): they must be refused when the query is built,
   with a message that asks for a method reference. A lambda with no parameter type does not compile (j26). So a
   public field of a Java class is not reachable by a method reference; it needs the string path or a metamodel.
10. **The same reference evaluated twice at one place is the same object** (j28): a non-capturing lambda is made once
    per call site. A cache from the lambda to its member is therefore possible; what it saves was not measured.
11. **The metamodel and the string path from Java** are strict everywhere they were tried (j40 to j47, j50, j51).

| Shape | Expression | Bound to, or the compiler's refusal |
|---|---|---|
| `j01_ref_gt` | `path(JavaTarget::getNumber).gt(5)` | `JavaTarget#getNumber > 5:Integer` |
| `j02_ref_gt_wrong_type` | `path(JavaTarget::getNumber).gt("x")` | `DOES NOT COMPILE: incompatible types: String cannot be converted to Integer` |
| `j03_ref_gt_long_on_int` | `path(JavaTarget::getNumber).gt(5L)` | `DOES NOT COMPILE: incompatible types: long cannot be converted to Integer` |
| `j04_ref_eq` | `path(JavaTarget::getName).eq("a")` | `JavaTarget#getName = a:String` |
| `j05_ref_eq_wrong_type` | `path(JavaTarget::getName).eq(5)` | `DOES NOT COMPILE: incompatible types: int cannot be converted to String` |
| `j06_ref_boolean` | `path(JavaTarget::isOpen).eq(true)` | `JavaTarget#isOpen = true:Boolean` |
| `j07_ref_string_op_on_number` | `path(JavaTarget::getNumber).startsWith("A")` | `JavaTarget#getNumber like A%` |
| `j08_ref_gt_on_object` | `path(JavaTarget::getInner).gt(new JavaTarget.JavaInner())` | `JavaTarget#getInner > m.JavaTarget$JavaInner@66cd51c3:JavaInner` |
| `j10_nested` | `path(JavaTarget::getInner).then(JavaTarget.JavaInner::getNumber).gt(5)` | `JavaTarget#getInner.JavaTarget$JavaInner#getNumber > 5:Integer` |
| `j11_nested_wrong_owner` | `path(JavaTarget::getInner).then(JavaTarget.JavaChild::getNumber).gt(5)` | `DOES NOT COMPILE: incompatible types: invalid method reference \| reason: actual and formal argument lists differ in length` |
| `j12_any_static` | `any(JavaTarget::getChildren, path(JavaTarget.JavaChild::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget$JavaChild#getNumber > 5:Integer)` |
| `j13_any_static_wrong_element` | `any(JavaTarget::getChildren, path(JavaTarget::getNumber).gt(5))` | `DOES NOT COMPILE: method any in class Paths cannot be applied to given types; \| reason: inference variable E has incompatible equality constraints JavaTarget,JavaChild` |
| `j14_any_member_unchecked` | `path(JavaTarget::getChildren).anyOf(path(JavaTarget::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget#getNumber > 5:Integer)` |
| `j15_and` | `path(JavaTarget::getNumber).gt(5).and(path(JavaTarget::getName).eq("a"))` | `(JavaTarget#getNumber > 5:Integer and JavaTarget#getName = a:String)` |
| `j16_and_other_root` | `path(JavaTarget::getNumber).gt(5).and(path(JavaTarget.JavaChild::getNumber).gt(5))` | `DOES NOT COMPILE: incompatible types: Filter<JavaChild> cannot be converted to Filter<JavaTarget>` |
| `j17_record_accessor` | `path(TargetRecord::number).gt(5)` | `TargetRecord#number > 5:Integer` |
| `j18_record_nested` | `path(TargetRecord::inner).then(TargetRecord.InnerRecord::name).eq("a")` | `TargetRecord#inner.TargetRecord$InnerRecord#name = a:String` |
| `j19_kotlin_class_getter` | `path(Target::getNumber).gt(5)` | `Target#getNumber > 5:Integer` |
| `j20_kotlin_is_getter` | `path(Target::isOpen).eq(true)` | `Target#isOpen = true:Boolean` |
| `j21_kotlin_value_class_member` | `path(Target::getId)` | `DOES NOT COMPILE: invalid method reference \| symbol: method getId() \| location: class Target` |
| `j22_inherited_getter` | `new Query<JavaTarget.JavaSub>("q").where(path(JavaTarget.JavaSub::getNumber).gt(5))` | `q where JavaTarget#getNumber > 5:Integer` |
| `j23_inherited_getter_explicit_root` | `new Query<JavaTarget.JavaSub>("q").where(Paths.<JavaTarget.JavaSub, Integer>path(JavaTarget.JavaSub::getNumber).gt(5))` | `q where JavaTarget#getNumber > 5:Integer` |
| `j24_explicit_lambda` | `path((JavaTarget t) -> t.getNumber()).gt(5)` | `NOT-A-METHOD-REFERENCE(lambda$run$d087e2a5$1) > 5:Integer` |
| `j25_lambda_with_a_chain` | `path((JavaTarget t) -> t.getInner().getNumber()).gt(5)` | `NOT-A-METHOD-REFERENCE(lambda$run$d087e2a5$1) > 5:Integer` |
| `j26_implicit_lambda` | `path(t -> t.getNumber()).gt(5)` | `DOES NOT COMPILE: cannot find symbol \| symbol: method getNumber() \| location: variable t of type Object` |
| `j27_public_field` | `path((JavaTarget t) -> t.field).gt(5)` | `NOT-A-METHOD-REFERENCE(lambda$run$d087e2a5$1) > 5:Integer` |
| `j28_same_reference_twice_is_one_object` | `sameLambda()` | `same object: true, same class: true` |
| `j30_typed_overload_string` | `typed(JavaTarget::getName).startsWith("A")` | `JavaTarget#getName like A%` |
| `j31_typed_overload_number` | `typed(JavaTarget::getNumber).gt(5)` | `JavaTarget#getNumber > 5:Integer` |
| `j32_typed_overload_collection` | `typed(JavaTarget::getChildren).any(typed(JavaTarget.JavaChild::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget$JavaChild#getNumber > 5:Integer)` |
| `j33_named_string` | `string(JavaTarget::getName).startsWith("A")` | `JavaTarget#getName like A%` |
| `j34_named_number` | `number(JavaTarget::getNumber).gt(5)` | `JavaTarget#getNumber > 5:Integer` |
| `j35_named_number_on_string_member` | `number(JavaTarget::getName).gt("a")` | `JavaTarget#getName > a:String` |
| `j36_named_string_on_number_member` | `string(JavaTarget::getNumber).startsWith("A")` | `DOES NOT COMPILE: incompatible types: bad return type in method reference \| int cannot be converted to String` |
| `j37_named_items_any` | `items(JavaTarget::getChildren).any(number(JavaTarget.JavaChild::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget$JavaChild#getNumber > 5:Integer)` |
| `j38_named_items_wrong_element` | `items(JavaTarget::getChildren).any(number(JavaTarget::getNumber).gt(5))` | `DOES NOT COMPILE: incompatible types: Filter<JavaTarget> cannot be converted to Filter<JavaChild>` |
| `j39a_typed_overload_object` | `typed(JavaTarget::getInner)` | `object(JavaTarget#getInner)` |
| `j39b_typed_overload_boxed` | `typed(JavaTarget::getBoxed).gt(5)` | `JavaTarget#getBoxed > 5:Integer` |
| `j39c_typed_overload_boolean` | `typed(JavaTarget::isOpen).eq(true)` | `JavaTarget#isOpen = true:Boolean` |
| `j39d_typed_overload_value_collection` | `typed(JavaTarget::getTags).contains("x")` | `JavaTarget#getTags contains x:String` |
| `j39e_typed_nested` | `typed(JavaTarget::getInner).then(JavaTarget.JavaInner::getName).startsWith("A")` | `JavaTarget#getInner.JavaTarget$JavaInner#getName like A%` |
| `j39f_typed_nested_number` | `typed(JavaTarget::getInner).then(JavaTarget.JavaInner::getNumber).gt(5)` | `JavaTarget#getInner.JavaTarget$JavaInner#getNumber > 5:Integer` |
| `j39g_typed_gt_on_object` | `typed(JavaTarget::getInner).gt(new JavaTarget.JavaInner())` | `DOES NOT COMPILE: cannot find symbol \| symbol: method gt(JavaInner) \| location: class ObjectPath<JavaTarget,JavaInner>` |
| `j39h_typed_record` | `typed(TargetRecord::inner).then(TargetRecord.InnerRecord::number).gt(5)` | `TargetRecord#inner.TargetRecord$InnerRecord#number > 5:Integer` |
| `j39i_typed_kotlin_class` | `typed(Target::getInner).then(Inner::getName).startsWith("A")` | `Target#getInner.Inner#getName like A%` |
| `j39j_typed_kotlin_list` | `typed(Target::getChildren).any(typed(Child::getNumber).gt(5))` | `any(Target#getChildren: Child#getNumber > 5:Integer)` |
| `j39k_typed_kotlin_array` | `typed(Target::getChildArray)` | `object(Target#getChildArray)` |
| `j39l_typed_kotlin_set` | `typed(Target::getChildSet).any(typed(Child::getNumber).gt(5))` | `any(Target#getChildSet: Child#getNumber > 5:Integer)` |
| `j40_meta_gt` | `Target_.number.gt(5)` | `number > 5:Integer` |
| `j41_meta_gt_wrong_type` | `Target_.number.gt("x")` | `DOES NOT COMPILE: incompatible types: String cannot be converted to Integer` |
| `j42_meta_nested` | `Target_.inner.number.gt(5)` | `inner.number > 5:Integer` |
| `j43_meta_any` | `Target_.children.any(Target_.Child_.number.gt(5))` | `any(children: number > 5:Integer)` |
| `j44_meta_any_wrong_element` | `Target_.children.any(Target_.number.gt(5))` | `DOES NOT COMPILE: incompatible types: Filter<Target> cannot be converted to Filter<Child>` |
| `j45_meta_string_op` | `Target_.name.startsWith("A")` | `name like A%` |
| `j46_meta_string_op_on_number` | `Target_.number.startsWith("A")` | `DOES NOT COMPILE: cannot find symbol \| symbol: method startsWith(String) \| location: variable number of type ComparablePath<Target,Integer>` |
| `j47_meta_contains` | `Target_.tags.contains("x")` | `tags contains x:String` |
| `j50_string_path` | `ApiKt.path(JavaTarget.class, "inner.number", Integer.class).eq(5)` | `inner.number = 5:Integer` |
| `j51_string_path_wrong_value` | `ApiKt.path(JavaTarget.class, "inner.number", Integer.class).eq("x")` | `DOES NOT COMPILE: incompatible types: String cannot be converted to Integer` |

## Settled: reading the reference on the module path

`repro/api/Paths.java` reads the `SerializedLambda` by calling the lambda's private `writeReplace` reflectively. That
**fails when the application is a named module that does not open its package to the library**
(`InaccessibleObjectException`). Writing the lambda to an `ObjectOutputStream` whose
`replaceObject` captures the `SerializedLambda` **works in all three settings, with no `opens`**
([`repro/module-path/qlib/q/Names.java`](repro/module-path/qlib/q/Names.java)):

```
module app { requires qlib; }  ->  writeReplace by reflection: UNREADABLE (InaccessibleObjectException) ; through ObjectOutputStream: app/Main$Doc#getNumber
module app { requires qlib; opens app to qlib; }  ->  writeReplace by reflection: app/Main$Doc#getNumber ; through ObjectOutputStream: app/Main$Doc#getNumber
class path  ->  writeReplace by reflection: app/Main$Doc#getNumber ; through ObjectOutputStream: app/Main$Doc#getNumber
```

So the real implementation should read through `ObjectOutputStream`. Its cost against the reflective call was not
measured.

## The generated metamodel

`Target_` was written by hand to see what a generated class would give, and it gives the strictest checking of the
three in both languages, the shortest Java (`Target_.children.any(Target_.Child_.number.gt(5))`) and members a caller
can discover by completion *(inferred)*. Nothing was generated. What generating it takes *(inferred)*: a KSP
processor does not serve a build with javac alone, which the Java path must have (as `jasperfx-javac-it` and
`marten-javac-it` assert for the rest of the port), so Java needs an annotation processor, and Kotlin either the
same one through kapt or a second generator on KSP.

## Where this points *(proposed, not built, not confirmed with the lead or the owner)*

- **One path model, three front doors.** `MemberPath<T, V>` and its typed sub-classes are what a filter, an order and
  a projection take. Kotlin reaches them from property references, Java from method references through the
  overloaded factory, and both from a string path. A generated metamodel would be an optional later layer that makes
  the same path objects; neither language needs it for the three canonical queries.
- **Java is not second-class in what it can say or in what the compiler checks.** It is longer:
  `typed(JavaTarget::getInner).then(JavaInner::getNumber).gt(5)` against `Target::inner / Inner::number gt 5`.
- **A typed path reduces to the dotted path of declared names** (`"inner.number"`) that the mapping already takes for
  indexes, duplicated fields and patches, and that `StoredMembers.find` and `StoreSerializer.memberSteps` already
  resolve to stored names. So the leaning on the brief's question is **beside, in front of it**: the typed forms
  become another way to write the path a mapping takes, and the resolution stays where it is. Building the slice may
  change this.
- **Reading a reference is deferred to the point where the query is built,** against a cache the store owns (the
  no-shared-mutable-state rule excludes a static one), keyed by the lambda's class.
- **Where the code would go:** a package of its own inside the `marten` module (`net.jasperfx.marten.query` was the
  working name), so it can use the `internal` storage types without a change to any existing file, with the entry
  point an extension or a static function, since the session must not change in the spike.

## Still open

1. **The member and filter slice.** No code exists. The parts of Marten it ports are listed below.
2. **The three canonical queries** (a nested member comparison, a child-collection `any`, a flat `select`
   projection), end to end on documents the existing storage writes, with Marten's SQL and rows beside the JVM's.
3. **Naming:** the path a caller writes resolved through `serializer.jsonNames(type)`, shown with a renamed member
   (`@JsonProperty`) and a nested one.
4. **How to refuse the lenient `eq`** (Kotlin point 2): a check when the query is built is the candidate; whether a
   stricter signature exists that keeps `Target::number eq 5` was not explored beyond the nested and metamodel forms.
5. **The 210 facts.** The nine suites of JasperFx.Events.ComplianceTests at 3.35.0 hold, by their `[Fact]` and
   `[Theory]` attributes: `LinqAggregateCompliance` 25, `LinqChildCollectionCompliance` 18, `LinqDateCompliance` 13,
   `LinqGroupByCompliance` 27, `LinqJoinCompliance` 28, `LinqOrderingAndPagingCompliance` 32, `LinqSelectCompliance`
   29, `LinqStringCompliance` 19, `LinqWhereCompliance` 19. None is read yet. Group by, join and the aggregates are
   the likeliest places for a C# shape with no JVM equivalent *(inferred)*.
6. **What an IDE completes** for each front door.
7. **Cost:** JMH time and allocations to build a query and its SQL against the raw-JDBC floor, including what reading
   a method reference costs with and without the cache. By the brief it runs only after the lead says so.
8. **The entry point's name.** `QuerySession.query(type, sql, values…)` is the raw SQL call today, and #41 left the
   names `query`, `Row2` and `Row3` provisional until this spike. A `query(type)` with no SQL does not clash by
   arity.
9. **Two points of SQL text** that decide whether the JVM's statement equals Marten's character for character, below
   under "jsonb parameters" and "a projection's nulls".

## Notes for whoever continues

### Marten 10.7.0, the back half of LINQ (read; paths under `src/Marten`)

Marten's SQL in this section is **read from its source, not printed by a running Marten** *(inferred)* until the
interop console prints it.

- **How a member is classified:** `StoreOptions.MemberFactory.cs`, `CreateQueryableMember`. In order: a `string` is a
  `StringMember`; a registered child document type a `ChildDocument`; a dictionary a `DictionaryMember`; an enum
  `EnumAsIntegerMember` or `EnumAsStringMember` by the serializer's setting; `DateTime`, `DateTimeOffset`, `DateOnly`
  and `TimeOnly` their own members; an enumerable a `ValueCollectionMember` when its element is a simple or value
  type, else a `ChildCollectionMember`; then by the PostgreSQL type: `jsonb` is a `ChildDocument`, `boolean` a
  `BooleanMember`, any other known type a `SimpleCastMember`. The JVM's `StoredMembers` (#42) already mirrors this
  classification for indexes.
- **Locators** (`Linq/Members/`): the root is `d.data` (`DocumentQueryableMemberCollection`). `QueryableMember`:
  raw and typed locator `<parent raw> ->> '<name>'`, and a JSONB locator `CAST(<raw> as jsonb)`. `SimpleCastMember`,
  `BooleanMember`, `EnumAsIntegerMember`: typed locator `CAST(<raw> as <pg type>)`. `ChildDocument`: raw and typed
  `<parent raw> -> '<name>'`, with a null-test locator on `->>`. `ChildCollectionMember`: typed and JSONB locator
  `<parent raw> -> '<name>'`. The date and time members wrap the raw locator in `<schema>.mt_immutable_timestamp`,
  `mt_immutable_timestamptz`, `mt_immutable_date` and `mt_immutable_time`. `IdMember` is `d.id`; a duplicated field
  is `d.<column>` (`DuplicatedField.cs`).
- **A comparison:** `Linq/SqlGeneration/Filters/MemberComparisonFilter.cs` writes the member's typed locator, the
  operator and a parameter. So a nested comparison should read
  `CAST(d.data -> '<inner>' ->> '<number>' as integer) > $1`.
- **A child collection's `Any`:** `Linq/Members/ChildCollectionWhereClause.cs`, `CompileFragment`, picks the first
  strategy that fits:
  1. equality only, or an `AND` of equalities: **containment**, `d.data @> $1` with a `jsonb` parameter such as
     `{"Children":[{"Number":5}]}` (`ContainmentWhereFilter.cs`, usage `Collection`);
  2. an `OR` whose branches are each containment-eligible: an `OR` of containments;
  3. anything `JsonPathExistsFilter.TryBuild` takes:
     `jsonb_path_exists(d.data, '$.<collection>[*] ? (@.<member> > $val1)', $1)`, the parameter a `jsonb` object of
     the variables (`{"val1":5}`). `=` is written `==` (`CorrectJsonPathOperator`, `Linq/Parsing/LinqInternalExtensions.cs`),
     the variables are named `val1`, `val2`, … there too. For an `AND` that mixes equality with something else, at
     the document's root only, the equalities are also written as a containment in front of it
     (`<containment> and <jsonpath>`), so a GIN index can prune. A null and a `DateTime` or `DateTimeOffset` value are
     not put into a JSONPath;
  4. else a correlated `EXISTS (SELECT 1 FROM (<element source>) AS d WHERE <inner>)`, the element source being
     `select elem.value as data from jsonb_array_elements(CAST(d.data ->> '<collection>' as jsonb)) as elem`
     (`ExistsCollectionFilter.cs`; the derived table is aliased `d` on purpose, so the inner filter's locators need
     no change);
  5. else the older sub-query correlated on `ctid` (`SubQueryFilter.cs`).
  The canonical `any` with `>` therefore lands on strategy 3, and the same query with `=` on strategy 1: both are
  worth comparing.
- **A projection:** `Linq/Parsing/SelectParser.cs`. A `Select` to a new object is `NewObject` (from line 440):
  `jsonb_build_object('<key>', <locator>, …)`, the keys through `FormatCase(serializer.Casing)`. The statement is
  `select <selector> as data from <table> as d` (`Linq/SqlGeneration/SelectDataSelectClause.cs`).
- **A projection's nulls.** `NewObject` wraps in `jsonb_strip_nulls(…)` the pairs whose **target** member is a
  non-nullable value type (line 571), in three forms: all pairs stripped, none, or
  `(<kept> || jsonb_strip_nulls(<stripped>))`. .NET's "non-nullable value type" has no exact JVM twin: a Java
  primitive is the nearest, and it differs for a non-null `UUID`, enum or date target. This is a choice the owner
  can overrule once it is measured.
- **jsonb parameters.** Marten binds the containment and the JSONPath variables as a parameter typed `jsonb`
  (`NpgsqlDbType.Jsonb`), so its text is a bare `$1`. The JVM's `CommandBuilder.appendJsonb` writes `?::jsonb`.
  Equal text needs either a bare `?` bound as a `PGobject` of type `jsonb`, or the comparison to normalise the cast
  away; the second hides a real difference in the statement.
- **Not read yet:** `Linq/Parsing/WhereClauseParser.cs` (260 lines), `Linq/SqlGeneration/Statement.cs` (153),
  `SelectorStatement.cs` (214), `OrderByFragment.cs` (78), the tenant and soft-delete default filters
  (`CurrentTenantFilter.cs`, `ExcludeSoftDeletedFilter.cs`), and the nine compliance suites.

### What the JVM store already has for this (all read, none changed)

- `marten/…/storage/StoredMembers.kt`: `StoredMembers.find(documentType, path, purpose)` answers a `StoredMember`
  with the declared and the stored names, the kind (`StoredMemberKind`, the twin of Marten's member classes), the
  PostgreSQL type and the raw and typed locators. **The locators are written against a bare `data`,** with no `d.`
  in front: the query side has to put the alias on. It is `internal`.
- `marten/…/StoreSerializer.kt`: `jsonNames(type)` (public), and internally `memberSteps(type, path)`, which walks a
  dotted path of declared names and gives each step's stored name, type and accessor.
- `marten/…/storage/DocumentStorage.kt` and `MappedDocumentStorage.kt`: `selectAllSql` is
  `select d.data, <the columns read beside it> from <table> as d`, and `readSelected(rs)` reads such a row as a load
  does (identity map, version, metadata members). A load by id adds `and d.tenant_id = ?` for a conjoined type; a
  query will need the tenant, soft-delete and hierarchy filters Marten adds by default, which the raw SQL calls (#41)
  deliberately do not add.
- `marten/…/sessions/SqlQueries.kt` and `SessionImpl.kt`: `SessionImpl.read(QueryHandler<T>)` runs one handler;
  `SqlListHandler` and `DocumentElement.fromSelected` are the pieces #41 reads rows with.
- `weasel/…/CommandBuilder.kt`: `appendParameter` (typed overloads), `appendJsonb`, `appendEscapedLiteral`,
  `appendIdentifier`, and `sqlText()` / `parameterValue(i)` to read a built command back, which is what a
  `toCommand()`-style call for the comparison needs.
- **Rules that bind the slice:** the SQL injection gate (a value only as a parameter, a stored member name only as an
  escaped literal, `append(String)` only for SQL written in code; the gate reads test sources too), and no static
  cache (`NoSharedMutableStateTests`).

### The interop comparison

- The console is `interop/dotnet/MartenInterop/Program.cs`: one command per run, dispatched in `Run`, the commands in
  partial-class files; Marten is pinned at 10.7.0 in `MartenInterop.csproj`. A new command that prints each query's
  `ToCommand()` text, its parameters and its rows is the smallest addition.
- The interop tests see only `marten`'s public API, so the spike needs a public way to hand over its statement and
  parameters.
- For the same stored names on both sides: the JVM's default casing with .NET's `Casing.CamelCase` (`docs/marten/JSON.md`);
  a renamed member takes `@JsonProperty` here and `[JsonPropertyName]` there.
- Marten writes `$1`, the JVM `?`: the comparison has to bring one to the other, and nothing else.

### Reading Marten and JasperFx

Marten at tag `V10.7.0` and JasperFx at tag `v3.35.0` are what the port is measured against. A local checkout may sit
on another commit; `git archive V10.7.0 src/Marten/Linq | tar -x -C <a scratch folder>` reads the tag without
touching the checkout. The compliance suites are in JasperFx under
`src/JasperFx.Events.ComplianceTests/Suites/Linq*Compliance.cs`.

## Choices the owner can overrule, so far

1. Kotlin's form is property references with infix operators and `/` for nesting; Java's is method references
   through one factory overloaded by return type; a generated metamodel is left for later.
2. A lambda, an extension property and a Kotlin reference handed to the Java factory are refused when the query is
   built, not silently read.
3. The lenient Kotlin `eq` is caught when the query is built, not by the compiler.
4. The typed paths sit in front of the mapping's string paths; they do not replace them.
5. Which members a projection strips nulls for (above).
