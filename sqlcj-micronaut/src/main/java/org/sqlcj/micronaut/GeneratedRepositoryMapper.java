package org.sqlcj.micronaut;

import io.micronaut.context.annotation.Primary;
import io.micronaut.core.annotation.AnnotationValue;
import io.micronaut.inject.annotation.TypedAnnotationMapper;
import io.micronaut.inject.visitor.VisitorContext;
import org.sqlcj.runtime.GeneratedRepository;

import jakarta.inject.Singleton;
import java.util.List;

/**
 * Tells Micronaut's annotation processor to treat a class sqlcj generated as if
 * it were a {@code @Singleton}, so it becomes a bean while the application is
 * compiled and is created without reflection.
 *
 * <p>It is {@code @Primary} too. Micronaut also injects a named bean where no
 * name is asked for, so without it, a second repository of the same type for
 * another database would be ambiguous, or take the first one's place.
 * {@link OwnBeanCheck} reports a bean this would hide.
 */
public final class GeneratedRepositoryMapper implements TypedAnnotationMapper<GeneratedRepository> {

    /** Called by the annotation processor. */
    public GeneratedRepositoryMapper() {
    }

    @Override
    public Class<GeneratedRepository> annotationType() {
        return GeneratedRepository.class;
    }

    @Override
    public List<AnnotationValue<?>> map(AnnotationValue<GeneratedRepository> annotation, VisitorContext context) {
        return List.of(
            AnnotationValue.builder(Singleton.class).build(),
            AnnotationValue.builder(Primary.class).build()
        );
    }
}
