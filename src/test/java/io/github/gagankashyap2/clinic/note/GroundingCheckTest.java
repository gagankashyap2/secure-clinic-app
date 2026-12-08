package io.github.gagankashyap2.clinic.note;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class GroundingCheckTest {

    private static final String NOTE = "Pt's cough: 2 weeks. No fever. BP 120/80, weight 70.5 kg.";

    @Test
    void ignoresCaseGrammarPossessivesAndPunctuation() {
        assertThat(GroundingCheck.unsupported(NOTE,
                "**Summary:** The patient reports a COUGH for 2 weeks, with no fever. Weight: 70.5 kg; BP 120/80."))
                .isEmpty();
    }

    @Test
    void listsAbsentNumbersAndWordsOnce() {
        assertThat(GroundingCheck.unsupported(NOTE, "Asthma. Cough 3 weeks. Asthma, weight 70 kg."))
                .containsExactly("asthma", "3", "70");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Dose .5 mg        | Dose 5 mg         | 5
            Dose 5 mg         | Dose .5 mg        | .5
            Base excess -2    | Base excess 2     | 2
            Base excess 2     | Base excess -2    | -2
            Troponin <5       | Troponin >5       | >5
            Troponin < 5      | Troponin 5        | 5
            Troponin ≤5       | Troponin ≥5       | ≥5
            Saturation 95 %   | Saturation 95     | 95
            Fall of 5         | Fall of 5%        | 5%
            HIV -             | HIV +             | hiv+
            HIV: +, HBV -     | HIV -             | hiv-
            Group O(+) today  | Group O-          | o-
            HCV -ve, TB +ve   | HCV +             | hcv+
            He is well        | She is well       | she
            His cough         | Her cough         | her
            Cough, had fever  | Cough, has fever  | has
            Pain was severe   | Pain is severe    | is
            Hepatitis B       | Hepatitis A       | hepatitis a
            """)
    void aChangeOfMeaningIsListed(String note, String summary, String listed) {
        assertThat(GroundingCheck.unsupported(note, summary)).contains(listed);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Troponin < 5, saturation 95%    | Troponin <5, saturation 95 %
            HIV-ve. Group O +               | HIV -, group O+
            Cough 3-4 days, follow-up       | Cough 3-4 days - follow-up
            Rest. Fluids.                   | - Rest - Fluids
            Hepatitis A, a cough            | A cough. Hepatitis A.
            """)
    void harmlessDifferencesInWritingAreNotListed(String note, String summary) {
        assertThat(GroundingCheck.unsupported(note, summary)).isEmpty();
    }

    @Test
    void anAddedNegationIsListed() {
        assertThat(GroundingCheck.unsupported("Fever and cough.", "Not fever.")).containsExactly("not");
    }

    /** The documented limit: the words are all in the note, so these changes of meaning pass. */
    @Test
    void cannotSeeADroppedNegationOrSwappedValues() {
        assertThat(GroundingCheck.unsupported(NOTE, "Fever. BP 80/120.")).isEmpty();
    }
}
