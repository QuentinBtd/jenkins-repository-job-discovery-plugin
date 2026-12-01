package io.jenkins.plugins.rjd.scan;

import hudson.XmlFile;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;

/** Last N scan records in {@code JENKINS_HOME/repository-job-discovery/history.xml}. */
public final class ScanHistory {
    private static final Logger LOGGER = Logger.getLogger(ScanHistory.class.getName());
    static final int MAX = 100;
    private static LinkedList<ScanRecord> records;

    private ScanHistory() {}

    private static XmlFile file() {
        return new XmlFile(new File(Jenkins.get().getRootDir(), "repository-job-discovery/history.xml"));
    }

    @SuppressWarnings("unchecked")
    private static synchronized LinkedList<ScanRecord> records() {
        if (records == null) {
            records = new LinkedList<>();
            XmlFile f = file();
            if (f.exists()) {
                try {
                    Object o = f.read();
                    if (o instanceof List<?> l) {
                        l.forEach(x -> {
                            if (x instanceof ScanRecord r) {
                                records.add(r);
                            }
                        });
                    }
                } catch (IOException | RuntimeException e) {
                    LOGGER.log(Level.WARNING, "ignoring unreadable scan history", e);
                }
            }
        }
        return records;
    }

    public static synchronized void add(ScanRecord r) {
        LinkedList<ScanRecord> l = records();
        l.addFirst(r);
        trim(l);
        try {
            File dir = file().getFile().getParentFile();
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("cannot create " + dir);
            }
            file().write(new ArrayList<>(l));
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "could not persist scan history", e);
        }
    }

    /**
     * Keeps the newest {@link #MAX} records; older ones only while they are the latest full or latest successful
     * full scan of a configured source: other sources' activity must not erase its health.
     */
    private static void trim(LinkedList<ScanRecord> l) {
        if (l.size() <= MAX) {
            return;
        }
        java.util.Set<String> configured = new java.util.HashSet<>();
        io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get()
                .getSources()
                .forEach(s -> configured.add(s.getName()));
        java.util.Set<String> full = new java.util.HashSet<>();
        java.util.Set<String> ok = new java.util.HashSet<>();
        java.util.Set<String> latest = new java.util.HashSet<>();
        int index = 0;
        for (var it = l.iterator(); it.hasNext(); index++) { // newest first
            ScanRecord x = it.next();
            boolean health = x.isHealth() && configured.contains(x.source);
            boolean keep = health && full.add(x.source);
            keep |= health && "SUCCESS".equals(x.outcome) && ok.add(x.source);
            // also its newest activity (a dry run, a skip): never replaced by an older record on its card
            keep |= configured.contains(x.source) && latest.add(x.source);
            if (index >= MAX && !keep) {
                it.remove();
            }
        }
    }

    /** A source's latest activity, latest full scan and latest successful full scan. */
    public static final class Latest {
        public static final Latest NONE = new Latest();
        private ScanRecord last;
        private ScanRecord full;
        private ScanRecord ok;

        public ScanRecord getLast() {
            return last;
        }

        /** Last real scan of the whole source: what source health is judged on (a one-repository scan is not). */
        public ScanRecord getFull() {
            return full;
        }

        public ScanRecord getOk() {
            return ok;
        }
    }

    /** All sources' {@link Latest} in one newest-first pass. */
    public static synchronized java.util.Map<String, Latest> latest() {
        java.util.Map<String, Latest> out = new java.util.HashMap<>();
        for (ScanRecord r : records()) {
            Latest l = out.computeIfAbsent(r.source, k -> new Latest());
            if (l.last == null) {
                l.last = r;
            }
            if (r.isHealth()) {
                if (l.full == null) {
                    l.full = r;
                }
                if (l.ok == null && "SUCCESS".equals(r.outcome)) {
                    l.ok = r;
                }
            }
        }
        return out;
    }
}
