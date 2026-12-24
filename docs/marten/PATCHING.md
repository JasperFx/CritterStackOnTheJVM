# Patching: change a stored document in place, by id (#39)

A patch changes a stored document's JSON in the database, without loading it: set a member, add to a number, add an
element to a list, rename a member that documents still carry under an old name. A session queues it on its unit of
work like any other write, so it commits with the session's other changes in the same composite and the same round
trip.

The reference is Marten 10.7.0 (`src/Marten/Patching/PatchExpression.cs`, `PatchOperation.cs`,
`PatchingExtensions.cs`, the `mt_jsonb_*` functions under `Schema/SQL/`) and JasperFx's `IPatchExpression<T>`
(`JasperFx.Events/Patching`). The database side is Marten's exactly: the same functions with the same source, and the
same patch items sent to them. The API is the JVM's own where C# takes a member expression.

```java
try (DocumentSession session = store.lightweightSession()) {
    session.patch(Order.class, orderId)
        .set("status", Status.SHIPPED)
        .set("address.city", "Oslo")
        .increment("total", 3)
        .append("tags", "rush")
        .remove("lines", cancelledLine)
        .increment("countByRegion.north");
    session.saveChanges();          // one statement for the six actions, in the session's one composite
}
```

Kotlin has the same calls and `session.patch<Order>(orderId)`.

