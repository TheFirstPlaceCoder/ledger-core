package io.ledgercore;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

class ArchitectureTest {
	@Test
	void shouldKeepLedgerDependenciesPointingInward() {
		var classes = new ClassFileImporter().withImportOption(new ImportOption.DoNotIncludeTests())
				.importPackages("io.ledgercore");

		noClasses().that().resideInAPackage("..domain..").should().dependOnClassesThat()
				.resideOutsideOfPackages("java..", "..domain..").check(classes);

		noClasses().that().resideInAPackage("..application..").should().dependOnClassesThat()
				.resideInAnyPackage("..infrastructure..", "..api..", "java.sql..", "org.springframework.jdbc..")
				.check(classes);

		noClasses().that().resideInAPackage("..infrastructure..").should().dependOnClassesThat()
				.resideInAPackage("..api..").check(classes);
	}
}
