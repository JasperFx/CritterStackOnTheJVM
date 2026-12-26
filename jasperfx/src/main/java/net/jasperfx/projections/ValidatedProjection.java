package net.jasperfx.projections;

import java.util.List;

/**
 * A projection that checks itself against a store's options when the store is built. JasperFx's
 * {@code IValidatedProjection<T>}.
 *
 * <p>.NET asks only the projections that implement the interface for the options type at hand. A type argument
 * is erased here, so a projection says which options it validates against with {@link #optionsType()}.
 *
 * @param <T> the store's options type
 */
public interface ValidatedProjection<T> {
    /** The options type this projection validates against. */
    Class<T> optionsType();

    /** What is wrong with the projection under these options, one message each; empty when nothing is. */
    List<String> validateConfiguration(T options);
}
