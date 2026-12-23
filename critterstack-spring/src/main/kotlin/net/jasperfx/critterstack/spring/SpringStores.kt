package net.jasperfx.critterstack.spring

import net.jasperfx.marten.DocumentStore
import org.springframework.beans.factory.BeanFactory

/**
 * The store of a Spring application, for its tests and its tooling (#35): Marten's `HostExtensions`
 * (`host.DocumentStore()`, `host.CleanAllMartenDataAsync()`), with a Spring `BeanFactory`, which every
 * `ApplicationContext` is, in the place of the .NET host.
 *
 * ```java
 * @BeforeEach
 * void emptyTheStore(@Autowired ApplicationContext context) {
 *     SpringStores.cleanAllMartenData(context);
 * }
 * ```
 *
 * Nothing here needs JUnit or Spring's test module, so it lives beside the integration itself. From Kotlin the same
 * calls are extensions: `context.documentStore()`, `context.cleanAllMartenData()`.
 */
object SpringStores {
    /** The application's one [DocumentStore] bean. Spring's own error says so when there is none, or more than one. */
    @JvmStatic
    fun documentStore(beans: BeanFactory): DocumentStore = beans.getBean(DocumentStore::class.java)

    /** The [DocumentStore] bean named [beanName], for an application with several stores: Marten's `DocumentStore<T>()`. */
    @JvmStatic
    fun documentStore(beans: BeanFactory, beanName: String): DocumentStore = beans.getBean(beanName, DocumentStore::class.java)

    /**
     * Delete every document and every event of the application's store, keeping its tables: Marten's
     * `CleanAllMartenDataAsync()`. What a test calls before it runs.
     */
    @JvmStatic
    fun cleanAllMartenData(beans: BeanFactory) = cleanAll(documentStore(beans))

    /** [cleanAllMartenData] for the store bean named [beanName]: Marten's `CleanAllMartenDataAsync<T>()`. */
    @JvmStatic
    fun cleanAllMartenData(beans: BeanFactory, beanName: String) = cleanAll(documentStore(beans, beanName))

    private fun cleanAll(store: DocumentStore) {
        val clean = store.advanced.clean
        clean.deleteAllDocuments()
        clean.deleteAllEventData()
    }
}

/** The application's one [DocumentStore] bean: [SpringStores.documentStore]. */
fun BeanFactory.documentStore(): DocumentStore = SpringStores.documentStore(this)

/** The [DocumentStore] bean named [beanName]: [SpringStores.documentStore]. */
fun BeanFactory.documentStore(beanName: String): DocumentStore = SpringStores.documentStore(this, beanName)

/** Delete every document and every event of the application's store: [SpringStores.cleanAllMartenData]. */
fun BeanFactory.cleanAllMartenData() = SpringStores.cleanAllMartenData(this)

/** [cleanAllMartenData] for the store bean named [beanName]. */
fun BeanFactory.cleanAllMartenData(beanName: String) = SpringStores.cleanAllMartenData(this, beanName)
