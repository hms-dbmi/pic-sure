package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class ViewRendererTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ViewRenderer renderer = new ViewRenderer(new ViewRenderer.Limits(1024, 3, 50, 10_000));

    private JsonNode render(SandboxMessage... messages) {
        // Through the wire form, so numbers compare as the browser would receive them.
        try {
            return node(JSON.writeValueAsString(renderer.render(new UiView(List.of(messages)))));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode node(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String png() {
        return Base64.getEncoder().encodeToString(pngBytes(100, 50, 0));
    }

    /** A PNG signature and IHDR declaring width x height, then {@code extra} bytes of filler. Not a decodable image. */
    private static byte[] pngBytes(long width, long height, int extra) {
        ByteBuffer b = ByteBuffer.allocate(24 + extra);
        b.put(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}).putInt(13).put(new byte[] {'I', 'H', 'D', 'R'});
        b.putInt((int) width).putInt((int) height);
        return b.array();
    }

    private static SandboxMessage.Result figure(byte[] bytes) {
        return new SandboxMessage.Result(ViewRenderer.PNG_MIME, node("\"" + Base64.getEncoder().encodeToString(bytes) + "\""), null);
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

        assertThat(out.at("/items/0/text").asText()).isEqualTo("x".repeat(50) + "\n... truncated");
        assertThat(out.at("/items/0/truncated").asBoolean()).isTrue();
    }

    @Test
    void aPngThatDeclaresMoreThanThePixelLimitIsWithheld() {
        JsonNode out = render(figure(pngBytes(60_000, 60_000, 0)), figure(pngBytes(101, 100, 0)), figure(pngBytes(100, 100, 0)));

        assertThat(out.at("/items/0/kind").asText()).isEqualTo("withheld");
        assertThat(out.at("/items/0/png").isMissingNode()).isTrue();
        assertThat(out.at("/items/1/kind").asText()).as("10,100 pixels is over the 10,000 limit").isEqualTo("withheld");
        assertThat(out.at("/items/2/kind").asText()).as("exactly the limit is shown").isEqualTo("figure");
    }

    @Test
    void aPngWhosePixelCountOverflowsALongIsWithheld() {
        // 0xFFFFFFFF x 0xFFFFFFFF is about 1.8e19, over 2^63, so a plain multiplication wraps negative and would pass the limit.
        JsonNode out = render(figure(pngBytes(0xFFFFFFFFL, 0xFFFFFFFFL, 0)), figure(pngBytes(3_100_000_000L, 3_100_000_000L, 0)));

        for (JsonNode item : out.get("items")) {
            assertThat(item.get("kind").asText()).isEqualTo("withheld");
        }
    }

    @Test
    void aTracebackThatExactlyFillsTheLimitGetsNoBlankLineBeforeTheNote() {
        JsonNode out = render(new SandboxMessage.Error("E", "v", List.of("a".repeat(50), "b")));

        assertThat(out.at("/items/0/traceback")).hasSize(2);
        assertThat(out.at("/items/0/traceback/1").asText()).isEqualTo("... truncated");
    }

    @Test
    void aPngWithoutAnIhdrHeaderOrWithAZeroSideIsWithheld() {
        byte[] noIhdr = pngBytes(10, 10, 0);
        noIhdr[12] = 'X';
        JsonNode out = render(figure(noIhdr), figure(pngBytes(0, 10, 0)), figure(pngBytes(10, 0, 0)), figure(pngBytes(0xFFFFFFFFL, 1, 0)));

        for (JsonNode item : out.get("items")) {
            assertThat(item.get("kind").asText()).isEqualTo("withheld");
        }
    }

    @Test
    void aPngJustWithinTheByteLimitIsShownAndOneByteOverIsWithheld() {
        JsonNode out = render(figure(pngBytes(10, 10, 1024 - 24)), figure(pngBytes(10, 10, 1025 - 24)));

        assertThat(out.at("/items/0/kind").asText()).isEqualTo("figure");
        assertThat(out.at("/items/1/kind").asText()).isEqualTo("withheld");
    }

    @Test
    void aTracebackLineLongerThanTheLimitIsKeptCutWithANote() {
        JsonNode out = render(new SandboxMessage.Error("ValueError", "bad", List.of("short", "y".repeat(500), "never reached")));

        JsonNode traceback = out.at("/items/0/traceback");
        assertThat(traceback).hasSize(3);
        assertThat(traceback.get(0).asText()).isEqualTo("short");
        assertThat(traceback.get(1).asText()).isEqualTo("y".repeat(45));
        assertThat(traceback.get(2).asText()).isEqualTo("... truncated");
        assertThat(out.at("/items/0/truncated").asBoolean()).isTrue();
    }

    @Test
    void aTracebackWithinTheLimitIsWholeAndNotMarked() {
        JsonNode out = render(new SandboxMessage.Error("E", "v", List.of("a".repeat(25), "b".repeat(25))));

        assertThat(out.at("/items/0/traceback")).hasSize(2);
        assertThat(out.at("/items/0/truncated").isMissingNode()).isTrue();
    }

    @Test
    void aLongErrorNameOrValueIsCutWithANote() {
        JsonNode out = render(new SandboxMessage.Error("E".repeat(80), "v".repeat(80), List.of()));

        assertThat(out.at("/items/0/ename").asText()).isEqualTo("E".repeat(50) + " ... truncated");
        assertThat(out.at("/items/0/evalue").asText()).isEqualTo("v".repeat(50) + " ... truncated");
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

    @Test
    void theTableCountsAreComputedNotEchoedFromTheSandbox() {
        String cols = "\"columns\":[{\"name\":\"n\",\"dtype\":\"int64\"}]";
        JsonNode out = render(
            new SandboxMessage.Result(ViewRenderer.TABLE_MIME, node("{" + cols + ",\"rows\":[[1],[2],[3]]}"), null),
            new SandboxMessage.Result(ViewRenderer.TABLE_MIME, node("{" + cols + ",\"rows\":[[1],[2],[3],[4]]}"), null),
            new SandboxMessage.Result(
                ViewRenderer.TABLE_MIME, node("{" + cols + ",\"rows\":[[1],[2]],\"totalRows\":1,\"truncated\":true}"), null
            )
        );

        assertThat(out.at("/items/0/truncated").asBoolean()).as("exactly at the 3-row limit").isFalse();
        assertThat(out.at("/items/0/totalRows").asLong()).isEqualTo(3);
        assertThat(out.at("/items/1/truncated").asBoolean()).as("one over the limit").isTrue();
        assertThat(out.at("/items/1/totalRows").asLong()).as("no total reported, so the rows seen").isEqualTo(4);
        assertThat(out.at("/items/2/totalRows").asLong()).as("a total below the rows sent is not believed").isEqualTo(2);
        assertThat(out.at("/items/2/truncated").asBoolean()).isFalse();
    }

    @Test
    void outputOfOneStreamIsJoinedAndAResultBreaksTheRun() {
        JsonNode out = render(
            new SandboxMessage.Stream("stdout", "a"), new SandboxMessage.Stream("stdout", "b"), new SandboxMessage.Stream("stderr", "c"),
            new SandboxMessage.Result(ViewRenderer.TEXT_MIME, node("\"r\""), null), new SandboxMessage.Stream("stderr", "d")
        );

        assertThat(out.get("items")).hasSize(4);
        assertThat(out.at("/items/0")).isEqualTo(node("{\"kind\":\"text\",\"stream\":\"stdout\",\"text\":\"ab\"}"));
        assertThat(out.at("/items/1")).isEqualTo(node("{\"kind\":\"text\",\"stream\":\"stderr\",\"text\":\"c\"}"));
        assertThat(out.at("/items/2")).isEqualTo(node("{\"kind\":\"text\",\"text\":\"r\"}"));
        assertThat(out.at("/items/3")).isEqualTo(node("{\"kind\":\"text\",\"stream\":\"stderr\",\"text\":\"d\"}"));
    }

    @Test
    void joinedStreamOutputOverTheLimitIsCutWithANote() {
        JsonNode out = render(new SandboxMessage.Stream("stdout", "x".repeat(40)), new SandboxMessage.Stream("stdout", "y".repeat(40)));

        assertThat(out.at("/items/0/text").asText()).isEqualTo("x".repeat(40) + "y".repeat(10) + "\n... truncated");
        assertThat(out.at("/items/0/truncated").asBoolean()).isTrue();
    }

    @Test
    void outputOfAnUnknownStreamIsWithheld() {
        JsonNode out = render(new SandboxMessage.Stream("stdin", "secret"));

        assertThat(out.at("/items/0/kind").asText()).isEqualTo("withheld");
        assertThat(out.toString()).doesNotContain("secret");
    }

    @Test
    void aFiguresAltTextJoinsTitleAndAxisLabelsAndIsClipped() {
        String png = png();
        JsonNode out = render(
            new SandboxMessage.Result(
                ViewRenderer.PNG_MIME, node("\"" + png + "\""),
                node("{\"title\":\" Ages \",\"axes\":[{\"title\":\"A\",\"xlabel\":\"x\",\"ylabel\":\" \"},{\"ylabel\":\"y\"}]}")
            ), new SandboxMessage.Result(ViewRenderer.PNG_MIME, node("\"" + png + "\""), node("{\"title\":\"" + "t".repeat(500) + "\"}")),
            new SandboxMessage.Result(ViewRenderer.PNG_MIME, node("\"" + png + "\""), node("{\"axes\":[]}"))
        );

        assertThat(out.at("/items/0/alt").asText()).isEqualTo("Ages; A; x; y");
        assertThat(out.at("/items/1/alt").asText()).hasSize(300);
        assertThat(out.at("/items/2/alt").isMissingNode()).as("no labels, no alt").isTrue();
    }
}
