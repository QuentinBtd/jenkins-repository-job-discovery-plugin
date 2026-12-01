package io.jenkins.plugins.rjd.scan;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Bounded summary of one scan, persisted in the scan history. */
@edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
        value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD",
        justification = "XStream-persisted data holder")
public class ScanRecord {
    public String source;
    public String scope;
    public boolean dryRun;
    public String trigger;
    public long started;
    public long finished;
    public String outcome;
    public int repositories;
    public boolean enumerationComplete;
    public Map<String, Long> counts = new TreeMap<>();
    public List<String> actions = new ArrayList<>();
    public List<String> errors = new ArrayList<>();
    public List<String> warnings = new ArrayList<>();
    /** No longer filled (nothing read it, and it made every history rewrite large); kept to load old files. */
    @Deprecated
    public Map<String, String> revisions;

    static final int MAX_LINES = 500;

    static final int MAX_LINE_CHARS = 2000;

    /** Redacted first (credentials are never half cut), then bounded: lines can carry repository text. */
    private static String capped(String s) {
        String r = ScanService.redact(s);
        return r != null && r.length() > MAX_LINE_CHARS ? r.substring(0, MAX_LINE_CHARS) + "… (cut)" : r;
    }

    /** Actions beyond {@link #MAX_LINES}, counted but not kept. */
    private int actionsOmitted;

    /** "12", or "showing 500 of 501" when the list was cut. */
    public String getActionsCount() {
        return actionsOmitted == 0
                ? String.valueOf(actions.size())
                : "showing " + actions.size() + " of " + (actions.size() + actionsOmitted);
    }

    void addAction(String s) {
        if (actions.size() < MAX_LINES) {
            actions.add(capped(s));
        } else {
            actionsOmitted++;
        }
    }

    /** Warnings beyond {@link #MAX_LINES}, counted but not kept. */
    private int warningsOmitted;

    public int getWarningsOmitted() {
        return warningsOmitted;
    }

    /** Whether this record says anything about the source's health: a real, whole-source scan that ran. */
    public boolean isHealth() {
        return !dryRun && scope == null && !"SKIPPED".equals(outcome) && !"STALE".equals(outcome);
    }

    void addWarning(String s) {
        if (warnings.size() < MAX_LINES) {
            warnings.add(capped(s));
        } else {
            warningsOmitted++;
        }
    }

    /** Errors beyond {@link #MAX_LINES}, counted but not kept. */
    private int errorsOmitted;

    public int getErrorsOmitted() {
        return errorsOmitted;
    }

    void addError(String s) {
        if (errors.size() < MAX_LINES) {
            errors.add(capped(s)); // history is saved: no URL credentials
        } else {
            errorsOmitted++;
        }
    }

    public java.util.Date getFinishedDate() {
        return new java.util.Date(finished);
    }

    public long getDurationMillis() {
        return finished - started;
    }
}
