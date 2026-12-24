package net.jasperfx.documents;

/**
 * Which of the elements equal to the given one {@link PatchExpression#remove(String, Object, RemoveAction)} takes
 * out of a list: JasperFx's {@code RemoveAction}. The constants keep .NET's order, since a patch carries the ordinal.
 */
public enum RemoveAction {
    /** Only the first element equal to the given one. The default. */
    REMOVE_FIRST,

    /** Every element equal to the given one. */
    REMOVE_ALL
}
