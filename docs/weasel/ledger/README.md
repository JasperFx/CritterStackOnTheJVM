# Weasel test ledger entries

One TSV per area. Each line accounts for a Weasel test method that has no Kotlin test of the same name:
`project<TAB>class<TAB>method<TAB>status<TAB>detail`. `status` is `adapted` (detail: the Kotlin test that covers it),
`deferred` (detail: the issue or module it waits for) or `n/a` (detail: why the JVM has no counterpart); `*` as the
method covers a whole class. `python3 tools/weasel_test_ledger.py <weasel/src> --check` regenerates
`../TEST_LEDGER.md` and fails on anything unaccounted.
