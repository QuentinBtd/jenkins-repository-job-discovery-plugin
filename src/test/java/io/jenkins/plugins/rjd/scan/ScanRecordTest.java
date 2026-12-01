package io.jenkins.plugins.rjd.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Warnings are bounded like actions and errors, with a count of what was dropped. */
class ScanRecordTest {
    @Test
    void warningsAreBounded() {
        ScanRecord r = new ScanRecord();
        for (int i = 0; i <= ScanRecord.MAX_LINES; i++) {
            r.addWarning("w" + i);
        }
        assertEquals(ScanRecord.MAX_LINES, r.warnings.size());
        assertEquals(1, r.getWarningsOmitted());
    }

    /** A cut plan says how much was cut. */
    @Test
    void cutPlanSaysSo() {
        ScanRecord r = new ScanRecord();
        for (int i = 0; i < ScanRecord.MAX_LINES + 1; i++) {
            r.addAction("UPDATE_JOB j" + i);
        }
        org.junit.jupiter.api.Assertions.assertEquals("showing 500 of 501", r.getActionsCount());
    }

    /** Errors beyond the stored 500 are counted, not lost. */
    @Test
    void omittedErrorsAreCounted() {
        ScanRecord r = new ScanRecord();
        for (int i = 0; i < ScanRecord.MAX_LINES + 1; i++) {
            r.addError("repo" + i + ": read failed");
        }
        org.junit.jupiter.api.Assertions.assertEquals(ScanRecord.MAX_LINES, r.errors.size());
        org.junit.jupiter.api.Assertions.assertEquals(1, r.getErrorsOmitted());
    }

    /** One long line (repository text) is cut, not kept whole in the saved history. */
    @org.junit.jupiter.api.Test
    void longLinesAreCut() {
        ScanRecord r = new ScanRecord();
        r.addError("x".repeat(100_000));
        org.junit.jupiter.api.Assertions.assertTrue(r.errors.get(0).length() < ScanRecord.MAX_LINE_CHARS + 20);
        org.junit.jupiter.api.Assertions.assertTrue(r.errors.get(0).endsWith("(cut)"));
    }
}
