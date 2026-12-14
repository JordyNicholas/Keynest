package dev.keynest.manager.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.syntax.elements.GivenClassesConjunction;
import dev.keynest.architecturefixtures.alpha.CycleAlpha;
import dev.keynest.architecturefixtures.api.FixtureRoutes;
import dev.keynest.architecturefixtures.auth.VaultDependentAuthHelper;
import dev.keynest.architecturefixtures.beta.CycleBeta;
import dev.keynest.architecturefixtures.config.RouteAwareSettings;
import dev.keynest.architecturefixtures.http.FixtureHttpPaths;
import dev.keynest.architecturefixtures.mcp.NewFeatureRouteUser;
import dev.keynest.architecturefixtures.vault.ApiDependentVaultHelper;
import dev.keynest.architecturefixtures.vault.EdgeLoopController;
import dev.keynest.architecturefixtures.vault.FixtureVaultController;
import dev.keynest.architecturefixtures.vault.HttpDependentVaultHelper;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RestController;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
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

  /** Every Manager package, including the api edge, http primitives and config, is free of cycles (#393). */
  static ArchRule packagesAreFreeOfCycles(String root) {
    return slices().matching(root + ".(*)..").should().beFreeOfCycles();
  }

  static ArchRule featuresDoNotDependOnVault(String root) {
    String reason = "authentication, notification and AI features must not reach into Vault internals";
    String[] packages = packages(root, "ai", "notification", "auth");
    GivenClassesConjunction features = noClasses().that().resideInAnyPackage(packages);
    ArchRule rule = features.should().dependOnClassesThat().resideInAPackage(root + ".vault..");
    return rule.because(reason).allowEmptyShould(false);
  }

  /** Any class in the application other than the api edge, http primitives and config is a feature. */
  private static DescribedPredicate<JavaClass> feature(String root) {
    DescribedPredicate<JavaClass> edge = resideInAnyPackage(packages(root, "api", "http", "config"));
    return resideInAPackage(root + "..").and(not(edge)).and(not(resideInAPackage(root)))
      .as("feature classes under " + root);
  }

  static ArchRule featuresDoNotDependOnApi(String root) {
    String reason = "the api package is the HTTP edge that depends on features, never the other way round";
    ArchRule rule = noClasses().that(feature(root)).should().dependOnClassesThat().resideInAPackage(root + ".api..");
    return rule.because(reason).allowEmptyShould(false);
  }

  static ArchRule onlyControllersUseHttpTypes(String root) {
    String reason = "only feature controllers may use HTTP primitives such as route constants";
    GivenClassesConjunction helpers = noClasses().that(feature(root)).and().areNotAnnotatedWith(RestController.class);
    ArchRule rule = helpers.should().dependOnClassesThat().resideInAPackage(root + ".http..");
    return rule.because(reason).allowEmptyShould(false);
  }

  static ArchRule configIsALeaf(String root) {
    String reason = "configuration properties and core beans may depend only on config and code outside the app";
    DescribedPredicate<JavaClass> outside = resideInAPackage(root + "..").and(not(resideInAPackage(root + ".config..")))
      .as("other application packages");
    GivenClassesConjunction config = noClasses().that().resideInAPackage(root + ".config..");
    return config.should().dependOnClassesThat(outside).because(reason).allowEmptyShould(false);
  }

  /** ADR-0027: job leases and the installation claim sit below every feature, next to config. */
  static ArchRule leafBesideConfig(String root, String leaf) {
    String reason = "shared instance coordination may depend only on config and code outside the app";
    DescribedPredicate<JavaClass> outside = resideInAPackage(root + "..").and(not(resideInAPackage(root + ".config..")))
      .and(not(resideInAPackage(root + "." + leaf + ".."))).as("other application packages");
    return noClasses().that().resideInAPackage(root + "." + leaf + "..").should().dependOnClassesThat(outside)
      .because(reason).allowEmptyShould(false);
  }

  @Test
  void instanceCoordinationDependsOnlyOnConfig() {
    leafBesideConfig(MANAGER, "instance").check(PRODUCTION);
    leafBesideConfig(MANAGER, "jobs").check(PRODUCTION);
  }

  @Test
  void productionImportCoversFeaturesAndExcludesFixtures() {
    assertThat(PRODUCTION.containPackage(MANAGER + ".auth")).isTrue();
    assertThat(PRODUCTION.containPackage(MANAGER + ".vault")).isTrue();
    assertThat(PRODUCTION.containPackage(MANAGER + ".api")).isTrue();
    assertThat(PRODUCTION.containPackage(MANAGER + ".http")).isTrue();
    assertThat(PRODUCTION.containPackage(MANAGER + ".config")).isTrue();
    assertThat(PRODUCTION).noneMatch(type -> type.getPackageName().contains("architecturefixtures"));
  }

  @Test
  void packagesAreFreeOfCycles() {
    packagesAreFreeOfCycles(MANAGER).check(PRODUCTION);
  }

  @Test
  void featuresDoNotDependOnVault() {
    featuresDoNotDependOnVault(MANAGER).check(PRODUCTION);
  }

  @Test
  void featuresDoNotDependOnApi() {
    featuresDoNotDependOnApi(MANAGER).check(PRODUCTION);
  }

  @Test
  void onlyControllersUseHttpTypes() {
    onlyControllersUseHttpTypes(MANAGER).check(PRODUCTION);
  }

  @Test
  void configIsALeaf() {
    configIsALeaf(MANAGER).check(PRODUCTION);
  }

  @Test
  void rejectsCycleBetweenDomainPackages() {
    JavaClasses cycle = new ClassFileImporter().importClasses(CycleAlpha.class, CycleBeta.class);
    ArchRule rule = packagesAreFreeOfCycles(FIXTURES);
    assertThatThrownBy(() -> rule.check(cycle)).isInstanceOf(AssertionError.class).hasMessageContaining("Cycle");
  }

  @Test
  void rejectsCycleThroughHttpEdge() {
    JavaClasses edgeLoop = new ClassFileImporter().importClasses(FixtureRoutes.class, FixtureVaultController.class,
      EdgeLoopController.class);
    ArchRule rule = packagesAreFreeOfCycles(FIXTURES);
    assertThatThrownBy(() -> rule.check(edgeLoop)).isInstanceOf(AssertionError.class).hasMessageContaining("Cycle");
    assertThatThrownBy(() -> featuresDoNotDependOnApi(FIXTURES).check(edgeLoop)).isInstanceOf(AssertionError.class)
      .hasMessageContaining(EdgeLoopController.class.getName());
  }

  @Test
  void edgeToControllerToHttpIsAcyclic() {
    JavaClasses layered = new ClassFileImporter().importClasses(FixtureRoutes.class, FixtureVaultController.class,
      FixtureHttpPaths.class);
    packagesAreFreeOfCycles(FIXTURES).check(layered);
  }

  @Test
  void rejectsFeatureDependencyOnVault() {
    JavaClasses badAuth = new ClassFileImporter().importClasses(VaultDependentAuthHelper.class);
    ArchRule rule = featuresDoNotDependOnVault(FIXTURES);
    String target = FixtureVaultController.class.getName();
    assertThatThrownBy(() -> rule.check(badAuth)).isInstanceOf(AssertionError.class).hasMessageContaining(target);
  }

  @Test
  void rejectsFeatureDependencyOnApiEdge() {
    JavaClasses badHelper = new ClassFileImporter().importClasses(ApiDependentVaultHelper.class);
    ArchRule rule = featuresDoNotDependOnApi(FIXTURES);
    String target = FixtureRoutes.class.getName();
    assertThatThrownBy(() -> rule.check(badHelper)).isInstanceOf(AssertionError.class).hasMessageContaining(target);
  }

  @Test
  void newTopLevelPackagesAreCoveredAsFeatures() {
    JavaClasses newPackage = new ClassFileImporter().importClasses(NewFeatureRouteUser.class);
    ArchRule rule = featuresDoNotDependOnApi(FIXTURES);
    String target = FixtureRoutes.class.getName();
    assertThatThrownBy(() -> rule.check(newPackage)).isInstanceOf(AssertionError.class).hasMessageContaining(target);
  }

  @Test
  void rejectsNonControllerDependencyOnHttpTypes() {
    JavaClasses badHelper = new ClassFileImporter().importClasses(HttpDependentVaultHelper.class);
    ArchRule rule = onlyControllersUseHttpTypes(FIXTURES);
    String target = FixtureHttpPaths.class.getName();
    assertThatThrownBy(() -> rule.check(badHelper)).isInstanceOf(AssertionError.class).hasMessageContaining(target);
  }

  @Test
  void allowsControllerDependencyOnHttpTypes() {
    ClassFileImporter importer = new ClassFileImporter();
    JavaClasses compliant = importer.importClasses(FixtureVaultController.class, VaultDependentAuthHelper.class);
    onlyControllersUseHttpTypes(FIXTURES).check(compliant);
    featuresDoNotDependOnApi(FIXTURES).check(compliant);
  }

  @Test
  void rejectsConfigDependencyOnOtherPackages() {
    JavaClasses badConfig = new ClassFileImporter().importClasses(RouteAwareSettings.class);
    ArchRule rule = configIsALeaf(FIXTURES);
    String target = FixtureHttpPaths.class.getName();
    assertThatThrownBy(() -> rule.check(badConfig)).isInstanceOf(AssertionError.class).hasMessageContaining(target);
  }

  @Test
  void emptySelectionsFailInsteadOfPassingSilently() {
    JavaClasses unrelated = new ClassFileImporter().importClasses(String.class);
    for (ArchRule rule : List.of(featuresDoNotDependOnVault(MANAGER), featuresDoNotDependOnApi(MANAGER),
      onlyControllersUseHttpTypes(MANAGER), configIsALeaf(MANAGER))) {
      assertThatThrownBy(() -> rule.check(unrelated)).isInstanceOf(AssertionError.class);
    }
  }
}
