package io.github.gagankashyap2.clinic;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/** US-15: the build fails below 80% line coverage; this test fails if that rule is weakened or removed. */
class CoverageGateTest {

    @Test
    void verifyChecksBundleLineCoverageOfAtLeastEightyPercent() throws Exception {
        Element plugin = jacocoPlugin();
        assertThat(child(plugin, "version")).isEqualTo("0.8.16");

        Element check = execution(plugin, "check");
        assertThat(child(check, "phase")).as("check runs in verify").isEqualTo("verify");

        Element rule = (Element) descendants(check, "rule").get(0);
        assertThat(descendants(check, "rule")).hasSize(1);
        assertThat(child(rule, "element")).isEqualTo("BUNDLE");
        Element limit = (Element) descendants(rule, "limit").get(0);
        assertThat(child(limit, "counter")).isEqualTo("LINE");
        assertThat(child(limit, "value")).isEqualTo("COVEREDRATIO");
        assertThat(Double.parseDouble(child(limit, "minimum"))).isGreaterThanOrEqualTo(0.80);
    }

    @Test
    void onlyTheApplicationEntryPointIsExcluded() throws Exception {
        Element plugin = jacocoPlugin();
        List<String> excludes = new ArrayList<>();
        for (Node exclude : descendants(plugin, "exclude")) {
            excludes.add(exclude.getTextContent().trim());
        }
        assertThat(excludes).containsExactly("io/github/gagankashyap2/clinic/SecureClinicApplication.class");
        assertThat(descendants(plugin, "skip")).as("the check is never skipped").isEmpty();
        assertThat(RepoFiles.text("pom.xml")).doesNotContain("jacoco.skip");
    }

    private static Element jacocoPlugin() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document pom = factory.newDocumentBuilder()
                .parse(new InputSource(new StringReader(RepoFiles.text("pom.xml"))));
        for (Node plugin : descendants(pom.getDocumentElement(), "plugin")) {
            if ("jacoco-maven-plugin".equals(child((Element) plugin, "artifactId"))) {
                return (Element) plugin;
            }
        }
        throw new AssertionError("jacoco-maven-plugin is not in pom.xml");
    }

    private static Element execution(Element plugin, String goal) {
        for (Node execution : descendants(plugin, "execution")) {
            for (Node goals : descendants((Element) execution, "goal")) {
                if (goal.equals(goals.getTextContent().trim())) {
                    return (Element) execution;
                }
            }
        }
        throw new AssertionError("jacoco goal " + goal + " is not configured");
    }

    private static String child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && element.getTagName().equals(name)) {
                return element.getTextContent().trim();
            }
        }
        throw new AssertionError(name + " is missing under " + parent.getTagName());
    }

    private static List<Node> descendants(Element parent, String name) {
        NodeList found = parent.getElementsByTagName(name);
        List<Node> result = new ArrayList<>();
        for (int i = 0; i < found.getLength(); i++) {
            result.add(found.item(i));
        }
        return result;
    }
}
