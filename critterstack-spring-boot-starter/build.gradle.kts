// critterstack-spring-boot-starter (#12): what an application puts on its classpath. An empty jar: the
// auto-configuration, the store and Boot's JDBC starter (HikariCP, the DataSource and its transaction manager).
plugins { `java-library` }

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

dependencies {
    api(project(":critterstack-spring-boot-autoconfigure"))
    api(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    api("org.springframework.boot:spring-boot-starter-jdbc")
}

configurations.all { exclude(group = "org.slf4j", module = "slf4j-nop") }
