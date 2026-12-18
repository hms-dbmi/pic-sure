package edu.harvard.hms.dbmi.avillach.hpds.data.phenotype;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PhenoCubeLookupTest {

    @SuppressWarnings("unchecked")
    private static PhenoCube<Double> numericCube() {
        PhenoCube<Double> cube = new PhenoCube<>("\\weight\\", Double.class);
        cube.setSortedByKey(
            new KeyAndValue[] {new KeyAndValue<>(1, 150.0, 300L), new KeyAndValue<>(2, 175.0, 100L), new KeyAndValue<>(3, 150.0, 200L),
                new KeyAndValue<>(4, 200.0, 400L), new KeyAndValue<>(5, 125.0, 500L)}
        );
        return cube;
    }

    @Test
    void addsObservationsToTheLoadingMap() {
        PhenoCube<String> cube = new PhenoCube<>("\\sex\\", String.class);
        cube.add(1, "female", new Date(1000L));
        cube.add(2, "male", null);

        List<KeyAndValue<String>> loading = cube.getLoadingMap();
        assertEquals(List.of(new KeyAndValue<>(1, "female", 1000L), new KeyAndValue<>(2, "male", null)), loading);

        cube.setLoadingMap(new ArrayList<>());
        assertTrue(cube.getLoadingMap().isEmpty());
    }

    @Test
    void findsTheValueForAKey() {
        PhenoCube<Double> cube = numericCube();
        assertEquals(175.0, cube.getValueForKey(2));
        assertNull(cube.getValueForKey(42));
    }

    @Test
    void findsKeysForANumericValue() {
        PhenoCube<Double> cube = numericCube();
        assertEquals(Set.of(1, 3), cube.getKeysForValue(150.0));
        assertEquals(Set.of(), cube.getKeysForValue(160.0));
        assertEquals(Set.of(), cube.getKeysForValue(null));
    }

    @Test
    void findsKeysForACategoricalValue() {
        PhenoCube<String> cube = new PhenoCube<>("\\sex\\", String.class);
        TreeMap<String, TreeSet<Integer>> categories = new TreeMap<>();
        categories.put("female", new TreeSet<>(List.of(1, 3)));
        cube.setCategoryMap(categories);

        assertTrue(cube.isStringType());
        assertEquals(Set.of(1, 3), cube.getKeysForValue("female"));
        assertEquals(Set.of(), cube.getKeysForValue("male"));
    }

    @Test
    void findsKeysAndValuesInARange() {
        PhenoCube<Double> cube = numericCube();
        assertEquals(Set.of(1, 2, 3), cube.getKeysForRange(150.0, 175.0));
        assertEquals(Set.of(1, 2, 3), cube.getKeysForRange(140.0, 180.0));
        assertEquals(Set.of(1, 3, 5), cube.getKeysForRange(null, 160.0));
        assertEquals(Set.of(2, 4), cube.getKeysForRange(160.0, null));
        assertArrayEquals(new Double[] {150.0, 150.0, 175.0}, cube.getValuesForRange(150.0, 175.0));
        assertEquals(5, cube.getEntriesForValueRange(null, null).length);
    }

    @Test
    void valuesOutsideTheCubeMatchNoKeys() {
        PhenoCube<Double> cube = numericCube();
        assertEquals(Set.of(), cube.getKeysForValue(999.0));
        assertEquals(Set.of(), cube.getKeysForValue(1.0));
        assertEquals(Set.of(), cube.getKeysForRange(300.0, 400.0));
        assertEquals(Set.of(), cube.getKeysForRange(300.0, null));
        assertEquals(Set.of(), cube.getKeysForRange(1.0, 100.0));
        assertEquals(Set.of(4), cube.getKeysForRange(200.0, 400.0));
    }

    @Test
    void aRangeWithMinAboveMaxMatchesNoKeys() {
        assertEquals(Set.of(), numericCube().getKeysForRange(200.0, 130.0));
    }

    @Test
    void sortsByValueAndTimestamp() {
        PhenoCube<Double> cube = numericCube();
        assertEquals(List.of(125.0, 150.0, 150.0, 175.0, 200.0), Arrays.stream(cube.sortedByValue()).map(KeyAndValue::getValue).toList());
        assertEquals(List.of(2, 3, 1, 4, 5), Arrays.stream(cube.sortedByTimestamp()).map(KeyAndValue::getKey).toList());
    }

    @Test
    void listsKeysAndValuesInKeyOrder() {
        PhenoCube<Double> cube = numericCube();
        assertEquals(List.of(1, 2, 3, 4, 5), cube.keyBasedIndex());
        assertEquals(List.of(150.0, 175.0, 150.0, 200.0, 125.0), cube.keyBasedArray());
    }

    @Test
    void holdsColumnWidth() {
        PhenoCube<Double> cube = numericCube().setColumnWidth(8);
        assertEquals(8, cube.getColumnWidth());
    }
}
