package org.sqlcj.cdi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.sqlcj.cdi.repositories.OrdersRepository;
import org.sqlcj.cdi.repositories.UsersRepository;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.build.compatible.spi.ObserverInfo;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanBuilder;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.se.SeContainer;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.enterprise.lang.model.declarations.MethodInfo;
import jakarta.enterprise.lang.model.declarations.ParameterInfo;
import jakarta.enterprise.lang.model.types.ClassType;
import jakarta.enterprise.lang.model.types.Type;
import jakarta.inject.Inject;
import jakarta.inject.Qualifier;
import jakarta.inject.Singleton;
import javax.sql.DataSource;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starts applications on Weld and checks which beans {@link SqlcjExtension}
 * adds to them. The container finds the extension as it does in an application,
 * through its services file.
 */
class SqlcjExtensionTest {

    @Test
    void shouldRegisterTheInjectedRepositoriesOverOneExecutor() {
        try (SeContainer container = start(Database.class, Service.class)) {
            Service service = container.select(Service.class).get();

            assertInstanceOf(JdbcQueryExecutor.class, service.users.executor());
            assertSame(service.users.executor(), service.orders.executor());
            assertSame(service.users, container.select(UsersRepository.class).get());
            assertEquals(
                List.of(1),
                service.users.executor().queryMany("Users", "One", "SELECT 1", List.of(), row -> row.getInt(1))
            );
        }
    }

    @Test
    void shouldRegisterARepositoryInjectedAsAnInstance() {
        try (SeContainer container = start(Database.class, LazyService.class)) {
            assertNotNull(container.select(LazyService.class).get().users.get());
        }
    }

    @Test
    void shouldRegisterARepositoryThatOnlyAnObserverMethodTakes() {
        try (SeContainer container = start(Database.class, Listener.class)) {
            container.select(Listener.class).get().signals.fire(new Signal());

            assertNotNull(Listener.received);
        }
    }

    @Test
    void shouldRegisterNothingThatNoBeanInjects() {
        try (SeContainer container = start(Database.class)) {
            assertTrue(container.select(UsersRepository.class).isUnsatisfied());
            assertTrue(container.select(QueryExecutor.class).isUnsatisfied());
        }
    }

    @Test
    void shouldRegisterAnExecutorThatOnlyTheApplicationInjects() {
        try (SeContainer container = start(Database.class, ExecutorUser.class)) {
            assertNotNull(container.select(ExecutorUser.class).get().executor);
        }
    }

    @Test
    void shouldUseTheExecutorOfTheApplication() {
        try (SeContainer container = start(OwnExecutor.class, Service.class)) {
            Service service = container.select(Service.class).get();

            assertSame(OwnExecutor.EXECUTOR, service.users.executor());
            assertSame(OwnExecutor.EXECUTOR, service.orders.executor());
        }
    }

    @Test
    void shouldUseTheRepositoryOfTheApplication() {
        try (SeContainer container = start(Database.class, OwnRepository.class, Service.class)) {
            Service service = container.select(Service.class).get();

            assertSame(OwnExecutor.EXECUTOR, service.users.executor());
            assertInstanceOf(JdbcQueryExecutor.class, service.orders.executor());
        }
    }

    /** One database is the extension's, the other one the application's. */
    @Test
    void shouldLeaveAQualifiedRepositoryToTheApplication() {
        try (SeContainer container = start(Database.class, SecondDatabase.class, TwoDatabases.class)) {
            TwoDatabases service = container.select(TwoDatabases.class).get();

            assertInstanceOf(JdbcQueryExecutor.class, service.first.executor());
            assertSame(OwnExecutor.EXECUTOR, service.second.executor());
        }

        assertThrows(RuntimeException.class, () -> start(Database.class, QualifiedOnly.class).close());
    }

    @Test
    void shouldLeaveAQualifiedParameterOfAnObserverMethodToTheApplication() {
        try (SeContainer container = start(SecondDatabase.class, QualifiedListener.class)) {
            container.select(QualifiedListener.class).get().signals.fire(new Signal());

            assertSame(OwnExecutor.EXECUTOR, QualifiedListener.received.executor());
            assertTrue(container.select(UsersRepository.class).isUnsatisfied());
            assertTrue(container.select(QueryExecutor.class).isUnsatisfied());
        }
    }

    /**
     * Quarkus throws for the declaration of an annotation whose class is missing.
     * Weld never shows such an annotation, so stubs stand for the container.
     */
    @Test
    void shouldRegisterAParameterWithAnAnnotationWhoseClassIsMissing() {
        ClassInfo repository = stub(
            ClassInfo.class,
            Map.of("name", UsersRepository.class.getName(), "hasAnnotation", true)
        );
        ClassType type = stub(ClassType.class, Map.of("declaration", repository));
        Type parameterType = stub(Type.class, Map.of("isParameterizedType", false, "isClass", true, "asClass", type));
        // Without a "declaration", the stub throws an IllegalStateException for it.
        AnnotationInfo missing = stub(AnnotationInfo.class, Map.of("name", "javax.annotation.Nonnull"));
        ParameterInfo parameter = stub(
            ParameterInfo.class,
            Map.of("type", parameterType, "annotations", List.of(missing))
        );
        MethodInfo method = stub(MethodInfo.class, Map.of("parameters", List.of(parameter)));
        ObserverInfo observer = stub(ObserverInfo.class, Map.of("isSynthetic", false, "observerMethod", method));
        SqlcjExtension extension = new SqlcjExtension();

        extension.collect(observer);

        assertEquals(List.of(repository, QueryExecutor.class), registeredTypes(extension));
    }

