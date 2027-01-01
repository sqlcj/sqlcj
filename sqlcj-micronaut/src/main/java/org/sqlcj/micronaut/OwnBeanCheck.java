package org.sqlcj.micronaut;

import io.micronaut.context.BeanContext;
import io.micronaut.context.annotation.Context;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.sqlcj.runtime.GeneratedRepository;
import org.sqlcj.runtime.QueryExecutor;

import jakarta.annotation.PostConstruct;
import java.util.Collection;

/**
 * Fails the start of an application that declares an executor or a repository
 * of its own that has no name and replaces nothing. The {@code @Primary} bean
 * of this module would be injected in its place, and nothing would say so. If
 * it is {@code @Primary} too, each injection would fail as ambiguous.
 *
 * <p>A bean that takes the place of this module's is {@code @Primary} and has
 * {@code @Replaces} with {@code qualifier = Primary.class}.
 */
@Context
final class OwnBeanCheck {

    private final BeanContext context;

    OwnBeanCheck(BeanContext context) {
        this.context = context;
    }

    @PostConstruct
    void check() {
        check(QueryExecutor.class);

        for (BeanDefinition<?> repository : generatedRepositories()) {
            check(repository.getBeanType());
        }
    }

    private Collection<? extends BeanDefinition<?>> generatedRepositories() {
        return context.getBeanDefinitions(Qualifiers.byStereotype(GeneratedRepository.class));
    }

    private void check(Class<?> type) {
        Collection<? extends BeanDefinition<?>> definitions = context.getBeanDefinitions(type);

        if (definitions.size() < 2) {
            return;
        }

        long primaries = definitions.stream().filter(BeanDefinition::isPrimary).count();

        for (BeanDefinition<?> definition : definitions) {
            Class<?> declaringType = definition.getDeclaringType().orElse(definition.getBeanType());
            boolean ownedBySqlcj = declaringType == SqlcjFactory.class || declaringType == type;
            boolean onlyPrimary = definition.isPrimary() && primaries == 1;

            // For a bean that is only @Primary, the declared qualifier is null.
            if (!ownedBySqlcj && !onlyPrimary && definition.getDeclaredQualifier() == null) {
                throw new IllegalStateException(
                    ("%s declares a %s, but sqlcj already provides one. To use it in place of that one, add @Primary "
                        + "and @Replaces(value = %s.class, qualifier = Primary.class). If it is for another database, "
                        + "add @Named.").formatted(
                            declaringType.getName(),
                            type.getSimpleName(),
                            type.getSimpleName()
                        )
                );
            }
        }
    }
}
