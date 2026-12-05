package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import com.alibaba.compileflow.common.extension.ExtensionRealization;
import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.spi.script.ScriptExecutor;
import com.alibaba.compileflow.engine.spi.script.ScriptProgram;
import com.alibaba.compileflow.engine.spi.script.ScriptProgramSpec;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the public assembly, including its schema check and stopped native Host. */
public class PostgresApplicationConnectionOwnershipTest {
    private static final String SCOPE = "application";
    private static final byte[] KEY = new byte[32];
    private static final String DURABILITY_SQL =
            "SELECT set_config('synchronous_commit', CASE current_setting('synchronous_commit') "
            + "WHEN 'off' THEN 'on' ELSE current_setting('synchronous_commit') END, true)";
    @TempDir Path providers;

    @BeforeEach
    void resetOwnedExtension() {
        OwnedScript.initializations.set(0);
        OwnedScript.closes.set(0);
    }

    @Test
    void rejectsAnExistingTransactionBeforeDomainSqlOrTransactionChanges() throws Exception {
        try (var fixture = fixture(false, null, null)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);
            assertEquals("Application domain binding requires auto-commit connections", failure.getCause().getMessage());
            fixture.assertRejectedWithoutTakingTransaction();
        }
    }

    @Test
    void rejectsAnUnreadableTransactionStateBeforeDomainSqlOrTransactionChanges() throws Exception {
        SQLException inspection = new SQLException("transaction state unavailable");
        try (var fixture = fixture(true, inspection, null)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);
            assertSame(inspection, failure.getCause());
            fixture.assertRejectedWithoutTakingTransaction();
        }
    }

    @Test
    void inspectionFailureRemainsPrimaryWhenClosingTheLoanFails() throws Exception {
        SQLException inspection = new SQLException("transaction state unavailable");
        SQLException cleanup = new SQLException("logical close unavailable");
        try (var fixture = fixture(true, inspection, cleanup)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);
            assertSame(inspection, failure.getCause());
            assertArrayEquals(new Throwable[] {cleanup}, inspection.getSuppressed());
            fixture.assertRejectedWithoutTakingTransaction();
        }
    }

    @Test
    void existingTransactionRejectionRemainsPrimaryWhenClosingTheLoanFails() throws Exception {
        SQLException cleanup = new SQLException("logical close unavailable");
        try (var fixture = fixture(false, null, cleanup)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);
            assertEquals("Application domain binding requires auto-commit connections", failure.getCause().getMessage());
            assertArrayEquals(new Throwable[] {cleanup}, failure.getCause().getSuppressed());
            fixture.assertRejectedWithoutTakingTransaction();
        }
    }

    @Test
    void idleConnectionStillBindsDomainAndLeavesBorrowedDataSourceOpen() throws Exception {
        try (var fixture = fixture(true, null, null)) {
            fixture.assembleAndClose();
            assertEquals(1, fixture.commits);
            assertEquals(1, fixture.domainWrites);
            assertEquals(List.of(false, true), fixture.autoCommitWrites);
            assertEquals(1, fixture.committedDomainWrites);
            assertEquals(0, fixture.rollbacks);
            assertEquals(0, fixture.aborts);
            fixture.assertResourcesReleased();
        }
    }

    @Test
    void rollsBackUnverifiedDomainBeforePoolReturnCanCommitIt() throws Exception {
        SQLException verification = new SQLException("domain verification unavailable");
        try (var fixture = fixture(true, null, null)) {
            fixture.domainReadFailure = verification;
            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);
            assertSame(verification, failure.getCause());
            assertAll(
                    () -> assertEquals(0, fixture.committedDomainWrites, "A failed verification cannot publish its domain row"),
                    () -> assertEquals(1, fixture.rollbacks, "The assembly owns and must resolve this transaction"),
                    () -> assertEquals(0, fixture.aborts));
            fixture.assertResourcesReleased();
        }
    }

    @Test
    void discardsAmbiguousCommitBeforePoolReturnCanCommitPendingWork() throws Exception {
        SQLException acknowledgement = new SQLException("commit acknowledgement unavailable");
        try (var fixture = fixture(true, null, null)) {
            fixture.commitFailure = acknowledgement;
            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);
            assertSame(acknowledgement, failure.getCause());
            assertAll(
                    () -> assertEquals(0, fixture.committedDomainWrites),
                    () -> assertEquals(1, fixture.rollbacks),
                    () -> assertEquals(1, fixture.aborts, "A lost commit acknowledgement requires discarding the session"));
            fixture.assertResourcesReleased();
        }
    }

    @Test
    void verificationLinkageFailureStillReleasesTheAlreadyAssembledHost() throws Exception {
        LinkageError verification = new LinkageError("database wrapper linkage failure");
        try (var fixture = fixture(true, null, null)) {
            fixture.domainReadFailure = verification;
            assertSame(verification, assertThrows(LinkageError.class, fixture::assembleAndClose));
            assertEquals(0, fixture.committedDomainWrites);
            assertEquals(1, fixture.rollbacks);
            fixture.assertResourcesReleased();
        }
    }


    @Test
    void schemaRejectsAnActiveLoanBeforeAnyQueryOrHostConstruction() throws Exception {
        try (var fixture = fixture(true, null, null)) {
            fixture.schemaAutoCommit = false;
            fixture.borrowedWorkLoan = 1;
            fixture.pendingBorrowedWrites = 1;

            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);

            assertEquals("Application schema verification requires auto-commit connections", failure.getCause().getMessage());
            fixture.assertSchemaRejected(List.of(1));
            assertEquals(1, fixture.aborts);
            assertEquals(0, fixture.committedBorrowedWrites);
            assertEquals(0, fixture.pendingBorrowedWrites);
        }
    }

    @Test
    void unreadableSchemaLoanIsQuarantinedWhenAbortFails() throws Exception {
        SQLException inspection = new SQLException("schema transaction state unavailable");
        SQLException abort = new SQLException("termination unconfirmed");
        try (var fixture = fixture(true, null, null)) {
            fixture.schemaAutoCommit = false;
            fixture.schemaInspectionFailure = inspection;
            fixture.abortFailure = abort;
            fixture.borrowedWorkLoan = 1;
            fixture.pendingBorrowedWrites = 1;

            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);

            assertSame(inspection, failure.getCause());
            assertArrayEquals(new Throwable[] {abort}, inspection.getSuppressed());
            fixture.assertSchemaRejected(List.of());
            assertEquals(1, fixture.aborts);
            assertEquals(0, fixture.committedBorrowedWrites);
            assertEquals(1, fixture.pendingBorrowedWrites);
        }
    }

    @Test
    void domainRejectionCannotCommitBorrowedWorkDuringPoolReset() throws Exception {
        try (var fixture = fixture(false, null, null)) {
            fixture.pendingBorrowedWrites = 1;

            assertThrows(IllegalStateException.class, fixture::assembleAndClose);

            fixture.assertRejectedWithoutTakingTransaction();
            assertEquals(0, fixture.committedBorrowedWrites);
            assertEquals(0, fixture.pendingBorrowedWrites);
        }
    }

    @Test
    void unreadableDomainLoanIsQuarantinedWhenAbortFailsAndOwnedHostStillCloses() throws Exception {
        SQLException inspection = new SQLException("domain transaction state unavailable");
        SQLException abort = new SQLException("termination unconfirmed");
        try (var fixture = fixture(false, inspection, null)) {
            fixture.abortFailure = abort;
            fixture.pendingBorrowedWrites = 1;

            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);

            assertSame(inspection, failure.getCause());
            assertArrayEquals(new Throwable[] {abort}, inspection.getSuppressed());
            assertEquals(3, fixture.schemaReads);
            assertEquals(2, fixture.loans);
            assertEquals(List.of(1), fixture.closedLoans);
            assertEquals(1, fixture.aborts);
            assertEquals(0, fixture.committedBorrowedWrites);
            assertEquals(1, fixture.pendingBorrowedWrites);
            assertEquals(0, fixture.domainStatements);
            assertEquals(0, fixture.commits);
            assertEquals(0, fixture.rollbacks);
            assertEquals(List.of(), fixture.autoCommitWrites);
            assertEquals(0, fixture.sourceCloses);
            assertEquals(1, OwnedScript.initializations.get());
            assertEquals(1, OwnedScript.closes.get());
        }
    }

    @Test
    void invalidOwnedRelationStopsBeforeDomainWriteOrHostConstruction() throws Exception {
        try (var fixture = fixture(true, null, null)) {
            fixture.permanentRelations = false;

            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::assembleAndClose);

            assertEquals("Longo durable relations must be permanent and resolve to their original public objects",
                    failure.getCause().getMessage());
            assertEquals(2, fixture.schemaReads);
            assertEquals(1, fixture.loans);
            assertEquals(List.of(1), fixture.closedLoans);
            assertEquals(0, fixture.aborts);
            assertEquals(0, fixture.domainStatements);
            assertEquals(0, fixture.commits);
            assertEquals(0, fixture.sourceCloses);
            assertEquals(0, OwnedScript.initializations.get());
            assertEquals(0, OwnedScript.closes.get());
        }
    }

    private Fixture fixture(boolean autoCommit, SQLException inspection, SQLException close) throws Exception {
        Path declaration = providers.resolve("META-INF/services/com.alibaba.compileflow.common.extension.Extension");
        Files.createDirectories(declaration.getParent());
        Files.writeString(declaration, OwnedScript.class.getName() + "\n");
        return new Fixture(autoCommit, inspection, close,
                new URLClassLoader(new java.net.URL[] {providers.toUri().toURL()}, getClass().getClassLoader()));
    }

    @ExtensionRealization
    public static final class OwnedScript implements ScriptExecutor, AutoCloseable {
        static final AtomicInteger initializations = new AtomicInteger();
        static final AtomicInteger closes = new AtomicInteger();
        @Override public void initialize(ExtensionResources resources) { initializations.incrementAndGet(); }
        @Override public String language() { return "assembly-ownership-test"; }
        @Override public void validate(ScriptProgramSpec spec) { throw new AssertionError("No execution during assembly"); }
        @Override public ScriptProgram compile(ScriptProgramSpec spec) { throw new AssertionError("No execution during assembly"); }
        @Override public Object evaluate(ScriptProgram script, Map<String, ?> context) { throw new AssertionError("No execution during assembly"); }
        @Override public void close() { closes.incrementAndGet(); }
    }

    private static final class Fixture implements AutoCloseable {
        private boolean autoCommit;
        private final SQLException inspectionFailure;
        private final SQLException closeFailure;
        private final URLClassLoader loader;
        private final List<Boolean> autoCommitWrites = new ArrayList<>();
        private final List<Integer> closedLoans = new ArrayList<>();
        private int loans;
        private int sourceCloses;
        private int schemaReads;
        private int domainStatements;
        private int domainWrites;
        private int commits;
        private int rollbacks;
        private int aborts;
        private Throwable domainReadFailure;
        private SQLException commitFailure;
        private int pendingDomainWrites;
        private int committedDomainWrites;
        private boolean schemaAutoCommit = true;
        private boolean permanentRelations = true;
        private SQLException schemaInspectionFailure;
        private SQLException abortFailure;
        private int borrowedWorkLoan = 2;
        private int pendingBorrowedWrites;
        private int committedBorrowedWrites;

        private Fixture(boolean autoCommit, SQLException inspectionFailure, SQLException closeFailure,
                URLClassLoader loader) {
            this.autoCommit = autoCommit;
            this.inspectionFailure = inspectionFailure;
            this.closeFailure = closeFailure;
            this.loader = loader;
        }

        private void assembleAndClose() {
            DataSource database = DataSource.class.cast(Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class, AutoCloseable.class},
                    (instance, method, args) -> switch (method.getName()) {
                        case "getConnection" -> connection(++loans);
                        case "close" -> { sourceCloses++; yield null; }
                        default -> throw new AssertionError("Unexpected DataSource operation: " + method.getName());
                    }));
            try (var application = new PostgresDurableAgentApplication(database, SCOPE, KEY,
                    binding -> Optional.empty(), "a".repeat(64), PostgresDurableAgentApplication.Settings.defaults(),
                    builder -> builder.classLoader(loader).worker(new DurableProcessEngineConfig.Worker(
                            false, null, Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(1),
                            100, 16, 1, 1, 1)))) {
                assertNotNull(application.operator());
            }
        }

        private Connection connection(int loan) {
            if (loan > 2) throw new AssertionError("Assembly acquired work or an unexpected connection");
            return proxy(Connection.class, (instance, method, args) -> switch (method.getName()) {
                case "getAutoCommit" -> {
                    if (loan == 1) {
                        if (schemaInspectionFailure != null) throw schemaInspectionFailure;
                        yield schemaAutoCommit;
                    }
                    if (inspectionFailure != null) throw inspectionFailure;
                    yield autoCommit;
                }
                case "setAutoCommit" -> {
                    boolean next = (boolean) args[0];
                    if (!autoCommit && next) {
                        committedDomainWrites += pendingDomainWrites;
                        pendingDomainWrites = 0;
                    }
                    autoCommit = next;
                    autoCommitWrites.add(autoCommit);
                    yield null;
                }
                case "createStatement" -> {
                    if (loan == 2 && domainWrites > 0 && domainReadFailure != null) throw domainReadFailure;
                    yield statement(loan, null);
                }
                case "prepareStatement" -> statement(loan, (String) args[0]);
                case "commit" -> {
                    commits++;
                    if (commitFailure != null) throw commitFailure;
                    committedDomainWrites += pendingDomainWrites;
                    pendingDomainWrites = 0;
                    yield null;
                }
                case "rollback" -> { rollbacks++; pendingDomainWrites = 0; yield null; }
                case "abort" -> {
                    aborts++;
                    if (abortFailure != null) throw abortFailure;
                    pendingDomainWrites = 0;
                    if (loan == borrowedWorkLoan) pendingBorrowedWrites = 0;
                    yield null;
                }
                case "close" -> {
                    closedLoans.add(loan);
                    // Models DBCP rollbackOnReturn=false / autoCommitOnReturn=true:
                    // returning an active transaction can set auto-commit and commit pending work.
                    if (loan == 2 && !autoCommit) {
                        committedDomainWrites += pendingDomainWrites;
                        pendingDomainWrites = 0;
                    }
                    if (loan == borrowedWorkLoan && !(loan == 1 ? schemaAutoCommit : autoCommit)) {
                        committedBorrowedWrites += pendingBorrowedWrites;
                        pendingBorrowedWrites = 0;
                    }
                    if (loan == 2 && closeFailure != null) throw closeFailure;
                    yield null;
                }
                default -> throw new AssertionError("Unexpected connection operation: " + method.getName());
            });
        }

        private Statement statement(int loan, String preparedSql) {
            if (loan == 2) domainStatements++;
            Class<? extends Statement> type = preparedSql == null ? Statement.class : PreparedStatement.class;
            return proxy(type, (instance, method, args) -> switch (method.getName()) {
                case "setString", "close" -> null;
                case "setQueryTimeout" -> {
                    if (loan == 1) assertNull(preparedSql);
                    else assertEquals(DURABILITY_SQL, preparedSql);
                    assertEquals(10, args[0]);
                    yield null;
                }
                case "execute" -> {
                    assertEquals(2, loan);
                    assertEquals(DURABILITY_SQL, preparedSql);
                    yield true;
                }
                case "executeUpdate" -> {
                    if (loan != 2 || preparedSql == null
                            || !preparedSql.startsWith("INSERT INTO cfa_durable_application_domain"))
                        throw new AssertionError("Unexpected write during assembly");
                    domainWrites++;
                    pendingDomainWrites++;
                    yield 1;
                }
                case "executeQuery" -> {
                    String sql = preparedSql == null ? (String) args[0] : preparedSql;
                    if (loan == 1) {
                        schemaReads++;
                        if (sql.equals("SELECT current_schema()")) yield rows("public");
                        if (sql.startsWith("WITH required(relation_name, relation_kind) AS")) {
                            assertTrue(sql.contains("'cfa_durable_receipt'"));
                            assertFalse(sql.contains("'cfa_durable_command'"), "This fixture has no Session contract");
                            yield rows(Boolean.toString(permanentRelations));
                        }
                        if (sql.startsWith("SELECT 1 FROM cfa_durable_admission,")) yield rows();
                    } else {
                        if (sql.startsWith("SELECT scope_id,inbox_key_digest")) yield rows(SCOPE, EvidenceDigests.sha256(KEY));
                        if (sql.startsWith("SELECT 1 FROM cfa_durable_admission WHERE scope_id<>")
                                || sql.startsWith("SELECT 1 FROM public.cf_durable_run")) yield rows();
                    }
                    throw new AssertionError("Unexpected assembly query: " + sql);
                }
                default -> throw new AssertionError("Unexpected statement operation: " + method.getName());
            });
        }

        private static ResultSet rows(String... row) {
            AtomicBoolean first = new AtomicBoolean(row.length > 0);
            return proxy(ResultSet.class, (instance, method, args) -> switch (method.getName()) {
                case "next" -> first.getAndSet(false);
                case "getString" -> row[(int) args[0] - 1];
                case "getBoolean" -> Boolean.parseBoolean(row[(int) args[0] - 1]);
                case "close" -> null;
                default -> throw new AssertionError("Unexpected result operation: " + method.getName());
            });
        }

        private void assertRejectedWithoutTakingTransaction() {
            assertEquals(0, domainStatements);
            assertEquals(0, domainWrites);
            assertEquals(List.of(), autoCommitWrites);
            assertEquals(0, commits);
            assertEquals(0, rollbacks);
            assertEquals(1, aborts, "Rejected borrowed state must be invalidated before pool return");
            assertResourcesReleased();
        }

        private void assertSchemaRejected(List<Integer> closed) {
            assertEquals(0, schemaReads);
            assertEquals(1, loans);
            assertEquals(closed, closedLoans);
            assertEquals(0, domainStatements);
            assertEquals(0, commits);
            assertEquals(0, rollbacks);
            assertEquals(List.of(), autoCommitWrites);
            assertEquals(0, sourceCloses);
            assertEquals(0, OwnedScript.initializations.get());
            assertEquals(0, OwnedScript.closes.get());
        }

        private void assertResourcesReleased() {
            assertEquals(3, schemaReads, "The earlier schema check only reads its logical loan");
            assertEquals(2, loans);
            assertEquals(List.of(1, 2), closedLoans);
            assertEquals(0, sourceCloses, "The application borrows the DataSource");
            assertEquals(1, OwnedScript.initializations.get(), "The stopped Host was actually assembled");
            assertEquals(1, OwnedScript.closes.get(), "The failed constructor closes its owned Host resources");
        }

        @Override public void close() throws Exception { loader.close(); }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
        }
    }
}
