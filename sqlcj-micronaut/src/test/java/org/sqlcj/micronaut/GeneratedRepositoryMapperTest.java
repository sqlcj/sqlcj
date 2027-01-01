package org.sqlcj.micronaut;

import io.micronaut.context.annotation.Primary;
import io.micronaut.core.annotation.AnnotationValue;
import io.micronaut.inject.annotation.AnnotationMapper;
import org.junit.jupiter.api.Test;
import org.sqlcj.runtime.GeneratedRepository;

import jakarta.inject.Singleton;
import java.util.List;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Micronaut project of the Maven plugin's integration tests compiles
 * generated repositories with the mapper.
 */
class GeneratedRepositoryMapperTest {

    @Test
    void shouldMakeAGeneratedRepositoryAPrimarySingleton() {
        List<AnnotationValue<?>> mapped = new GeneratedRepositoryMapper()
            .map(AnnotationValue.builder(GeneratedRepository.class).build(), null);

        assertEquals(
            List.of(Singleton.class.getName(), Primary.class.getName()),
            mapped.stream().map(AnnotationValue::getAnnotationName).toList()
        );
    }

    @Test
    void shouldBeFoundByTheAnnotationProcessor() {
        assertTrue(
            ServiceLoader.load(AnnotationMapper.class)
                .stream()
                .anyMatch(provider -> provider.type() == GeneratedRepositoryMapper.class)
        );
    }
}
