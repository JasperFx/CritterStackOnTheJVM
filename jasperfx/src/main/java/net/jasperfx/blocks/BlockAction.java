package net.jasperfx.blocks;

/** What a {@link Block} does with one item. It may block, and it may throw: see {@link BlockBase#onError}. */
@FunctionalInterface
public interface BlockAction<T> {
    void execute(T item) throws Exception;
}
