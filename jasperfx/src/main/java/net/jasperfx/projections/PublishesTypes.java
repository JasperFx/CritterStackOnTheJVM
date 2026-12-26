package net.jasperfx.projections;

import java.util.Collection;

/**
 * A projection that writes documents of types of its own choosing says which. JasperFx's
 * {@code IPublishesTypes}: the types are what a rebuild tears down, and what tells the store which shards feed a
 * document type.
 */
public interface PublishesTypes {
    Collection<Class<?>> publishedTypes();
}
