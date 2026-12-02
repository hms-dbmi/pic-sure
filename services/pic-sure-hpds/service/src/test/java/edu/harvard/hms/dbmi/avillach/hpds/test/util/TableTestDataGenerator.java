package edu.harvard.hms.dbmi.avillach.hpds.test.util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * Writes the parquet tables in {@code src/test/resources/tables/} that the table integration tests query. Patient ids and consents match
 * the phenotypic test partitions: partition1 holds 197506–197999, partition2 198000–198999, partition3 199000–199999 and partition4
 * 200000–202483. Run from the service module directory after changing the data, and commit the regenerated files.
 */
public class TableTestDataGenerator {

    static final String MEDICATIONS = "\\open_access-1000Genomes\\data\\MEDICATIONS\\";
    static final String LAB_RESULTS = "\\open_access-1000Genomes\\data\\LAB_RESULTS\\";
    static final String DIAGNOSES = "\\open_access-1000Genomes\\data\\DIAGNOSES\\";

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args.length > 0 ? args[0] : "src/test/resources/tables");
        Files.createDirectories(directory);
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:"); Statement statement = connection.createStatement()) {
            // 197508 and 199000 have metformin in one row and an active prescription in another, but no active metformin row.
            write(statement, directory.resolve("medications.parquet"), MEDICATIONS, """
                SELECT * FROM (VALUES
                    (197506, 'partition1', 'metformin', 500.0, true),
                    (197506, 'partition1', 'lisinopril', 10.0, true),
                    (197508, 'partition1', 'metformin', 250.0, false),
                    (197508, 'partition1', 'atorvastatin', 40.0, true),
                    (197509, 'partition1', 'metformin', 1000.0, true),
                    (197510, 'partition1', 'lisinopril', 20.0, true),
                    (197510, 'partition1', 'metformin', NULL, true),
                    (197511, 'partition1', 'atorvastatin', 20.0, NULL),
                    (197512, 'partition1', 'metformin', 500.0, true),
                    (198004, 'partition2', 'metformin', 850.0, true),
                    (199000, 'partition3', 'metformin', 500.0, false),
                    (199000, 'partition3', 'lisinopril', 40.0, true),
                    (200002, 'partition4', 'insulin', 30.0, true)
                ) AS t(patient_id, consent, drug, dose_mg, active)
                """, "patient_id::INTEGER AS patient_id, consent, drug, dose_mg::DOUBLE AS dose_mg, active");

            // A BIGINT patient id, and a pending result with a null value and null flag.
            write(
                statement, directory.resolve("lab_results.parquet"), LAB_RESULTS, """
                    SELECT * FROM (VALUES
                        (197506, 'partition1', 'HbA1c', 7.2, '%', true, 1),
                        (197506, 'partition1', 'HbA1c', 6.1, '%', false, 2),
                        (197508, 'partition1', 'HbA1c', 5.4, '%', false, 1),
                        (197508, 'partition1', 'LDL', 160.0, 'mg/dL', true, 1),
                        (197509, 'partition1', 'HbA1c', 8.0, '%', true, 1),
                        (197510, 'partition1', 'LDL', 90.0, 'mg/dL', false, 1),
                        (197510, 'partition1', 'HbA1c', NULL, '%', NULL, 2),
                        (197513, 'partition1', 'HbA1c', 6.8, '%', true, 1),
                        (198001, 'partition2', 'HbA1c', 7.5, '%', true, 1),
                        (199001, 'partition3', 'LDL', 190.0, 'mg/dL', true, 1)
                    ) AS t(patient_id, consent, test_name, result, unit, abnormal, visit)
                    """,
                "patient_id::BIGINT AS patient_id, consent, test_name, result::DOUBLE AS result, unit, abnormal, visit::INTEGER AS visit"
            );

            write(
                statement, directory.resolve("diagnoses.parquet"), DIAGNOSES, """
                    SELECT * FROM (VALUES
                        (197506, 'partition1', 'E11', 'Type 2 diabetes', true, 38),
                        (197509, 'partition1', 'E11', 'Type 2 diabetes', true, 45),
                        (197510, 'partition1', 'I10', 'Hypertension', true, 40),
                        (197511, 'partition1', 'E78', 'Hyperlipidemia', true, NULL),
                        (198004, 'partition2', 'E11', 'Type 2 diabetes', true, NULL),
                        (199000, 'partition3', 'J45', 'Asthma', false, 12),
                        (200002, 'partition4', 'E10', 'Type 1 diabetes', true, 9)
                    ) AS t(patient_id, consent, code, description, chronic, age_at_diagnosis)
                    """,
                "patient_id::INTEGER AS patient_id, consent, code, description, chronic, age_at_diagnosis::INTEGER AS age_at_diagnosis"
            );
        }
    }

    private static void write(Statement statement, Path file, String conceptPath, String rows, String columns) throws Exception {
        Files.deleteIfExists(file);
        statement.execute(
            "COPY (SELECT " + columns + " FROM (" + rows + ") ORDER BY consent, patient_id) TO '" + file.toAbsolutePath()
                + "' (FORMAT parquet, KV_METADATA {concept_path: '" + conceptPath.replace("'", "''") + "'})"
        );
    }
}
