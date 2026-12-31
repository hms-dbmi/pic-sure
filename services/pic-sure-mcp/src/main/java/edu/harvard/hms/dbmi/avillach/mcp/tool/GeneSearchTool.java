package edu.harvard.hms.dbmi.avillach.mcp.tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.hms.dbmi.avillach.mcp.caller.CallerHeaders;
import edu.harvard.hms.dbmi.avillach.mcp.gateway.GeneClient;
import io.modelcontextprotocol.common.McpTransportContext;

/** MCP tool that checks which genes the data holds variants for, and finds similar names for the ones it does not. */
@Component
public class GeneSearchTool implements AuthorizedChannelTool {

    /** Most names one call may look up. */
    public static final int MAX_NAMES = 25;

    /** Most similar names listed for each searched name. */
    public static final int MAX_SIMILAR = 20;

    /** Longest name accepted, in characters. */
    public static final int MAX_NAME_LENGTH = 50;

    private static final Logger log = LoggerFactory.getLogger(GeneSearchTool.class);

    private final GeneClient genes;

    /** @param genes the gene name client */
    public GeneSearchTool(GeneClient genes) {
        this.genes = genes;
    }

    /**
     * Looks up each name, telling the gene of that name from genes whose names only contain it.
     *
     * @param context the MCP transport context carrying the caller's headers
     * @param names 1 to {@value #MAX_NAMES} gene names, or parts of names
     * @return a match for each distinct name
     * @throws ToolFailure with a model-facing message for a bad argument, a caller with no token, or a failed lookup
     */
    @AuditEvent(type = "SEARCH", action = "gene.search")
    @McpTool(
        name = "search_genes",
        description = """
            Check which genes the PIC-SURE data holds variants for, as the signed-in user. Takes 1 to 25 gene names, such as FTO, or \
            parts of names. For each it returns gene, the name exactly as the data spells it, left out when the data has no gene of \
            that name, and similar, up to 20 other gene names that contain the text, with similarOmitted for the rest. When gene is left \
            out, tell the user its similar names if there are any. If the search fails, say it failed, never that a gene is not in the \
            data. Returns names only, never participant data. Call it before using a gene name in a Gene_with_variant filter, and use the names it returns.""",
        generateOutputSchema = true,
        annotations = @McpTool.McpAnnotations(
            title = "Search genes", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        )
    )
    public GeneSearchResult searchGenes(
        McpTransportContext context, @McpToolParam(description = "1 to 25 gene names or parts of names", required = true) List<String> names
    ) {
        CallerHeaders caller = CallerHeaders.from(context);
        if (caller.authorization() == null || caller.authorization().isBlank()) {
            throw new ToolFailure("The caller has no token, so genes cannot be searched. Sign in to PIC-SURE.");
        }
        List<GeneSearchResult.Match> matches = new ArrayList<>();
        for (String name : validNames(names)) {
            matches.add(match(name, find(name, caller)));
        }
        return new GeneSearchResult(matches);
    }

    private static GeneSearchResult.Match match(String name, List<String> found) {
        String gene = found.stream().filter(name::equals).findFirst().or(() -> found.stream().filter(name::equalsIgnoreCase).findFirst())
            .orElse(null);
        List<String> others = found.stream().filter(other -> !other.equals(gene)).distinct()
            .sorted(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder())).toList();
        List<String> similar = others.stream().limit(MAX_SIMILAR).toList();
        return new GeneSearchResult.Match(name, gene, similar, others.size() - similar.size());
    }

    private List<String> find(String name, CallerHeaders caller) {
        try {
            return genes.genesContaining(name, caller);
        } catch (RestClientResponseException e) {
            log.warn("Gene search failed: status={}", e.getStatusCode().value());
            throw new ToolFailure(switch (e.getStatusCode().value()) {
                case 401 -> "The gateway did not accept this request's credentials. Ask the user to sign in to PIC-SURE again.";
                case 403 -> "The user's PIC-SURE access does not permit searching genes. Do not retry; tell the user.";
                // HPDS fails this lookup when it holds no genomic data, and the query service answers that with a 502.
                case 502 -> "Genes could not be searched: this PIC-SURE may hold no genomic data, or the data service failed. Retry once at "
                    + "most, then tell the user.";
                case 503 -> "Searching genes is not available on this PIC-SURE deployment. Do not retry; tell the user.";
                default -> "The gene search is unavailable. Try again shortly.";
            });
        } catch (RestClientException e) {
            log.warn("Gene search failed: {}", e.getClass().getSimpleName());
            throw new ToolFailure("The gene search is unavailable. Try again shortly.");
        }
    }

    private static Set<String> validNames(List<String> names) {
        if (names == null || names.isEmpty() || names.size() > MAX_NAMES) {
            throw new ToolFailure("Argument 'names' must hold 1 to " + MAX_NAMES + " gene names.");
        }
        Set<String> valid = new LinkedHashSet<>();
        for (int i = 0; i < names.size(); i++) {
            valid.add(ToolArguments.requireText("names[" + i + "]", names.get(i), MAX_NAME_LENGTH).strip());
        }
        return valid;
    }
}
