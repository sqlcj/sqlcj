package org.sqlcj.maven;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads {@code sqlcj-bom}'s own POM and checks what a project that imports it
 * gets: exactly the sqlcj artifacts, at one version, and none of the reactor's
 * own dependency management. A module of packaging {@code pom} runs no tests of
 * its own, so this test of the reactor's bill of materials lives beside the
 * plugin's.
 */
class BillOfMaterialsTest {

    private static final Path BOM = Path.of("..", "sqlcj-bom", "pom.xml");

    private static final Path REACTOR = Path.of("..", "pom.xml");

    private static final String MANAGED = "/project/dependencyManagement/dependencies/dependency";

    /**
     * The bill of materials declares no parent, so none of the reactor's
     * dependency management is inherited into what it manages.
     */
    @Test
    void shouldDeclareNoParentAndBeAPomOfItsOwn() throws Exception {
        Document bom = pom(BOM);

        assertEquals("0", text(bom, "count(/project/parent)"));
        assertEquals("org.sqlcj", text(bom, "/project/groupId"));
        assertEquals("sqlcj-bom", text(bom, "/project/artifactId"));
        assertEquals("pom", text(bom, "/project/packaging"));
    }

    /** Without a parent, its written-out version still is the reactor's. */
    @Test
    void shouldCarryTheReactorsVersion() throws Exception {
        assertEquals(text(pom(REACTOR), "/project/version"), text(pom(BOM), "/project/version"));
    }

    @Test
    void shouldManageExactlyTheSixSqlcjArtifactsAtTheProjectVersion() throws Exception {
        Document bom = pom(BOM);

        assertEquals(
            List.of(
                "org.sqlcj:sqlcj-runtime:${project.version}",
                "org.sqlcj:sqlcj-spring-boot-starter:${project.version}",
                "org.sqlcj:sqlcj-cdi:${project.version}",
                "org.sqlcj:sqlcj-micronaut:${project.version}",
                "org.sqlcj:sqlcj-compiler:${project.version}",
                "org.sqlcj:sqlcj-maven-plugin:${project.version}"
            ),
            managedDependencies(bom)
        );
    }

    /**
     * No managed dependency narrows what an importing project may do with the
     * artifact it names.
     */
    @Test
    void shouldManageNoScopeTypeClassifierOrExclusion() throws Exception {
        assertEquals(
            "0",
            text(
                pom(BOM),
                "count(" + MANAGED + "[scope or type or classifier or exclusions])"
            )
        );
    }

    /**
     * An import brings nothing but dependency management: the bill of materials
     * declares no dependency of its own, and manages no plugin.
     */
    @Test
    void shouldDeclareNoDependenciesAndNoPluginManagement() throws Exception {
        Document bom = pom(BOM);

        assertEquals("0", text(bom, "count(/project/dependencies)"));
        assertEquals("0", text(bom, "count(//pluginManagement)"));
    }

    @Test
    void shouldBeAModuleOfTheReactor() throws Exception {
        assertEquals(
            "1",
            text(pom(REACTOR), "count(/project/modules/module[text()='sqlcj-bom'])")
        );
    }

    /** Every managed dependency as {@code groupId:artifactId:version}. */
    private List<String> managedDependencies(Document bom) throws Exception {
        List<String> dependencies = new ArrayList<>();
        int count = Integer.parseInt(text(bom, "count(" + MANAGED + ")"));

        for (int index = 1; index <= count; index++) {
            String dependency = MANAGED + "[" + index + "]";

            dependencies.add(
                "%s:%s:%s".formatted(
                    text(bom, dependency + "/groupId"),
                    text(bom, dependency + "/artifactId"),
                    text(bom, dependency + "/version")
                )
            );
        }

        return dependencies;
    }

    private Document pom(Path path) throws Exception {
        assertTrue(Files.exists(path), path + " does not exist");

        return DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(path.toFile());
    }

    private String text(Document document, String expression) throws Exception {
        XPath xpath = XPathFactory.newInstance().newXPath();

        return xpath.evaluate(expression, document).trim();
    }
}