**Scope of #39.** A patch is by id. Three things wait for the query model (`query-where-order`), on the owner's
limits for this batch (no query model, no predicate, no fluent member reference): a patch by a where clause
(Marten's `Patch<T>(x => …)`), which is also how one patch reaches many documents; and the forms that name a list
element by a predicate (`AppendIfNotExists`, `InsertIfNotExists` and `Remove` with `x => x.Id == …`). A
property-reference form of the member (a typed reference where there is a path today) is expected once the query
DSL spike (#28) settles; see "Choices for the maintainer".

## The calls

`session.patch(type, id)` returns a `PatchExpression<T>` (`net.jasperfx.documents`, pure Java). Every call adds one
action and returns the same expression. The actions are applied in the order they were added.

| JVM | Marten | The patch item's `type` |
|---|---|---|
| `set(path, value)` | `Set(x => x.Member, value)` | `set` |
| `setByName(name, value)` | `Set("name", value)` | `set` |
| `setByName(name, parentPath, value)` | `Set("name", x => x.Parent, value)` | `set` |
| `duplicate(path, destinations…)` | `Duplicate(x => x.Member, x => x.Other, …)` | `duplicate` |
| `increment(path)`, `increment(path, number)` | `Increment(x => x.Member, by)`, five overloads | `increment` for a whole-number member, `increment_float` for any other number |
| `append(path, element)` | `Append(x => x.List, element)` | `append` |
| `append(path, key, element)` | `Append(x => x.Dictionary, key, element)` | `append_key_value` |
| `appendIfNotExists(path, element)` | `AppendIfNotExists(x => x.List, element)` | `append_if_not_exists` |
| `appendIfNotExists(path, key, element)` | `AppendIfNotExists(x => x.Dictionary, key, element)` | `append_key_value_if_not_exists` |
| `insert(path, element)`, `insert(path, element, index)` | `Insert(x => x.List, element, index?)` | `insert` |
| `insertIfNotExists(path, element)`, `insertIfNotExists(path, element, index)` | `InsertIfNotExists(x => x.List, element, index?)` | `insert_if_not_exists` |
| `remove(path, element)`, `remove(path, element, RemoveAction)` | `Remove(x => x.List, element, action)` | `remove`, with `action` 0 (first) or 1 (all) |
| `remove(path, key)` on a map member | `Remove(x => x.Dictionary, key)` | `remove_key` |
| `rename(oldName, newPath)` | `Rename("oldName", x => x.Member)` | `rename` |
| `delete(path)` | `Delete(x => x.Member)` | `delete` |
| `deleteByName(name)` | `Delete("name")` | `delete` |
| `deleteByName(name, parentPath)` | `Delete("name", x => x.Parent)` | `delete` |

`RemoveAction` is `REMOVE_FIRST` and `REMOVE_ALL`, in .NET's order, and the patch carries the ordinal.

## Naming a member: the path

A path names a member **by the names the class declares**, with a `.` between a member and a member of its value:
`"address.city"`. The store turns each name into the name it is stored under, with the store's serializer
(`Casing`, `@JsonProperty`), so a path is written once whatever the casing: under `Casing.SNAKE_CASE`
`"deliveryAddress.city"` reaches `delivery_address.city`, and for a member declared
`@JsonProperty("legacy_code") var code` the path is `"code"`.

- **A map.** After a member that is a map, the next part is a key, as it is stored: `"countByRegion.north"` is the
  entry `north` of `countByRegion`. A key is data, not a member name, so it is never re-cased. After the key the path
  goes on into the value's members (`"addresses.home.city"`). This stands where Marten has a dictionary indexer in the
  member expression (`x => x.CountByRegion["north"]`).
- **A list.** A path cannot go through a list element. The list actions take the element itself.
- **`Optional<T>`** is the type it holds. What follows a member declared `Object` (Kotlin `Any`) or a JSON tree is
  taken as written, because nothing says what it holds.
- **A sub-class of a hierarchy** names its own members: `session.patch(Dog.class, id).increment("tricks")`.

### The by-stored-name forms

`setByName`, `deleteByName` and the old name given to `rename` take a name **as it is stored**. Nothing checks it
and nothing changes its case, as in Marten, whose string overloads go into the path as given. They reach what the
class does not declare: a member that was renamed or removed after documents were stored. Their parent
(`parentPath`), and `rename`'s new member, are paths and are checked.

These five names (`setByName` twice, `deleteByName` twice, `rename`) are **provisional**. The plain names stand for
the checked member, where Marten's member expression stands; when a typed member reference exists it takes the
plain names, and the by-name forms do not collide with it.

### What is refused when the action is added

The C# compiler checks a member expression. A path is a string, so the store checks it when the action is added, and
refuses with an `IllegalArgumentException` that names the path, the document type and the reason:

| Refused | The message says |
|---|---|
| A part that names no member | which type has no such member, and the members it has |
| A path through a list element | that a path cannot go through a list element |
| A part after a map key that names no member of the value | the same, and that a key that holds a `.` cannot be named in a path |
| An empty path, or an empty part (`"a..b"`) | that it is empty |
| `increment` of a member that is not a number | the member's type |
| A whole-number member with an increment that has a fraction | the member's type and the increment's |
| `append`, `insert`, `remove` on a member that is neither a collection nor an array; the forms with a key on a member that is not a map; `remove(path, element, action)` on a map; a key that is not a `String` | what the action takes |
| `duplicate` with no destination, a negative `insert` position | which |

A refused action adds nothing, and the expression goes on. **Not checked:** a value against the type of the member
it goes into (`set("total", "many")` is sent as given), and anything below a member declared `Object`.

An id of a type the mapping does not take is refused by `patch(type, id)` itself, with
`DocumentIdTypeMismatchException`, and nothing is queued.

## The statement

One patch is one statement, whatever the number of its actions:

```sql
update <schema>.mt_doc_order as d
   set data = <store schema>.mt_jsonb_patch(d.data, ?::jsonb), "mt_version" = ?, "mt_last_modified" = transaction_timestamp()
 where d.id = ?
```

The parameter is the actions as one JSON array of Marten's patch items (`{"type":"set","path":"address.city","value":"Oslo"}`).
`mt_jsonb_patch` is called in the **store's** schema, whatever schema the document's table is in, as Marten calls it.

- **Values** are serialized by the store's serializer when the action is added, as the class the value is: the
  store's enum storage, casing, number and date forms apply, and a sub-class's own members are written. Nothing
  records which class it was (no `$type`).
- **Where it runs.** The patch is queued by `patch(type, id)`, at that place among the session's other work, though
  its actions come afterwards (Marten queues it in the expression's constructor). A document stored and patched in
  one session is inserted first, then patched.
- **An empty patch** (no action) is dropped when the session saves, and a session with nothing else to write sends
  nothing (marten#6361).
- **Not a document operation.** A patch writes no document instance: it is in `pendingChanges.operations()` and
  not in `operationsFor(type)`, `inserted()` or `updated()`, and `ejectAllOfType(type)` leaves it, as Marten's does.
  `ejectAllPendingChanges()` drops it.

### The columns beside the JSON

| Column | A patch writes |
|---|---|
| `mt_version` (Guid) | a new sequential Guid |
| `mt_version` (numeric revisions) | `mt_version + 1` |
| `mt_last_modified` | the transaction's time |
| `correlation_id`, `causation_id`, `last_modified_by` (when the mapping has them) | the patching session's values |
| `headers`, `mt_created_at`, `mt_dotnet_type`, `mt_doc_type`, `tenant_id`, `mt_deleted`, `mt_deleted_at` | nothing |

These are the columns Marten updates on a patch (its metadata columns with `ShouldUpdatePartials`), measured against
Marten 10.7.0. The members in the stored JSON that mirror those columns are not rewritten: a load reads the columns
into the members, as after any write.

**A patch checks no version**, on an optimistically concurrent type or a revisioned one, as in Marten. It always
moves the version, so a session that loaded the document before the patch is refused when it stores it.

### The rows a patch reaches

The document with that id, and only if it is

- **in the session's tenant**, on a conjoined type (`session.forTenant("other").patch(…)` reaches that tenant's);
- **not soft-deleted**, on a soft-deleted type (Marten's default filter). A document stored again after its delete
  is live and is reached;
- **of the class asked for**, in a hierarchy: `patch(Dog.class, id)` with a cat's id changes nothing, and
  `patch(Animal.class, id)` reaches every class.

A patch that reaches no row is not an error, and nothing tells the caller.

## The session's identity map

**A patch touches neither the identity map nor the versions the session knows**, as in Marten. A session that holds
the document keeps the instance it has, which is now stale:

- `load` in that session answers with the held instance, without the patch;
- storing the held instance afterwards writes its state over the patch;
- on an optimistically concurrent type that store is refused with `ConcurrencyException`, because the patch wrote a
  new version and the session expects the one it loaded.

Both are pinned by tests (`a_session_that_holds_the_document_keeps_its_stale_instance_after_patching_it`,
`storing_a_held_document_after_patching_it_is_refused_on_an_optimistically_concurrent_type`) so that a change is
deliberate. To see a patched document, load it in another session, or `eject` it first.

## What the stored document decides

A patch runs against the JSON a row holds, which may not be what the class declares today. This is the behaviour of
Marten's functions, which the JVM store has unchanged:

| Action | When the stored document | Result |
|---|---|---|
| `set` | has no value, or a null, at a part of the path before the last | nothing changes (`jsonb_set` writes only the last part) |
| `duplicate` | has no value, or a null, at a parent of a destination | the parents are created as objects |
| `duplicate`, `rename` | does not hold the source at all (a JSON null counts as held) | **the save fails**: the function answers SQL null, `data` is `not null`, and PostgreSQL refuses the row with SQLSTATE 23502. The unit of work rolls back. Measured: .NET Marten 10.7.0 fails the same way (`MartenCommandException`) |
| `increment` | has no such member or entry | counts from zero |
| `append`, `insert` and their if-not-exists forms | has no such member, or a null | the member becomes an array of the one element |
| `insert` with a position past the end | | the element is added at the end |
| `append(path, key, element)` | has no object at the path | nothing changes |
| `remove` of an element or a key | has no such member | nothing changes |
| `delete` | has no such member | nothing changes |
| any, below a member declared `Object` | holds something the path does not fit (a list where the path names a key) | PostgreSQL may refuse the statement |

A JVM store writes a null member as a JSON null, so a member is absent only where a patch deleted it, where the
class gained it after the document was stored, or where another writer left it out.

## The database objects

The thirteen `mt_jsonb_*` functions (`mt_jsonb_patch`, `mt_jsonb_append`, `mt_jsonb_append_key_value`,
`mt_jsonb_copy`, `mt_jsonb_duplicate`, `mt_jsonb_fix_null_parent`, `mt_jsonb_increment`, `mt_jsonb_insert`,
`mt_jsonb_move`, `mt_jsonb_path_to_array`, `mt_jsonb_remove`, `mt_jsonb_remove_first`, `mt_jsonb_remove_key`) have
been in every store's schema since #32, with Marten 10.7.0's source (resources under `schema/sql`). #39 adds no
database object and changes none.

## With a .NET store on the same schema

Measured by the interop harness against released .NET Marten 10.7.0, on PostgreSQL latest and 15, in a schema .NET
created (`PatchingInteropTests`). The .NET store is on its default casing, so the JVM twin carries `@JsonProperty`
with the .NET names and the JVM paths still name the members as declared (`"part.size"` for `x => x.Part.Size`).

- **Every operation, both ways.** 44 named patches (set of a value, an object, a list and a null, by path and by
  stored name; duplicate to one and to several members; increment of an `int`, a `long`, a `double`, a `float`, a
  decimal and a map entry, present and absent; append, insert and remove of values and objects, with their
  if-not-exists forms, a position, a position past the end, every match and a map key; rename, shallow and deep;
  delete by path and by stored name; a chain of four actions; an empty patch) are each applied by the JVM to a
  document Marten wrote and by Marten to a document the JVM wrote. The two `data` columns are equal as `jsonb` text,
  and each store loads both documents and reads the same values as the other.
- **The columns.** A patch by either side writes the patching session's `correlation_id`, `causation_id` and
  `last_modified_by`, a new `mt_version` and `mt_last_modified`, and leaves `headers`, `mt_created_at` and
  `mt_dotnet_type`. A numeric revision goes 1, 2 (the JVM's patch), 3 (Marten's), in an `int` member and with none,
  and each store reads the other's.
- **The rows.** Neither side's patch reaches a soft-deleted document, another tenant's document with the same id,
  or a bus through the truck's class; both reach any class through the root's.
- **A rename or a duplicate of a member the document does not hold** fails the save on both sides with SQLSTATE
  23502.
- **A dictionary key that holds a `.`**: `Increment(x => x.Scores["north.east"])` in Marten 10.7.0 raises no error
  and changes nothing. Marten writes the path `Scores.north.east`, which `mt_jsonb_patch` splits at every `.`, so
  the patch looks for `east` under `north` and the entry `north.east` keeps its value. The JVM refuses the path when
  the action is added.

The schema parity checks now cover fifteen document tables per shape (`InteropPatched` is the fifteenth), with no
difference either way.

## Where the JVM differs from Marten 10.7.0

| | Marten | JVM |
|---|---|---|
| Naming a member | a member expression, checked by the compiler | a path of declared names, checked against the mapped type when the action is added. No property-reference or lambda form in #39 |
| A stored name | an overload of `Set` and `Delete` that takes a string | `setByName`, `deleteByName` (provisional names), because a path is a string too |
| The id | `Patch<T>(id)` for `int`, `long`, `string` and `Guid`; a strong-typed id goes through the where form | every id the mapping takes, as `load` does: a strong-typed id, a Kotlin value class and a day too. The where form is deferred, and it is Marten's only way to patch by such an id |
| `increment` | five overloads, one per numeric type | one method taking a `Number`; the member's type picks `increment` or `increment_float`, and a whole-number member refuses a fraction |
| `remove` on a dictionary | an overload chosen by the member's type | `remove(path, key)`, the same method as for a list; the member's type picks the form |
| A dictionary key that holds a `.` | accepted, and silently reaches nothing (above) | refused when the action is added |
| A wrong path | cannot be written | refused when the action is added (the table above) |
| A value | serialized when the action is added | the same, as the runtime class of the value |
| Duplicated fields | refreshed by a second statement after the patch (marten#5295) | the same statement, in the same composite, for the duplicated fields whose stored path the patch may have changed (#42, [INDEXES.md](INDEXES.md), "The fill"). Where Marten's expression gives another value than its write (an enum held in another storage than the serializer's, an `Instant` in a `timestamp with time zone` column), the JVM's gives the write's |
| A patch by a where clause, and one patch over many documents | `Patch<T>(x => …)`, `Patch<T>(ISqlFragment)` | deferred to `query-where-order` |
| A list element named by a predicate | `AppendIfNotExists`, `InsertIfNotExists`, `Remove` with a predicate | deferred to `query-where-order` |
| The identity map | untouched | untouched, and pinned by tests |

## Choices for the maintainer

1. **The five by-name names** (`setByName` ×2, `deleteByName` ×2, and `rename` taking the stored old name first).
   Provisional: they exist because the checked member took the plain names.
2. **Every id kind** in `patch(type, id)`, where Marten has four overloads.
3. **The build checks** (the table above), which stand in for the C# compiler, and the refusal of a dotted map key
   where Marten silently reaches nothing.
4. **`increment(path, Number)`** as one method, and **`remove`** picking its form from the member's type.
5. **A property-reference form** of the member, expected after #28. The by-name forms were named so that it can take
   the plain names.
6. **Rename and duplicate of an absent source fail the save** with a not-null violation, in Marten and here. The JVM
   keeps Marten's function source, which schema parity depends on; a kinder behaviour would be a change to Marten's
   functions first.

## What is measured

| Check | Where | |
|---|---|---|
| `PatchingCompliance` | `:marten:test`, `net.jasperfx.marten.compliance` | 51 of the suite's 63 facts at JasperFx 3.35.0, in the schema `compliance_patching`; the other twelve are in the ledger under `query-where-order`: five patch by a filter, five name a list element by a predicate, two read their result through a query (and name the JVM tests that cover them by id) |
| The JVM's own | `:marten:test`, `DocumentPatchingTests`, `DocumentPatchNamingTests` | one statement through the store's function, in one composite with a store beside it; the function called in the store's schema for a table in another; an empty patch sending nothing; a patch committing and rolling back with the unit of work, at the place of its `patch` call; `ejectAllOfType` leaving it; the columns a patch writes, with a Guid version, a revision and the tracking columns; no version check; the tenant, a soft-deleted document, a sub-class and the root; the identity map; every id kind; values (a null, an object, a list, a map, an enum, a sub-class); maps; an absent member (the two facts JasperFx added after 3.35.0, `remove_a_value_from_an_absent_member_leaves_the_document_unchanged` and `remove_an_object_from_an_absent_member_leaves_the_document_unchanged`, under their names); `set` below a null parent; rename and duplicate of an absent source failing the save; stored names under each casing and enum storage; every refusal with its message |
| The Java path | `:marten-javac-it:test`, `PlainJavaPatchingTests` | javac only: a bean and a record patched through `patch(Class, id)`, the varargs of `duplicate`, `increment` with an `int`, a `long`, a `double` and a `BigDecimal`, the list and map actions, the by-name forms, and a refused path |
| With .NET on one schema | `interop`, `PatchingInteropTests` | "With a .NET store on the same schema" above, on PostgreSQL latest and 15 |
