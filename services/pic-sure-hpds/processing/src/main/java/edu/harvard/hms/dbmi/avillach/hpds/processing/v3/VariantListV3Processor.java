
package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import com.google.common.base.Joiner;
import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.VariableVariantMasks;
import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.VariantMask;
import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.VariantSpec;
import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.caching.VariantBucketHolder;
import edu.harvard.hms.dbmi.avillach.hpds.data.phenotype.PhenoCube;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Query;
import edu.harvard.hms.dbmi.avillach.hpds.exception.NotEnoughMemoryException;
import edu.harvard.hms.dbmi.avillach.hpds.processing.ColumnSorter;
import edu.harvard.hms.dbmi.avillach.hpds.processing.GenomicProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Note: This class was copied from {@link edu.harvard.hms.dbmi.avillach.hpds.processing.VariantListProcessor} and updated to use new Query
 * entity
 */
@Component
public class VariantListV3Processor implements HpdsV3Processor {

    private final GenomicProcessor genomicProcessor;

    private static final Logger log = LoggerFactory.getLogger(VariantListV3Processor.class);

    private static final Joiner VARIANT_LIST_JOINER = Joiner.on(", ");

    private final boolean vcfExcerptEnabled;
    private final boolean aggregateVcfExcerptEnabled;
    private final boolean variantListEnabled;
    private final String idCubeName;

    private final QueryExecutor queryExecutor;
    private final ColumnSorter columnSorter;

    private final PartitionedPhenotypicObservationStore phenotypicObservationStore;


    @Autowired
    public VariantListV3Processor(
        QueryExecutor queryExecutor, GenomicProcessor genomicProcessor, ColumnSorter columnSorter,
        PartitionedPhenotypicObservationStore phenotypicObservationStore, @Value("${VCF_EXCERPT_ENABLED:false}") boolean vcfExcerptEnabled,
        @Value("${AGGREGATE_VCF_EXCERPT_ENABLED:false}") boolean aggregateVcfExcerptEnabled,
        @Value("${ID_CUBE_NAME:NONE}") String idCubeName
    ) {
        this.queryExecutor = queryExecutor;
        this.genomicProcessor = genomicProcessor;
        this.columnSorter = columnSorter;
        this.phenotypicObservationStore = phenotypicObservationStore;

        this.vcfExcerptEnabled = vcfExcerptEnabled;
        // always enable aggregate queries if full queries are permitted.
        this.aggregateVcfExcerptEnabled = this.vcfExcerptEnabled || aggregateVcfExcerptEnabled;
        this.variantListEnabled = this.vcfExcerptEnabled || this.aggregateVcfExcerptEnabled;
        this.idCubeName = idCubeName;

    }

    @Override
    public void runQuery(Query query, AsyncResult asyncResult) throws NotEnoughMemoryException {
        throw new RuntimeException("Not implemented");
    }

    /**
     * Gets a list of variants for a given query.
     *
     * @return a List of VariantSpec strings that would be eligible to filter patients if the incomingQuery was run as a COUNT query.
     */
    public String runVariantListQuery(Query query) {

        if (!variantListEnabled) {
            log.warn("VARIANT_LIST query attempted, but not enabled.");
            return "VARIANT_LIST query type not allowed";
        }

        return "[" + VARIANT_LIST_JOINER.join(queryExecutor.getVariantList(query)) + "]";
    }

