package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowPeekTest {

    private static final String LOAD = "import pandas as pd\ndf = pd.read_csv('cohort-1.csv')\n";

    @Test
    void findsTheFirstOrLastRowsOfTheData() {
        for (
            String code : List.of(
                LOAD + "print(f\"\\n--- First 5 rows ---\")\nprint(df.head())", LOAD + "print(df['patient_id'].head(5).tolist())",
                LOAD + "df.tail(3)", LOAD + "print(f'{df.head()}')", LOAD + "print(df[['AGE', 'SEX']].head())",
                LOAD + "print(df.sort_values('AGE')\n      .head(10))", LOAD + "older = df[df['AGE'] > 40]\nprint(older.head())",
                LOAD + "merged = df.merge(other, on='Patient ID')\nmerged.head()", LOAD + "print(df.groupby('SEX').head(2))",
                LOAD + "print(df['SIZE (cm]'].head())", "print(pd.read_csv('cohort-1.csv').head())",
                "df = (pd.read_csv('cohort-1.csv')\n    .dropna())\ndf.head()", "print(df.head())"
            )
        ) {
            assertTrue(RowPeek.in(code), code);
        }
    }

    @Test
    void leavesSummariesAndOtherCodeAlone() {
        for (
            String code : List.of(
                LOAD + "print(df['SEX'].value_counts().head(10))", LOAD + "counts = df['SEX'].value_counts()\nprint(counts.head(10))",
                LOAD + "print(df.groupby('SEX')['AGE'].mean().sort_values().head())",
                LOAD + "df = df.groupby('SEX').size()\nprint(df.head())", LOAD + "top = pd.DataFrame(results)\nprint(top.head())",
                LOAD + "print(df.shape, df.describe())", LOAD + "boot = df.sample(frac=1, replace=True)\nprint(boot['AGE'].mean())",
                LOAD + "# print(df.head())\nprint(len(df))", LOAD + "print('head() is not used')",
                LOAD + "summary = summarise(df)\nsummary.head()", LOAD + "print(pd.crosstab(df['SEX'], df['AGE']).head())",
                LOAD + "head = 3\nprint(head)"
            )
        ) {
            assertFalse(RowPeek.in(code), code);
        }
    }

    @Test
    void unfinishedOrVeryLongCodeEndsQuickly() {
        assertFalse(RowPeek.in("df[(\"never closed"));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> RowPeek.in("a[(".repeat(20_000)));
    }
}
