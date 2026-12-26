package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.sql.init.dependency.DatabaseInitializationDependencyConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import javax.sql.DataSource;

/**
 * Auto-configuration of one {@link DocumentStore} on the application's {@code DataSource}, its schema at startup, the
 * {@link CommandPipeline}, and in the transaction mode {@code joined} the {@link DocumentSession} of the current
 * transaction.
 *
 * <p>A {@code DocumentStore} bean of the application's replaces the starter's, and everything here then works with
 * that one. A second store lives beside the starter's as {@code @Bean(defaultCandidate = false)} with a qualifier,
 * as a second {@code DataSource} does in Boot.
 */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnClass({ DocumentStore.class, DataSource.class })
@EnableConfigurationProperties(CritterStackProperties.class)
@Import({ StoreConfigurations.StoreOnItsOwnPool.class, StoreConfigurations.StoreOnTheApplicationsDataSource.class,
    StoreConfigurations.StoreServices.class, DatabaseInitializationDependencyConfigurer.class })
public final class CritterStackAutoConfiguration { }
