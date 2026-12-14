package dev.keynest.manager.instance;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.annotation.Annotation;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * With the keyring on, a Spring context renews the installation claim and exits the process when the claim is lost
 * (ADR-0027 §8). A cached context whose PostgreSQL container has stopped would lose its claim and stop the whole test
 * JVM, so every container-backed Spring test closes its context after the class, before its container stops.
 */
class ContainerContextLifecycleTest {
  @Test
  void containerBackedSpringTestsCloseTheirContextBeforeTheContainerStops() {
    List<JavaClass> tests = new ClassFileImporter().withImportOption(ImportOption.Predefined.ONLY_INCLUDE_TESTS)
      .importPackages("dev.keynest.manager").stream()
      .filter(type -> type.isAnnotatedWith(SpringBootTest.class) && type.isAnnotatedWith(Testcontainers.class))
      .toList();

    assertThat(tests).isNotEmpty();
    for (JavaClass test : tests) {
      Class<?> type = test.reflect();
      assertThat(type.isAnnotationPresent(DirtiesContext.class)).as(test.getName()).isTrue();
      // JUnit runs afterAll callbacks in reverse order of registration: the Spring extension must come second, so
      // the context closes before the Testcontainers extension stops the container.
      List<Class<? extends Annotation>> order = Arrays.stream(type.getDeclaredAnnotations())
        .map(Annotation::annotationType).toList();
      assertThat(order.indexOf(Testcontainers.class)).as(test.getName())
        .isLessThan(order.indexOf(SpringBootTest.class));
    }
  }
}
