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
 * Reads the m2e lifecycle-mapping metadata the plugin carries and checks what
 * Eclipse does with the {@code generate} goal: it runs when Eclipse configures
 * the project and not on an incremental build.
 */
class LifecycleMappingMetadataTest {

    private static final String RESOURCE = "META-INF/m2e/lifecycle-mapping-metadata.xml";

    private static final String EXECUTION = "/lifecycleMappingMetadata/pluginExecutions/pluginExecution";

    @Test
    void shouldMapTheGenerateGoalOnly() throws Exception {
        Document metadata = metadata();

        assertEquals("1", text(metadata, "count(" + EXECUTION + ")"));
        assertEquals("1", text(metadata, "count(" + EXECUTION + "/pluginExecutionFilter/goals/goal)"));
        assertEquals("generate", text(metadata, EXECUTION + "/pluginExecutionFilter/goals/goal"));
    }

    @Test
    void shouldExecuteOnConfigurationAndNotOnAnIncrementalBuild() throws Exception {
        Document metadata = metadata();

        assertEquals("true", text(metadata, EXECUTION + "/action/execute/runOnConfiguration"));
        assertEquals("false", text(metadata, EXECUTION + "/action/execute/runOnIncremental"));
    }

    private Document metadata() throws Exception {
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
