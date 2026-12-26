package net.jasperfx.projections.flattened;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Locale;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

/**
 * JVM only: the names a flat table projection derives are Marten 10.7.0's text. The column rule is
 * {@code MemberMap}'s ({@code Name.ToSnakeCase()} of each member, joined with an underscore), the function
 * rule {@code StatementMap.createFunctionName}'s.
 */
class FlatTableNamesTests {
    static class Outer {
        static class Inner {
            static class Innermost {
            }
        }
    }

    // each .NET member name beside what JsonNamingPolicy.SnakeCaseLower makes of it, and the JVM's declared name
    // for the same member
    @ParameterizedTest
    @CsvSource({
        "A, a, a",
        "Name, name, name",
        "CustomerName, customerName, customer_name",
        "OtherId, otherId, other_id",
        "PrimitiveValue, primitiveValue, primitive_value",
        "XMLReader, xmlReader, xml_reader",
        "Sha512Hash, sha512Hash, sha512_hash",
        "IPAddress, ipAddress, ip_address",
        "URLValue, urlValue, url_value",
        "Line2, line2, line2",
        "already_snake, already_snake, already_snake",
    })
    void a_member_is_a_column_in_snake_case_whether_declared_as_dot_net_or_as_the_jvm_declares_it(
        String dotNetName, String jvmName, String column) {
        assertEquals(column, FlatTableNames.snakeCase(dotNetName));
        assertEquals(column, FlatTableNames.snakeCase(jvmName));
    }

    @Test
    void the_members_of_a_path_are_joined_with_an_underscore() {
        assertEquals("a", FlatTableNames.columnNameFor(List.of("a")));
        assertEquals("my_struct_primitive_value", FlatTableNames.columnNameFor(List.of("myStruct", "primitiveValue")));
        assertEquals("my_struct_primitive_value", FlatTableNames.columnNameFor(List.of("MyStruct", "PrimitiveValue")));
    }

    @Test
    void the_function_is_named_for_the_table_and_the_event_type_in_lower_case() {
        assertEquals("mt_upsert_values_valuesset", FlatTableNames.upsertFunctionName("values", ValuesSet.class));
        assertEquals("mt_upsert_string_values_valuesadded", FlatTableNames.upsertFunctionName("String_Values", ValuesAdded.class));
    }

    // measured on Marten 10.7.0: the event Outer.Inner.Shipped on the table orders_four has the function
    // mt_upsert_orders_four_outer_inner_shipped
    @Test
    void a_nested_event_class_is_named_with_the_classes_around_it() {
        assertEquals("FlatTableNamesTests.Outer.Inner.Innermost", FlatTableNames.nameInCode(Outer.Inner.Innermost.class));
        assertEquals(
            "mt_upsert_foo_flattablenamestests_outer_inner",
            FlatTableNames.upsertFunctionName("foo", Outer.Inner.class));
    }

    @Test
    void sanitizing_replaces_what_dot_net_replaces_and_drops_spaces() {
        assertEquals("a_b_c_d_e_f_g_h_i_j_k", FlatTableNames.sanitize("a#b<c>d,e.f]g[h`i+j-k"));
        assertEquals("Foo_Bar_Baz_", FlatTableNames.sanitize("Foo<Bar, Baz>"));
        assertEquals("unchanged_name1", FlatTableNames.sanitize("unchanged_name1"));
    }

    @Test
    void the_names_do_not_depend_on_the_default_locale() {
        var original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals("mt_upsert_items_valuesset", FlatTableNames.upsertFunctionName("ITEMS", ValuesSet.class));
            assertEquals("item_id", FlatTableNames.snakeCase("ItemId"));
        } finally {
            Locale.setDefault(original);
        }
    }
}
