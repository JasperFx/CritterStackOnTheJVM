package net.jasperfx.documents;

import java.util.List;

/**
 * The documents written by one committed unit of work: JasperFx's {@code IDocumentChangeSet}. Three collections and
 * nothing else, so a listener written against it works with every store.
 */
public interface DocumentChangeSet {
    /** Documents that were inserted. */
    List<Object> inserted();

    /** Documents that were updated, or upserted. */
    List<Object> updated();

    /**
     * The deletions, as descriptors and not as documents: a deletion by id never loaded a document to report.
     */
    List<DocumentDeletion> deleted();
}
