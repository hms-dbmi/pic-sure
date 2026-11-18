package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Settings for sample exports, bound from the {@code sample} prefix.
 *
 * <p>{@code sample.min-size} is the least number of participants in a sample. A cohort of that size or smaller is exported whole. It
 * defaults to 100, a blank value means the default, and a value below 1 is refused when the properties are bound.
 */
@Component
@ConfigurationProperties(prefix = "sample")
public class SampleProperties {

    static final int DEFAULT_MIN_SIZE = 100;

    private int minSize = DEFAULT_MIN_SIZE;

    /**
     * @return the least number of participants in a sample, always 1 or more
     */
    public Integer getMinSize() {
        return minSize;
    }

    /**
     * Sets the least number of participants in a sample.
     *
     * @param minSize the size, or null to keep the default of 100
     * @throws IllegalArgumentException when the size is below 1
     */
    public void setMinSize(Integer minSize) {
        if (minSize == null) {
            this.minSize = DEFAULT_MIN_SIZE;
            return;
        }
        if (minSize < 1) {
            throw new IllegalArgumentException("sample.min-size (SAMPLE_MIN_SIZE) must be 1 or more, but was " + minSize);
        }
        this.minSize = minSize;
    }
}
