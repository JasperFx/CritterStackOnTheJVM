package net.jasperfx.projections;

import java.util.Collection;

/**
 * A projection that writes to tables of its own says which. JasperFx's {@code IPublishesTables}: the names are
 * what a rebuild empties, each as the store writes a table's name.
 */
public interface PublishesTables {
    Collection<String> publishedTableNames();
}