    @Test
    void shouldFailTheStartWithoutADataSource() {
        assertStartFails("on the DataSource bean without a qualifier, and there is none", Service.class);
    }

    /** Its bean is a client proxy, which calls the producer only when it is used. */
    @Test
    void shouldFailTheStartWithADataSourceThatCannotBeCreated() {
        assertStartFails(UnusableDatabase.MESSAGE, UnusableDatabase.class, Service.class);
    }

    @Test
    void shouldFailTheStartWithSeveralDataSources() {
        assertStartFails(
            "on the one DataSource bean without a qualifier, and there are several",
            Database.class,
            OtherDatabase.class,
            Service.class
        );
    }

    @Test
    void shouldFailTheStartWithSeveralExecutors() {
        assertStartFails(
            "on the one QueryExecutor bean without a qualifier, and there are several",
            OwnExecutor.class,
            OtherExecutor.class,
            Service.class
        );
    }

    private static void assertStartFails(String message, Class<?>... beans) {
        Throwable failure = assertThrows(RuntimeException.class, () -> start(beans).close());

        while (failure.getCause() != null && !String.valueOf(failure.getMessage()).contains(message)) {
            failure = failure.getCause();
        }

        assertTrue(String.valueOf(failure.getMessage()).contains(message), () -> "no '" + message + "'");
    }

    /** The types of the beans the extension adds, in their order. */
    private static List<Object> registeredTypes(SqlcjExtension extension) {
        List<Object> types = new ArrayList<>();
        SyntheticBeanBuilder<?> builder = proxy(SyntheticBeanBuilder.class, (self, method, arguments) -> {
            if (method.getName().equals("type")) {
                types.add(arguments[0]);
            }

            return self;
        });

        extension.register(stub(SyntheticComponents.class, Map.of("addBean", builder)));

        return types;
    }

    /**
     * Returns the given value for each method name, filtered by a predicate the
     * method takes, and throws for every other method.
     */
    private static <T> T stub(Class<T> type, Map<String, Object> values) {
        return proxy(type, (self, method, arguments) -> {
            Object value = values.get(method.getName());

            if (value == null) {
                throw new IllegalStateException(method + " has no value");
            }

            if (arguments != null && arguments[0] instanceof Predicate<?> predicate) {
                @SuppressWarnings("unchecked")
                Predicate<Object> filter = (Predicate<Object>) predicate;

                return ((List<?>) value).stream().filter(filter).toList();
            }

            return value;
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    private static SeContainer start(Class<?>... beans) {
        return SeContainerInitializer.newInstance().disableDiscovery().addBeanClasses(beans).initialize();
    }

    private static DataSource h2(String name) {
        JdbcDataSource dataSource = new JdbcDataSource();

        dataSource.setURL("jdbc:h2:mem:" + name);

        return dataSource;
    }

    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    @interface Second {
    }

    @ApplicationScoped
    static class Database {

        @Produces
        DataSource dataSource = h2("first");
    }

    @ApplicationScoped
    static class OtherDatabase {

        @Produces
        DataSource dataSource = h2("other");
    }

    @ApplicationScoped
    static class UnusableDatabase {

        static final String MESSAGE = "the data source is deactivated";

        @Produces
        @ApplicationScoped
        DataSource dataSource() {
            throw new IllegalStateException(MESSAGE);
        }
    }

    @ApplicationScoped
    static class OwnExecutor {

        static final QueryExecutor EXECUTOR = new JdbcQueryExecutor(h2("own"));

        @Produces
        QueryExecutor executor() {
            return EXECUTOR;
        }
    }

    @ApplicationScoped
    static class OtherExecutor {

        @Produces
        QueryExecutor executor() {
            return OwnExecutor.EXECUTOR;
        }
    }

    @ApplicationScoped
    static class OwnRepository {

        @Produces
        @Singleton
        UsersRepository users() {
            return new UsersRepository(OwnExecutor.EXECUTOR);
        }
    }

    @ApplicationScoped
    static class SecondDatabase {

        @Produces
        @Second
        UsersRepository users() {
            return new UsersRepository(OwnExecutor.EXECUTOR);
        }
    }

    @Singleton
    static class Service {

        @Inject
        UsersRepository users;

        @Inject
        OrdersRepository orders;
    }

    @Singleton
    static class LazyService {

        @Inject
        Instance<UsersRepository> users;
    }

    @Singleton
    static class ExecutorUser {

        @Inject
        QueryExecutor executor;
    }

    @Singleton
    static class TwoDatabases {

        @Inject
        UsersRepository first;

        @Inject
        @Second
        UsersRepository second;
    }

    @Singleton
    static class QualifiedOnly {

        @Inject
        @Second
        UsersRepository users;
    }

    static final class Signal {
    }

    @Singleton
    static class Listener {

        static UsersRepository received;

        @Inject
        Event<Signal> signals;

        void on(@Observes Signal signal, UsersRepository users) {
            received = users;
        }
    }

    @Singleton
    static class QualifiedListener {

        static UsersRepository received;

        @Inject
        Event<Signal> signals;

        void on(@Observes Signal signal, @Second UsersRepository users) {
            received = users;
        }
    }
}
