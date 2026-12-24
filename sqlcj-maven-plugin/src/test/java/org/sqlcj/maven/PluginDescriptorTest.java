package org.sqlcj.maven;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathFactory;
import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Reads the plugin descriptor the build generates and checks the contract a
 * Maven project relies on: each goal, its default phase, its thread safety, the
 * dependencies it resolves, its user-settable properties, the version it reads
 * from the descriptor itself, and the oldest Maven it supports.
 */
class PluginDescriptorTest {

    private static final String RESOURCE = "META-INF/maven/plugin.xml";

    private static final String MOJO = "/plugin/mojos/mojo[goal='generate']";

    @Test
    void shouldDeclareTheGenerateGoalOfTheGenerateSourcesPhase() throws Exception {
        Document descriptor = descriptor();

        assertEquals("1", text(descriptor, "count(" + MOJO + ")"));
        assertEquals("generate-sources", text(descriptor, MOJO + "/phase"));
        assertEquals("org.sqlcj.maven.GenerateMojo", text(descriptor, MOJO + "/implementation"));
        assertEquals("true", text(descriptor, MOJO + "/threadSafe"));
        assertEquals("compile", text(descriptor, MOJO + "/requiresDependencyResolution"));
    }

    @Test
    void shouldDeclareTheConfigurationAndSkipProperties() throws Exception {
        Document descriptor = descriptor();

        assertEquals("${sqlcj.config}", text(descriptor, MOJO + "/configuration/configFile"));
        assertEquals("${sqlcj.skip}", text(descriptor, MOJO + "/configuration/skip"));
        assertEquals("java.io.File", text(descriptor, MOJO + "/parameters/parameter[name='configFile']/type"));
        assertEquals("boolean", text(descriptor, MOJO + "/parameters/parameter[name='skip']/type"));
    }

    /**
     * None of these goals runs unless a project asks for it, and a direct run
     * needs no resolved dependencies.
     */
    @Test
    void shouldDeclareTheCheckDiffAndVerifyGoalsWithoutAPhase() throws Exception {
        Document descriptor = descriptor();

        for (String goal : List.of("check", "diff", "verify")) {
            String mojo = "/plugin/mojos/mojo[goal='%s']".formatted(goal);

            assertEquals("1", text(descriptor, "count(" + mojo + ")"));
            assertEquals("0", text(descriptor, "count(" + mojo + "/phase)"));
            assertEquals("true", text(descriptor, mojo + "/threadSafe"));
            assertEquals("", text(descriptor, mojo + "/requiresDependencyResolution"));
            assertEquals("", text(descriptor, mojo + "/requiresDependencyCollection"));
            assertEquals("${sqlcj.config}", text(descriptor, mojo + "/configuration/configFile"));
            assertEquals("${sqlcj.skip}", text(descriptor, mojo + "/configuration/skip"));
        }
    }

    /**
     * A project sets the URL and the user of {@code verify} alone. Its password
     * is no parameter, and the documentation says where it is read from.
     */
    @Test
    void shouldDeclareTheConnectionOfTheVerifyGoalWithoutAPassword() throws Exception {
        Document descriptor = descriptor();
        String mojo = "/plugin/mojos/mojo[goal='verify']";

        assertEquals("${sqlcj.url}", text(descriptor, mojo + "/configuration/url"));
        assertEquals("${sqlcj.user}", text(descriptor, mojo + "/configuration/user"));
        assertEquals("5", text(descriptor, "count(" + mojo + "/parameters/parameter)"));
        assertEquals(
            "true",
            text(descriptor, "contains(" + mojo + "/description, 'SQLCJ_DATABASE_PASSWORD')")
        );
    }

    /**
     * The goal takes its own version from the descriptor Maven checks against
     * the plugin artifact, and a project cannot set it.
     */
    @Test
    void shouldTakeItsOwnVersionFromTheDescriptor() throws Exception {
        Document descriptor = descriptor();

        assertEquals(
            "${plugin.version}",
            text(descriptor, MOJO + "/configuration/pluginVersion/@default-value")
        );
        assertEquals(
            "java.lang.String",
            text(descriptor, MOJO + "/parameters/parameter[name='pluginVersion']/type")
        );
        assertEquals(
            "false",
            text(descriptor, MOJO + "/parameters/parameter[name='pluginVersion']/editable")
        );
    }

    @Test
    void shouldRequireTheOldestSupportedMaven() throws Exception {
        assertEquals("3.8.7", text(descriptor(), "/plugin/requiredMavenVersion"));
    }

    private Document descriptor() throws Exception {
        try (InputStream stream = getClass().getClassLoader().getResourceAsStream(RESOURCE)) {
            assertNotNull(stream, RESOURCE + " is not on the test classpath");

            return DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(stream);
        }
    }

    private String text(Document document, String expression) throws Exception {
        XPath xpath = XPathFactory.newInstance().newXPath();

        return xpath.evaluate(expression, document).trim();
    }
}