    /**
     * This method takes a Query input (expected but not validated to be expected result type = VCF_EXCERPT) and returns a tab separated
     * string representing a table describing the variants described by the query and the associated zygosities of subjects identified by
     * the query. it includes a header row describing each column. <p> The output columns start with the variant description (chromosome,
     * position reference allele, and subsitution), continuing with a series of columns describing the Info columns associated with the
     * variant data. A count of how many subjects in the result set have/do not have comes next, followed by one column per patient. <p> The
     * default patientId header value can be overridden by passing the ID_CUBE_NAME environment variable to the java VM.
     * 
     * @param query A VCF_EXCERPT type query
     * @param includePatientData whether to include patient specific data
     * @return A Tab-separated string with one line per variant and one column per patient (plus variant data columns)
     */
    public String runVcfExcerptQuery(Query query, boolean includePatientData) {

        if (includePatientData && !vcfExcerptEnabled) {
            log.warn("VCF_EXCERPT query attempted, but not enabled.");
            return "VCF_EXCERPT query type not allowed";
        } else if (!includePatientData && !aggregateVcfExcerptEnabled) {
            log.warn("AGGREGATE_VCF_EXCERPT query attempted, but not enabled.");
            return "AGGREGATE_VCF_EXCERPT query type not allowed";
        }


        log.info("Running VCF Extract query");

        Collection<String> variantList = queryExecutor.getVariantList(query);

        log.debug("variantList Size " + variantList.size());

        Map<String, Set<String>> metadata = genomicProcessor.getVariantMetadata(variantList);

        log.debug("metadata size " + metadata.size());

        // Sort the variantSpecs so that the user doesn't lose their mind
        TreeMap<String, Set<String>> metadataSorted = new TreeMap<>(Comparator.comparing(VariantSpec::new));
        metadataSorted.putAll(metadata);
        metadata = metadataSorted;

        if (metadata.isEmpty()) {
            return "No Variants Found\n"; // UI uses newlines to show result count
        } else {
            log.debug("Found " + metadata.size() + " varaints");
        }

        Optional<PhenoCube<?>> idCube = Optional.empty();
        if (!idCubeName.contentEquals("NONE")) {
            idCube = phenotypicObservationStore.getCube(idCubeName, query.consentValues());
        }

        //
        // Build the header row
        //
        StringBuilder builder = new StringBuilder();

        // 5 columns for gene info
        builder.append("CHROM\tPOSITION\tREF\tALT");

        List<String> infoStoreColumns = columnSorter.sortInfoColumns(queryExecutor.getInfoStoreColumns());
        // now add the variant metadata column headers
        for (String key : infoStoreColumns) {
            builder.append("\t").append(key);
        }

        // patient count columns
        builder.append("\tPatients with this variant in subset\tPatients with this variant NOT in subset");

        // then one column per patient. We also need to identify the patient ID and
        // map it to the right index in the bit mask fields.
        Set<Integer> patientSubset = queryExecutor.getPatientSubsetForQuery(query);
        log.debug("identified " + patientSubset.size() + " patients from query");
        Map<String, Integer> patientIndexMap = new LinkedHashMap<>(); // keep a map for quick index lookups
        VariantMask patientMasks = queryExecutor.createMaskForPatientSet(patientSubset);
        int index = 0;


        for (String patientId : queryExecutor.getPatientIds()) {
            Integer idInt = Integer.parseInt(patientId);
            if (patientSubset.contains(idInt)) {
                patientIndexMap.put(patientId, index);
                if (includePatientData) {
                    idCube.ifPresentOrElse(phenoCube -> {
                        String value = (String) phenoCube.getValueForKey(idInt);
                        if (value == null) {
                            builder.append("\t").append(patientId);
                        } else {
                            builder.append("\t").append(phenoCube.getValueForKey(idInt));
                        }
                    }, () -> builder.append("\t").append(patientId));
                }
            }
            index++;

            if (patientIndexMap.size() >= patientSubset.size()) {
                log.debug("Found all " + patientIndexMap.size() + " patient Indices at index " + index);
                break;
            }
        }
        // End of headers
        builder.append("\n");
        VariantBucketHolder<VariableVariantMasks> variantMaskBucketHolder = new VariantBucketHolder<VariableVariantMasks>();

        // loop over the variants identified, and build an output row
        metadata.forEach((String variantSpec, Set<String> variantMetadata) -> {

            String[] variantDataColumns = variantSpec.split(",");
            // 4 fixed columns in variant ID (CHROM POSITION REF ALT)
            for (int i = 0; i < 4; i++) {
                if (i > 0) {
                    builder.append("\t");
                }
                if (i < variantDataColumns.length) {
                    builder.append(variantDataColumns[i]);
                }
            }
            Map<String, Set<String>> variantColumnMap = new HashMap<String, Set<String>>();
            for (String infoColumns : variantMetadata) {
                // data is in a single semi-colon delimited string.
                // e.g., key1=value1;key2=value2;....

                String[] metaDataColumns = infoColumns.split(";");

                for (String key : metaDataColumns) {
                    String[] keyValue = key.split("=");
                    if (keyValue.length == 2 && keyValue[1] != null) {
                        Set<String> existingValues = variantColumnMap.computeIfAbsent(keyValue[0], k -> new HashSet<>());
                        existingValues.add(keyValue[1]);
                    }
                }
            }

            // need to make sure columns are pushed out in the right order; use same iterator as headers
            for (String key : infoStoreColumns) {
                Set<String> columnMeta = variantColumnMap.get(key);
                if (columnMeta != null) {
                    // collect our sets to a single entry
                    builder.append("\t").append(columnMeta.stream().map(String::toString).collect(Collectors.joining(",")));
                } else {
                    builder.append("\tnull");
                }
            }

            VariableVariantMasks masks = queryExecutor.getMasks(variantSpec, variantMaskBucketHolder).get();

            // Patient count = (hetero mask | homo mask) & patient mask
            VariantMask heteroOrHomoMask = orNullableMasks(heterozygousMaskForPatientCount(masks), masks.homozygousMask);
            int patientCount = heteroOrHomoMask == null ? 0 : (heteroOrHomoMask.intersection(patientMasks).bitCount());

            int bitCount = masks.heterozygousMask == null ? 0 : (masks.heterozygousMask.bitCount());
            bitCount += masks.homozygousMask == null ? 0 : (masks.homozygousMask.bitCount());

            // count how many patients have genomic data available
            int patientsWithVariantsCount = patientMasks.bitCount();


            // (patients with/total) in subset \t (patients with/total) out of subset.
            builder.append("\t").append(patientCount).append("/").append(patientIndexMap.size()).append("\t")
                .append(bitCount - patientCount).append("/").append(patientsWithVariantsCount - patientIndexMap.size());

            if (includePatientData) {
                // track the number of subjects without the variant; use a second builder to keep the column order
                StringBuilder patientListBuilder = new StringBuilder();

                for (Integer patientIndex : patientIndexMap.values()) {
                    patientListBuilder.append("\t").append(genotypeOf(masks, patientIndex));
                }
                builder.append(patientListBuilder);
            }

            builder.append("\n");
        });


        return builder.toString();
    }

