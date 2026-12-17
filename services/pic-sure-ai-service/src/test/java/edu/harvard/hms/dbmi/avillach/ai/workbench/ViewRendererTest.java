package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class ViewRendererTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] PNG_HEAD = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 0};

    private final ViewRenderer renderer = new ViewRenderer(new ViewRenderer.Limits(1024, 3, 50));

    private JsonNode render(SandboxMessage... messages) {
        // Through the wire form, so numbers compare as the browser would receive them.
        return node(renderer.render(new UiView(List.of(messages))).toString());
    }

    private static JsonNode node(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String png() {
        return Base64.getEncoder().encodeToString(PNG_HEAD);
    }

    @Test
    void aTableAFigureAndTextComeBackInOrder() {
        JsonNode out = render(
            new SandboxMessage.Result(ViewRenderer.TEXT_MIME, node("\"mean age: 44.2\""), null),
            new SandboxMessage.Result(
                ViewRenderer.TABLE_MIME,
                node("{\"columns\":[{\"name\":\"age\",\"dtype\":\"int64\"}],\"rows\":[[41],[52]],\"totalRows\":2}"), null
            ),
            new SandboxMessage.Result(
                ViewRenderer.PNG_MIME, node("\"" + png() + "\""), node("{\"title\":\"Ages\",\"axes\":[{\"xlabel\":\"age\"}]}")
            )
        );

        assertThat(out.get("items")).hasSize(3);
        assertThat(out.at("/items/0")).isEqualTo(node("{\"kind\":\"text\",\"text\":\"mean age: 44.2\"}"));
        assertThat(out.at("/items/1")).isEqualTo(
            node(
                "{\"kind\":\"table\",\"columns\":[{\"name\":\"age\",\"dtype\":\"int64\"}],\"rows\":[[41],[52]],\"totalRows\":2,\"truncated\":false}"
            )
        );
        assertThat(out.at("/items/2")).isEqualTo(node("{\"kind\":\"figure\",\"png\":\"" + png() + "\",\"alt\":\"Ages; age\"}"));
    }

    @Test
    void consecutiveOutputOfOneStreamIsJoinedAndAnotherStreamStartsANewItem() {
        JsonNode out = render(
            new SandboxMessage.Stream("stdout", "a\n"), new SandboxMessage.Stream("stdout", "b\n"),
            new SandboxMessage.Stream("stderr", "w\n")
        );

        assertThat(out.get("items")).hasSize(2);
        assertThat(out.at("/items/0")).isEqualTo(node("{\"kind\":\"text\",\"stream\":\"stdout\",\"text\":\"a\\nb\\n\"}"));
        assertThat(out.at("/items/1/stream").asText()).isEqualTo("stderr");
    }

    @Test
    void anErrorKeepsItsWholeTraceback() {
        JsonNode out = render(new SandboxMessage.Error("KeyError", "'bmi'", List.of("Traceback", "  File x", "KeyError: 'bmi'")));

        assertThat(out.at("/items/0")).isEqualTo(
            node(
                "{\"kind\":\"error\",\"ename\":\"KeyError\",\"evalue\":\"'bmi'\",\"traceback\":[\"Traceback\",\"  File x\",\"KeyError: 'bmi'\"]}"
            )
        );
    }

    @Test
    void htmlSvgJavascriptAndWidgetsAreWithheldWithTheirTypeAndNoContent() {
        JsonNode out = render(
            new SandboxMessage.Result("text/html", node("\"<script>steal()</script>\""), null),
            new SandboxMessage.Result("image/svg+xml", node("\"<svg onload=x()/>\""), null),
            new SandboxMessage.Result("application/javascript", node("\"x()\""), null),
            new SandboxMessage.Result("application/vnd.jupyter.widget-view+json", node("{\"model_id\":\"m\"}"), null),
            new SandboxMessage.Unknown("display_data")
        );

        assertThat(out.get("items")).hasSize(5);
        for (JsonNode item : out.get("items")) {
            assertThat(item.get("kind").asText()).isEqualTo("withheld");
            assertThat(item.get("reason").asText()).isNotBlank();
            assertThat(item.size()).as("kind, type and reason only").isEqualTo(3);
        }
        assertThat(out.at("/items/0/type").asText()).isEqualTo("text/html");
        assertThat(out.toString()).doesNotContain("steal").doesNotContain("onload").doesNotContain("model_id");
    }

    @Test
    void aMalformedOrOversizedPngIsWithheld() {
        String notPng = Base64.getEncoder().encodeToString("GIF89a....".getBytes());
        String big = Base64.getEncoder().encodeToString(new byte[2000]);
        JsonNode out = render(
            new SandboxMessage.Result(ViewRenderer.PNG_MIME, node("\"" + notPng + "\""), null),
            new SandboxMessage.Result(ViewRenderer.PNG_MIME, node("\"!!not base64!!\""), null),
            new SandboxMessage.Result(ViewRenderer.PNG_MIME, node("\"" + big + "\""), null),
            new SandboxMessage.Result(ViewRenderer.PNG_MIME, node("{\"a\":1}"), null)
        );

        for (JsonNode item : out.get("items")) {
            assertThat(item.get("kind").asText()).isEqualTo("withheld");
            assertThat(item.has("png")).isFalse();
        }
    }

    @Test
    void aTableOverTheRowLimitIsCutAndSaysSo() {
        JsonNode out = render(
            new SandboxMessage.Result(
                ViewRenderer.TABLE_MIME,
                node(
                    "{\"columns\":[{\"name\":\"n\",\"dtype\":\"int64\"}],\"rows\":[[1],[2],[3],[4],[5]],\"totalRows\":9,\"truncated\":true}"
                ), null
            )
        );

        assertThat(out.at("/items/0/rows")).hasSize(3);
        assertThat(out.at("/items/0/totalRows").asLong()).isEqualTo(9);
        assertThat(out.at("/items/0/truncated").asBoolean()).isTrue();
    }

    @Test
    void aTableWithNestedOrRaggedValuesIsWithheld() {
        JsonNode out = render(
            new SandboxMessage.Result(
                ViewRenderer.TABLE_MIME, node("{\"columns\":[{\"name\":\"a\",\"dtype\":\"o\"}],\"rows\":[[{\"x\":1}]]}"), null
            ),
            new SandboxMessage.Result(
                ViewRenderer.TABLE_MIME, node("{\"columns\":[{\"name\":\"a\",\"dtype\":\"o\"}],\"rows\":[[1,2]]}"), null
            ), new SandboxMessage.Result(ViewRenderer.TABLE_MIME, node("\"not a table\""), null)
        );

        for (JsonNode item : out.get("items")) {
            assertThat(item.get("kind").asText()).isEqualTo("withheld");
        }
    }

    @Test
    void aCellHoldingMarkupIsDeliveredAsAnEscapedJsonString() throws Exception {
        JsonNode out = render(
            new SandboxMessage.Result(
                ViewRenderer.TABLE_MIME,
                node("{\"columns\":[{\"name\":\"a\",\"dtype\":\"o\"}],\"rows\":[[\"<script>alert(1)</script>\"]]}"), null
            )
        );

        assertThat(out.at("/items/0/rows/0/0").isTextual()).isTrue();
        assertThat(out.at("/items/0/rows/0/0").asText()).isEqualTo("<script>alert(1)</script>");
        // A value is a JSON string; the browser inserts it as text, so the markup is never parsed.
        assertThat(JSON.writeValueAsString(out.at("/items/0/rows/0/0"))).startsWith("\"<script>");
    }

    @Test
    void textIsAlwaysPlainTextEvenWhenItLooksLikeHtml() {
        JsonNode out = render(new SandboxMessage.Result(ViewRenderer.TEXT_MIME, node("\"<html><body>hi</body></html>\""), null));

        assertThat(out.at("/items/0/kind").asText()).isEqualTo("text");
        assertThat(out.at("/items/0/text").asText()).isEqualTo("<html><body>hi</body></html>");
    }

    @Test
    void textOverTheLimitIsCut() {
        JsonNode out = render(new SandboxMessage.Result(ViewRenderer.TEXT_MIME, node("\"" + "x".repeat(80) + "\""), null));

        assertThat(out.at("/items/0/text").asText()).hasSize(50);
        assertThat(out.at("/items/0/truncated").asBoolean()).isTrue();
    }

    @Test
    void aClaimedTypeNameIsClippedAndNeverCarriesContent() {
        JsonNode out = render(new SandboxMessage.Unknown("t".repeat(500)));

        assertThat(out.at("/items/0/type").asText()).hasSize(100);
    }

    @Test
    void anEmptyViewHasNoItems() {
        assertThat(render().get("items")).isEmpty();
    }
}
