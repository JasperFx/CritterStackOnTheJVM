package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.List;
import net.jasperfx.projections.IdentityAccess;
import net.jasperfx.projections.IdentityAccessClass;

/**
 * The record of every grouping rule a slicer was given, from which the projection says how it finds the events
 * of one identity. JasperFx's {@code IdentityRuleLog}; the rules are written as the JVM's calls.
 */
public final class IdentityRuleLog {
    private record Rule(IdentityAccessClass accessClass, String text) {
    }

    /** How a custom grouping is named in a reason. */
    static final String CUSTOM_GROUPING = "custom grouping";

    private final List<Rule> rules = new ArrayList<>();
    // the scan-only rules that are identity()/identities() functions, as opposed to custom groupings
    private int functions;
    private final List<Class<?>> tagTypes = new ArrayList<>();

    public boolean hasStreamRules() {
        return rules.stream().anyMatch(x -> x.accessClass() == IdentityAccessClass.STREAM);
    }

    /** The tag types of the rules by tag, each once, in the order declared. */
    public List<Class<?>> tagTypes() { return List.copyOf(tagTypes); }

    public void stream(Class<?> eventType) {
        rules.add(new Rule(IdentityAccessClass.STREAM, "identityFromStream(" + shortName(eventType) + ".class)"));
    }

    public void tag(Class<?> tagType) {
        rules.add(new Rule(IdentityAccessClass.TAG, "identityFromTag(" + shortName(tagType) + ".class)"));
        if (!tagTypes.contains(tagType)) tagTypes.add(tagType);
    }

    /** A rule that is a function of the event, which JasperFx calls a delegate. */
    public void function(String rule) {
        rules.add(new Rule(IdentityAccessClass.SCAN_ONLY, rule));
        functions++;
    }

    public void customGrouping(String rule) {
        rules.add(new Rule(IdentityAccessClass.SCAN_ONLY, rule));
    }

    public IdentityAccess classify() {
        if (rules.isEmpty()) {
            return IdentityAccess.scanOnly("The projection has no grouping rules this slicer can see.");
        }

        var scanOnly = rules.stream().filter(x -> x.accessClass() == IdentityAccessClass.SCAN_ONLY).map(Rule::text).toList();
        if (!scanOnly.isEmpty()) {
            // "X is a function, which", "X and Y are functions, which", "X, Y and Z are functions, which"
            var subject = sentenceList(scanOnly);
            var what = functions != scanOnly.size() ? subject
                : scanOnly.size() == 1 ? subject + " is a function, which"
                : subject + " are functions, which";
            // a sentence starts with a capital, except where it starts with the name of a call, which is written
            // as the code writes it
            var sentence = what.startsWith(CUSTOM_GROUPING) ? Character.toUpperCase(what.charAt(0)) + what.substring(1) : what;
            return IdentityAccess.scanOnly(sentence
                + " can't be inverted to find one identity's events. Declare the grouping with identityFromStream(eventType)"
                + " or identityFromTag(tagType) instead, or turn on the slice index with useSliceIndex().");
        }

        var all = String.join(", ", rules.stream().map(Rule::text).toList());
        return rules.stream().anyMatch(x -> x.accessClass() == IdentityAccessClass.TAG)
            ? new IdentityAccess(IdentityAccessClass.TAG, "Every grouping rule is declared by stream or by tag: " + all + ".")
            : new IdentityAccess(IdentityAccessClass.STREAM, "Every grouping rule is declared by stream: " + all + ".");
    }

    // "A", "A and B", "A, B and C"
    private static String sentenceList(List<String> items) {
        return items.size() == 1
            ? items.get(0)
            : String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
    }

    /** A class's name as code writes it, without its package: {@code Outer.Inner} for a nested class. */
    static String shortName(Class<?> type) {
        var enclosing = type.getEnclosingClass();
        return enclosing == null ? type.getSimpleName() : shortName(enclosing) + "." + type.getSimpleName();
    }
}