    /**
     * Returns the genotype to export for one patient. A variant that appears on more than one row of the source VCF can place a patient in
     * several masks, so a called genotype takes precedence over a no-call.
     *
     * @param masks the masks of the variant
     * @param patientIndex the position of the patient in the masks
     * @return the genotype in VCF notation, 0/0 when the patient is in none of the masks
     */
    private static String genotypeOf(VariableVariantMasks masks, int patientIndex) {
        if (contains(masks.heterozygousMask, patientIndex)) {
            return "0/1";
        }
        if (contains(masks.homozygousMask, patientIndex)) {
            return "1/1";
        }
        if (contains(masks.heterozygousNoCallMask, patientIndex)) {
            return "./1";
        }
        if (contains(masks.homozygousNoCallMask, patientIndex)) {
            return "./.";
        }
        return "0/0";
    }

    private static boolean contains(VariantMask mask, int patientIndex) {
        return mask != null && mask.testBit(patientIndex);
    }

    /**
     * Returns the mask that stands for heterozygous patients in the patient count column. Heterozygous no-calls are counted only when the
     * variant has no called heterozygous patient. Homozygous no-calls are never counted.
     */
    private static VariantMask heterozygousMaskForPatientCount(VariableVariantMasks masks) {
        return masks.heterozygousMask != null ? masks.heterozygousMask : masks.heterozygousNoCallMask;
    }

    private VariantMask orNullableMasks(VariantMask heteroMask, VariantMask homoMask) {
        if (heteroMask != null) {
            if (homoMask != null) {
                return heteroMask.union(homoMask);
            }
            return heteroMask;
        } else {
            return homoMask;
        }
    }

    public String[] getHeaderRow(Query query) {
        return null;
    }
}
