package no.beint.vev.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import javax.tools.ToolProvider;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Direct bytecode tests for VerifyCallGraph reverse-BFS pruning, shortest-path traces, and tenant binders. */
class VerifyCallGraphTest {
    @TempDir Path tmp;

    @Test void reverseBfsPreservesShortestPathsAndTenantBinderOverrides() throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src"));
        Path classes = Files.createDirectories(tmp.resolve("classes"));

        // Minimal stubs for Db and @Scheduled so javac compiles without external dependencies.
        Path dbJava = Files.createDirectories(src.resolve("no/beint/vev")).resolve("Db.java");
        Files.writeString(dbJava, """
                package no.beint.vev;
                public final class Db {
                    @FunctionalInterface public interface Work { void run(); }
                    public void read(Work w) {}
                    public void write(Work w) {}
                    public void writeNew(Work w) {}
                    public void write(int tenantId, Work w) {}
                    public void tenantRead(Work w) {}
                    public boolean inWriteTransaction() { return false; }
                }
                """);
        Path schedJava = Files.createDirectories(src.resolve("org/springframework/scheduling/annotation")).resolve("Scheduled.java");
        Files.writeString(schedJava, """
                package org.springframework.scheduling.annotation;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface Scheduled {}
                """);
        Path sampleJava = Files.createDirectories(src.resolve("sample")).resolve("Paths.java");
        Files.writeString(sampleJava, """
                package sample;
                import java.net.InetSocketAddress;
                import java.net.Socket;
                import no.beint.vev.Db;
                import org.springframework.scheduling.annotation.Scheduled;

                public class Paths {
                    private final Db db;
                    public Paths(Db db) { this.db = db; }

                    public void withTenant(Runnable r) { r.run(); }

                    // Shortest path to sinkWrite is via shortHop (2 hops), not longHop1->longHop2 (3 hops),
                    // and deadBranch cannot reach any sink.
                    public void readWithMultiplePaths() {
                        db.read(() -> {
                            deadBranch();
                            longHop1();
                            shortHop();
                        });
                    }
                    private void deadBranch() { deadLeaf(); }
                    private void deadLeaf() {}
                    private void longHop1() { longHop2(); }
                    private void longHop2() { sinkWrite(); }
                    private void shortHop() { sinkWrite(); }
                    private void sinkWrite() { db.write(() -> {}); }

                    // Clean read lambda should be pruned by reverse-BFS with zero violations.
                    public void cleanRead() { db.read(this::deadBranch); }

                    // @Scheduled with explicit binder is safe; mixing binder + unbound ambient call still fails.
                    @Scheduled public void safeScheduled() {
                        withTenant(() -> db.tenantRead(() -> {}));
                    }
                    @Scheduled public void mixedScheduled() {
                        withTenant(() -> db.tenantRead(() -> {}));
                        unboundAmbient();
                    }
                    private void unboundAmbient() { db.tenantRead(() -> {}); }

                    // writeNew still triggers EXTERNAL-IO-IN-TX via ioOnlyEdges.
                    public void ioInWriteNew() {
                        db.writeNew(() -> {
                            try { new Socket().connect(new InetSocketAddress("example.invalid", 80)); } catch (Exception ignored) {}
                        });
                    }
                }
                """);

        var javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac, "JDK compiler required");
        int rc = javac.run(null, null, null,
                "-d", classes.toString(),
                dbJava.toString(), schedJava.toString(), sampleJava.toString());
        assertEquals(0, rc, "Fixture compilation failed");

        var project = ProjectBuilder.builder().withProjectDir(tmp.toFile()).build();
        var task = project.getTasks().register("verify", VerifyCallGraph.class).get();
        task.getClasses().from(classes.toFile());
        task.getPackagePrefixes().set(Set.of("sample"));
        task.getTenantBinders().set(Set.of("sample.Paths.withTenant"));
        task.getEntryPointAnnotations().set(Set.of("org.springframework.scheduling.annotation.Scheduled"));
        task.getReport().set(tmp.resolve("report.txt").toFile());

        var error = assertThrows(GradleException.class, task::verify);
        String msg = error.getMessage();

        // Exact shortest path (shortHop, not longHop1 -> longHop2).
        assertTrue(msg.contains("READ->WRITE: sample.Paths.sinkWrite -> Db.[write]"), msg);
        assertTrue(msg.contains("sample.Paths.shortHop -> sample.Paths.sinkWrite"), msg);
        assertFalse(msg.contains("longHop1"), "Expected shortest path via shortHop, not longHop1: " + msg);
        assertFalse(msg.contains("cleanRead"), msg);

        // Tenant binder overrides: safeScheduled passes, mixedScheduled catches unboundAmbient.
        assertTrue(msg.contains("SCHEDULED-NO-TENANT: sample.Paths.mixedScheduled -> sample.Paths.unboundAmbient -> Db.[tenantRead]"), msg);
        assertFalse(msg.contains("safeScheduled"), msg);

        // ioOnlyEdges catches writeNew external I/O.
        assertTrue(msg.contains("EXTERNAL-IO-IN-TX:") && msg.contains("ioInWriteNew") && msg.contains("Socket.connect"), msg);

        List<String> report = Files.readAllLines(tmp.resolve("report.txt"));
        assertTrue(report.contains("violations=3"), report.toString());
    }
}
