package org.sqlcj.cdi;

import org.sqlcj.runtime.GeneratedRepository;
import org.sqlcj.runtime.QueryExecutor;

import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.build.compatible.spi.BeanInfo;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Discovery;
import jakarta.enterprise.inject.build.compatible.spi.InjectionPointInfo;
import jakarta.enterprise.inject.build.compatible.spi.ObserverInfo;
import jakarta.enterprise.inject.build.compatible.spi.Registration;
import jakarta.enterprise.inject.build.compatible.spi.ScannedClasses;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.enterprise.lang.model.declarations.ParameterInfo;
import jakarta.enterprise.lang.model.types.Type;
import jakarta.inject.Qualifier;
import jakarta.inject.Singleton;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Registers each generated repository an application injects as a singleton
 * bean, and one {@link QueryExecutor} for them to run on.
 *
 * <p>The repositories are found by the injection points that ask for them, not
 * by a scan: a generated class carries no annotation that makes it a bean, so a
 * container that discovers only annotated classes never sees it. A repository
 * that no bean injects is therefore not registered.
 *
 * <p>What the application declares itself wins. No bean is added for a type
 * that a bean of the application already provides with the default qualifier,
 * and an injection point with a qualifier of its own is left to the
 * application.
 *
 * <p>It uses only the build compatible extensions of CDI Lite, which Quarkus
 * runs while it builds the application and a Jakarta EE server while it deploys
 * it.
 */
public final class SqlcjExtension implements BuildCompatibleExtension {

    /** The name of the {@code Class} parameter {@link RepositoryCreator} reads. */
    static final String REPOSITORY = "repository";

    /** The generated repositories injected with the default qualifier, by name. */
    private final Map<String, ClassInfo> injectedRepositories = new TreeMap<>();

    /** The names of the classes the application has a default-qualified bean for. */
    private final Set<String> provided = new HashSet<>();

    private boolean executorInjected;

    /** Called by the container. */
    public SqlcjExtension() {
    }

    @Discovery
    public void addExecutorDependencies(ScannedClasses classes) {
        classes.add(ExecutorDependencies.class.getName());
    }

    @Registration(types = Object.class)
    public void collect(BeanInfo bean) {
        // Its own injection points ask for an executor only if there is one.
        if (bean.isClassBean() && bean.declaringClass().name().equals(ExecutorDependencies.class.getName())) {
            return;
        }

        for (InjectionPointInfo injectionPoint : bean.injectionPoints()) {
            if (isDefault(injectionPoint.qualifiers())) {
                collectInjected(injectionPoint.type());
            }
        }

        if (isDefault(bean.qualifiers())) {
            for (Type type : bean.types()) {
                if (type.isClass()) {
                    provided.add(type.asClass().declaration().name());
                }
            }
        }
    }

    /**
     * The parameters of an observer method beside the event are injection points
     * that its bean does not list. Their annotations are not only qualifiers.
     */
    @Registration(types = Object.class)
    public void collect(ObserverInfo observer) {
        if (!observer.isSynthetic()) {
            for (ParameterInfo parameter : observer.observerMethod().parameters()) {
                Collection<AnnotationInfo> qualifiers = parameter.annotations(SqlcjExtension::isQualifier);

                if (isDefault(qualifiers)) {
                    collectInjected(parameter.type());
                }
            }
        }
    }

    @Synthesis
    public void register(SyntheticComponents components) {
        injectedRepositories.keySet().removeAll(provided);

        injectedRepositories.values()
            .forEach(
                repository -> components.addBean(Object.class)
                    .type(repository)
                    .scope(Singleton.class)
                    .withParam(REPOSITORY, repository)
                    .createWith(RepositoryCreator.class)
            );

        boolean executorNeeded = executorInjected || !injectedRepositories.isEmpty();

        if (executorNeeded && !provided.contains(QueryExecutor.class.getName())) {
            components.addBean(QueryExecutor.class)
                .type(QueryExecutor.class)
                .scope(Singleton.class)
                .createWith(QueryExecutorCreator.class);
        }
    }

    /** Looks into the type arguments too, for {@code Instance<UserRepository>}. */
    private void collectInjected(Type type) {
        if (type.isParameterizedType()) {
            type.asParameterizedType().typeArguments().forEach(this::collectInjected);
        } else if (type.isClass()) {
            ClassInfo declaration = type.asClass().declaration();

            if (declaration.hasAnnotation(GeneratedRepository.class)) {
                injectedRepositories.put(declaration.name(), declaration);
            } else if (declaration.name().equals(QueryExecutor.class.getName())) {
                executorInjected = true;
            }
        }
    }

    /**
     * Java allows an annotation whose class is not on the class path. Quarkus
     * throws for the declaration of one, and it cannot be a qualifier.
     */
    private static boolean isQualifier(AnnotationInfo annotation) {
        try {
            return annotation.declaration().hasAnnotation(Qualifier.class);
        } catch (IllegalStateException e) {
            return false;
        }
    }

    private static boolean isDefault(Collection<AnnotationInfo> qualifiers) {
        return qualifiers.isEmpty()
            || qualifiers.stream().anyMatch(qualifier -> qualifier.name().equals(Default.class.getName()));
    }
}
