package com.posthog.surveys;

import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class SurveyJavaCompatibilityTest {
    @Test
    public void legacyConstructorAndCopyRemainAvailableToJava() {
        Survey survey = new Survey(
            "survey", "Survey", SurveyType.POPOVER, Collections.emptyList(),
            null, null, null, null, null, null, null, null, null, null, null, null, null
        );
        Survey copy = survey.copy(
            "survey", "Renamed", SurveyType.POPOVER, Collections.emptyList(),
            null, null, null, null, null, null, null, null, null, null, null, null, null
        );
        assertEquals("survey", survey.getId());
        assertEquals("Renamed", copy.getName());
    }

    @Test
    public void legacyDisplayAppearanceConstructorAndCopyRemainAvailableToJava() {
        PostHogDisplaySurveyAppearance appearance = new PostHogDisplaySurveyAppearance(
            "Font", null, null, null, null, null, null, null, null, null, null, null, null, null,
            false, null, null, null, null, false, null, null, null, null
        );
        PostHogDisplaySurveyAppearance copy = appearance.copy(
            "Other", null, null, null, null, null, null, null, null, null, null, null, null, null,
            false, null, null, null, null, false, null, null, null, null
        );
        assertEquals("Font", appearance.getFontFamily());
        assertEquals("Other", copy.getFontFamily());
        assertNull(copy.getSkipButtonText());
    }

    @Test
    public void legacySurveyAppearanceConstructorAndCopyRemainAvailableToJava() {
        SurveyAppearance appearance = new SurveyAppearance(
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, "#000", null, null, null, null, null, null, null, null, null, null, null, null
        );
        SurveyAppearance copy = appearance.copy(
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, "#111", null, null, null, null, null, null, null, null, null, null, null, null
        );
        assertEquals("#000", appearance.getBorderColor());
        assertEquals("#111", copy.getBorderColor());
        assertNull(copy.getSkipButtonText());
    }

    @Test
    public void legacySurveyTranslationConstructorAndCopyRemainAvailableToJava() {
        SurveyTranslation translation = new SurveyTranslation("Name", null, null, null, null, null, null);
        SurveyTranslation copy = translation.copy("Renamed", null, null, null, null, null, null);
        assertEquals("Name", translation.getName());
        assertEquals("Renamed", copy.getName());
        assertNull(copy.getSkipButtonText());
    }
}
