package dev.keynest.manager.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.syntax.elements.GivenClassesConjunction;
import com.tngtech.archunit.library.dependencies.SliceRule;
import dev.keynest.architecturefixtures.alpha.CycleAlpha;
import dev.keynest.architecturefixtures.api.FixtureRoutes;
import dev.keynest.architecturefixtures.auth.VaultDependentAuthHelper;
import dev.keynest.architecturefixtures.beta.CycleBeta;
import dev.keynest.architecturefixtures.vault.ApiDependentVaultHelper;
import dev.keynest.architecturefixtures.vault.FixtureVaultController;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RestController;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Package-structure rules for Manager production bytecode (#392). Each rule is built from a root package so the
 * negative fixtures can live outside the application's component-scan root.
 */
class ArchitectureSliceRulesTest {

  private static final String MANAGER = "dev.keynest.manager";
  private static final String FIXTURES = "dev.keynest.architecturefixtures";
  private static final JavaClasses PRODUCTION = productionClasses();

  private static JavaClasses productionClasses() {
    ImportOption withoutTests = new ImportOption.DoNotIncludeTests();
    return new ClassFileImporter().withImportOption(withoutTests).importPackages(MANAGER);
  }

  private static String[] packages(String root, String... names) {
    return Stream.of(names).map(name -> root + "." + name + "..").toArray(String[]::new);
  }

  /**
   * The api and config edge packages still reference feature controllers (route catalog, wiring) while those
   * controllers use route constants, so dependencies to or from the edge are excluded until that is refactored.
   */
  static ArchRule domainPackagesAreFreeOfCycles(String root) {
    DescribedPredicate<JavaClass> edge = resideInAnyPackage(root + ".api..", root + ".config..");
    DescribedPredicate<JavaClass> any = DescribedPredicate.alwaysTrue();
    SliceRule rule = slices().matching(root + ".(*)..").should().beFreeOfCycles();
    return rule.ignoreDependency(edge, any).ignoreDependency(any, edge);
  }

  static ArchRule featuresDoNotDependOnVault(String root) {
    String reason = "authentication, notification and AI features must not reach into Vault internals";
    String[] packages = packages(root, "ai", "notification", "auth");
    GivenClassesConjunction features = noClasses().that().resideInAnyPackage(packages);
    ArchRule rule = features.should().dependOnClassesThat().resideInAPackage(root + ".vault..");
    return rule.because(reason).allowEmptyShould(false);
  }

  static ArchRule onlyControllersUseHttpEdge(String root) {
    String reason = "only feature controllers may use HTTP edge types such as route constants";
    String[] packages = packages(root, "ai", "auth", "notification", "policy", "security", "tools", "vault");
    GivenClassesConjunction inFeatures = noClasses().that().resideInAnyPackage(packages);
    GivenClassesConjunction helpers = inFeatures.and().areNotAnnotatedWith(RestController.class);
    ArchRule rule = helpers.should().dependOnClassesThat().resideInAPackage(root + ".api..");
    return rule.because(reason).allowEmptyShould(false);
  }

  @Test
  void productionImportCoversFeaturesAndExcludesFixtures() {
    assertThat(PRODUCTION.containPackage(MANAGER + ".auth")).isTrue();
    assertThat(PRODUCTION.containPackage(MANAGER + ".vault")).isTrue();
    assertThat(PRODUCTION.containPackage(MANAGER + ".api")).isTrue();
    assertThat(PRODUCTION).noneMatch(type -> type.getPackageName().contains("architecturefixtures"));
  }

  @Test
  void domainPackagesAreFreeOfCycles() {
    domainPackagesAreFreeOfCycles(MANAGER).check(PRODUCTION);
  }

  @Test
  void featuresDoNotDependOnVault() {
    featuresDoNotDependOnVault(MANAGER).check(PRODUCTION);
  }

  @Test
  void onlyControllersUseHttpEdge() {
    onlyControllersUseHttpEdge(MANAGER).check(PRODUCTION);
  }

  @Test
  void rejectsCycleBetweenDomainPackages() {
    JavaClasses cycle = new ClassFileImporter().importClasses(CycleAlpha.class, CycleBeta.class);
    ArchRule rule = domainPackagesAreFreeOfCycles(FIXTURES);
    assertThatThrownBy(() -> rule.check(cycle)).isInstanceOf(AssertionError.class).hasMessageContaining("Cycle");
  }

  @Test
  void ignoresCycleThroughHttpEdge() {
    JavaClasses edgeLoop = new ClassFileImporter().importClasses(FixtureRoutes.class, FixtureVaultController.class);
    domainPackagesAreFreeOfCycles(FIXTURES).check(edgeLoop);
  }

  @Test
  void rejectsFeatureDependencyOnVault() {
    JavaClasses badAuth = new ClassFileImporter().importClasses(VaultDependentAuthHelper.class);
    ArchRule rule = featuresDoNotDependOnVault(FIXTURES);
    String target = FixtureVaultController.class.getName();
    assertThatThrownBy(() -> rule.check(badAuth)).isInstanceOf(AssertionError.class).hasMessageContaining(target);
  }

  @Test
  void rejectsNonControllerDependencyOnHttpEdge() {
    JavaClasses badHelper = new ClassFileImporter().importClasses(ApiDependentVaultHelper.class);
    ArchRule rule = onlyControllersUseHttpEdge(FIXTURES);
    String target = FixtureRoutes.class.getName();
    assertThatThrownBy(() -> rule.check(badHelper)).isInstanceOf(AssertionError.class).hasMessageContaining(target);
  }

  @Test
  void allowsControllerDependencyOnHttpEdge() {
    ClassFileImporter importer = new ClassFileImporter();
    JavaClasses compliant = importer.importClasses(FixtureVaultController.class, VaultDependentAuthHelper.class);
    onlyControllersUseHttpEdge(FIXTURES).check(compliant);
  }

  @Test
  void emptySelectionsFailInsteadOfPassingSilently() {
    JavaClasses unrelated = new ClassFileImporter().importClasses(String.class);
    for (ArchRule rule : List.of(featuresDoNotDependOnVault(MANAGER), onlyControllersUseHttpEdge(MANAGER))) {
      assertThatThrownBy(() -> rule.check(unrelated)).isInstanceOf(AssertionError.class);
    }
  }
}
