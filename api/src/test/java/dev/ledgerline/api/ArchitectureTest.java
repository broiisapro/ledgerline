package dev.ledgerline.api;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import dev.ledgerline.api.ledger.LedgerWriter;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The architecture rules of PRD section 5 as executable tests, over the whole {@code dev.ledgerline}
 * tree on this module's classpath: ledger-core, the committed jOOQ classes, the API and the
 * simulator.
 *
 * <p>The journal-table rule is a plain assertion over the imported classes rather than an ArchUnit
 * DSL condition, because the DSL's field-access conditions read as "and nothing else", which would
 * make the rule say something different from what decision A5 requires.
 */
@AnalyzeClasses(packages = "dev.ledgerline", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final List<String> JOURNAL_TABLE_FIELDS = List.of(
            "dev.ledgerline.db.jooq.Tables.POSTINGS",
            "dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES",
            "dev.ledgerline.db.jooq.tables.Postings.POSTINGS",
            "dev.ledgerline.db.jooq.tables.JournalEntries.JOURNAL_ENTRIES");

    @ArchTest
    static final ArchRule businessTimeComesFromTheInjectedClock = noClasses()
            .that().doNotHaveSimpleName("TimeConfig")
            .should().callMethod(Instant.class, "now")
            .orShould().callMethod(LocalDate.class, "now")
            .orShould().callMethod(LocalDateTime.class, "now")
            .orShould().callMethod(LocalTime.class, "now")
            .orShould().callMethod(Clock.class, "systemUTC")
            .orShould().callMethod(Clock.class, "systemDefaultZone")
            .orShould().callMethod(Clock.class, "system")
            .orShould().callMethod(System.class, "currentTimeMillis")
            .because("PRD section 5: all business time comes from the injected Clock, and TimeConfig is the "
                    + "only class allowed to touch the system clock");

    @ArchTest
    static final ArchRule noFloatingPointFieldsInTheDomainModel = noFields()
            .that().areDeclaredInClassesThat().resideInAPackage("dev.ledgerline.core..")
            .should().haveRawType(double.class)
            .orShould().haveRawType(float.class)
            .because("PRD section 5: money is never a float");

    @ArchTest
    static final ArchRule moneyFieldsAreNeverFloatingPoint = noFields()
            .that().haveNameMatching("(?i).*(amount|money|balance|fee|total|rate|price|gross|net|minor).*")
            .and().areDeclaredInClassesThat().resideInAPackage("dev.ledgerline..")
            .should().haveRawType(double.class)
            .orShould().haveRawType(float.class)
            .because("PRD section 5: amounts are minor units in a long, or BigDecimal for rates");

    /**
     * Decision A5: exactly one application class references the append-only jOOQ tables, so no
     * accidental query can appear anywhere else, and that class really does reference them (a
     * positive control, so the rule cannot start passing because the writer lost its dependency).
     *
     * <p>The generated {@code dev.ledgerline.db.jooq} package is excluded: its own {@code Keys},
     * {@code Indexes} and {@code DefaultSchema} classes have to mention every table by construction,
     * and they are regenerated from the schema rather than written by hand.
     */
    @Test
    void onlyTheLedgerWriterReferencesTheJournalTables() {
        JavaClasses classes = importTree();
        List<String> offenders = new ArrayList<>();
        int writerAccesses = 0;
        for (JavaClass javaClass : classes) {
            if (javaClass.getPackageName().startsWith("dev.ledgerline.db.jooq")) {
                continue;
            }
            for (JavaFieldAccess access : javaClass.getFieldAccessesFromSelf()) {
                if (!JOURNAL_TABLE_FIELDS.contains(access.getTarget().getFullName())) {
                    continue;
                }
                if (javaClass.getSimpleName().equals(LedgerWriter.class.getSimpleName())) {
                    writerAccesses++;
                } else {
                    offenders.add("%s -> %s (line %d)".formatted(javaClass.getName(),
                            access.getTarget().getFullName(), access.getLineNumber()));
                }
            }
        }

        assertTrue(offenders.isEmpty(),
                "only LedgerWriter may reference the journal tables, found: " + offenders);
        assertTrue(writerAccesses >= 2,
                "LedgerWriter must reference both journal tables, found " + writerAccesses + " accesses");
    }

    /**
     * Guards the rules above against the failure mode where they pass because the class set is
     * empty: the import must see the domain, the generated tables, the API and the simulator.
     */
    @Test
    void theImportedClassSetIsNotVacuous() {
        JavaClasses classes = importTree();

        assertTrue(classes.size() > 50, "expected the whole tree, imported " + classes.size() + " classes");
        assertTrue(classes.containPackage("dev.ledgerline.api"), "the API classes must be in the set");
        assertTrue(classes.containPackage("dev.ledgerline.core"), "ledger-core must be in the set");
        assertTrue(classes.containPackage("dev.ledgerline.db.jooq"), "the committed jOOQ classes must be in the set");
        assertTrue(classes.containPackage("dev.ledgerline.sim"), "the simulator must be in the set");
    }

    private static JavaClasses importTree() {
        return new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("dev.ledgerline");
    }
}
