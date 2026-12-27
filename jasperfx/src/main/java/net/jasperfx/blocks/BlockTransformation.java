package net.jasperfx.blocks;

/** What a stage in front of a block makes of one item. Null drops the item. */
@FunctionalInterface
public interface BlockTransformation<T, R> {
    R transform(T item) throws Exception;
}
