package io.jenkins.plugins.rjd.scm;

import java.io.IOException;

/** Resolves branches of one repository; implementations cache one snapshot per branch for the scan. */
public interface BranchReader {
    /** @throws ScmReadException kind BRANCH_NOT_FOUND when the branch does not exist. */
    Snapshot branch(String name) throws IOException, InterruptedException;
}
