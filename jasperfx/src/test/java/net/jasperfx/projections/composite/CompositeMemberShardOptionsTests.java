package net.jasperfx.projections.composite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.Consumer;
import java.util.stream.Stream;
import net.jasperfx.projections.AsyncOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Ported from EventTests/Projections/Composite/CompositeMemberShardOptionsTests.cs (JasperFx v3.38.1). A composite
 * runs as one shard built from its own options, so the shard settings on a member's options are never read, and
 * setting one there must not pass in silence. The C# composite logs the warnings when it builds its execution;
 * here the composite answers them ({@link CompositeProjection#ignoredSettingsWarnings()}) and the daemon logs
 * them. The settings are named as the JVM names them.
 *
 * <p>Left out: {@code it_is_reported_once_however_many_shards_the_composite_runs}, which is about the logging.
 */
class CompositeMemberShardOptionsTests {
    static Stream<Arguments> shardLevelSettings() {
        return Stream.of(
            Arguments.of("batchSize", (Consumer<AsyncOptions>) o -> o.batchSize(50)),
            Arguments.of("maximumHopperSize", (Consumer<AsyncOptions>) o -> o.maximumHopperSize(2000)),
            Arguments.of("enableDocumentTrackingByIdentity", (Consumer<AsyncOptions>) o -> o.enableDocumentTrackingByIdentity(true)),
            Arguments.of("gateSideEffectsBehindPriorVersion", (Consumer<AsyncOptions>) o -> o.gateSideEffectsBehindPriorVersion(false)),
            Arguments.of("subscribeFrom", (Consumer<AsyncOptions>) AsyncOptions::subscribeFromPresent));
    }

    @ParameterizedTest
    @MethodSource("shardLevelSettings")
    void a_shard_level_setting_on_a_member_is_reported(String setting, Consumer<AsyncOptions> configure) {
        var composite = new CompositeProjection("Composite");
        var member = new FakeReplayMember("Member");
        configure.accept(member.options());
        composite.stageFor(1).add(member);

        var warnings = composite.ignoredSettingsWarnings();

        assertEquals(1, warnings.size());
        var warning = warnings.get(0);
        assertTrue(warning.contains("'Member'"), warning);
        assertTrue(warning.contains("'Composite'"), warning);
        assertTrue(warning.contains(setting), warning);
    }

    @Test
    void cache_limit_per_tenant_on_a_member_is_not_reported_because_the_member_reads_it() {
        var composite = new CompositeProjection("Composite");
        var member = new FakeReplayMember("Member");
        member.options().cacheLimitPerTenant(1000);
        composite.stageFor(1).add(member);

        assertTrue(composite.ignoredSettingsWarnings().isEmpty());
    }

    @Test
    void shard_level_settings_on_the_composite_itself_are_not_reported() {
        var composite = new CompositeProjection("Composite");
        composite.options().batchSize(50);
        composite.options().enableDocumentTrackingByIdentity(true);
        composite.stageFor(1).add(new FakeReplayMember("Member"));

        assertTrue(composite.ignoredSettingsWarnings().isEmpty());
    }

    @Test
    void every_ignored_setting_of_a_member_is_listed_in_one_warning() {
        var composite = new CompositeProjection("Composite");
        var member = new FakeReplayMember("Member");
        member.options().batchSize(50);
        member.options().enableDocumentTrackingByIdentity(true);
        composite.stageFor(1).add(member);

        var warnings = composite.ignoredSettingsWarnings();

        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("batchSize"), warnings.get(0));
        assertTrue(warnings.get(0).contains("enableDocumentTrackingByIdentity"), warnings.get(0));
    }

    @Test
    void the_member_of_a_nested_composite_is_reported_too() {
        var outer = new CompositeProjection("Outer");
        var inner = new CompositeProjection("Inner");
        var member = new FakeReplayMember("Member");
        member.options().batchSize(50);
        inner.stageFor(1).add(member);
        inner.options().batchSize(100);
        outer.stageFor(1).add(inner);

        var warnings = outer.ignoredSettingsWarnings();

        assertEquals(2, warnings.size());
        assertTrue(warnings.stream().anyMatch(x -> x.contains("'Inner'") && x.contains("'Outer'")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(x -> x.contains("'Member'") && x.contains("'Inner'")), warnings.toString());
    }

    // ---- JVM only

    @Test
    void keeping_members_on_a_composite_of_several_stages_is_reported() {
        var composite = new CompositeProjection("Composite");
        composite.keepUnchangedMembers(true);
        composite.stageFor(1).add(new FakeReplayMember("A"));
        composite.stageFor(2).add(new FakeReplayMember("B"));

        var warnings = composite.ignoredSettingsWarnings();

        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("'Composite'") && warnings.get(0).contains("keepUnchangedMembers"), warnings.get(0));
    }
}
