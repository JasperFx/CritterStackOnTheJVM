# Compliance ledger entries

`python3 tools/compliance_ledger.py <path to a JasperFx/jasperfx checkout> --check` reads these files, the C# suites
and this repository's tests, and regenerates `../COMPLIANCE_LEDGER.md`. Every file is tab-separated; a line starting
with `#` is a comment. `--check` fails on a line that matches nothing or names an unknown node.

| File | One line per | Fields |
|---|---|---|
| `nodes.tsv` | build-plan node that owns compliance facts, in the order the plan works them | node, issue number (`-` until filed), the nodes it depends on (comma-separated, `-` for none), title |
| `suites.tsv` | C# suite file | suite, the node that owns it, the plan's node when the ledger changed it (`-` when the same), note |
| `facts.tsv` | fact the script cannot settle by itself (`*` for every fact of a suite) | suite, fact, status, node or reason or JVM test (`-` for none), detail |
| `capabilities.tsv` | capability flag whose gated facts carry a standing note | capability, note |
| `axes.tsv` | fixture axis value, or scope decision that no shared fact tests | axis member (`-` when not an axis), value, state (`runs`, `deferred`, `out-of-scope`), node or reason, note |
| `ahead.tsv` | suite JasperFx added after the pinned release, ported all the same | suite, the JasperFx tag its facts are read at (`git show`; the checkout stays where it is), the node that ports it, note |

The order of `nodes.tsv` matters: a fact that uses what several nodes provide goes to the last of them. When a
node's issue is filed, put its number in the second field. Work that has no plan node yet may sit on a placeholder row
(a name the plan does not have); none is needed today.

`facts.tsv` statuses:

- `deferred <node>`: the fact belongs to this node, whatever the script works out.
- `keep`: the fact stays on its suite's node (the script moved it for a reason that does not hold).
- `note`: the script's owner stands; the detail is added to the row.
- `out-of-scope <reason>`: never ported.
- `adapted <JVM test>`: covered by a JVM test under another name.

What moves a fact is the `FEATURES` table at the top of `tools/compliance_ledger.py`: a pattern in the C# source and
the node that provides it. Add a line there when a new JasperFx release brings a new kind of dependency.
