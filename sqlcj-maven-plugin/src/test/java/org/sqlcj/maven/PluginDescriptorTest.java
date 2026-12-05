package org.sqlcj.maven;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathFactory;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Reads the plugin descriptor the build generates and checks the contract a
 * Maven project relies on: the goal, its default phase, its thread safety, the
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
