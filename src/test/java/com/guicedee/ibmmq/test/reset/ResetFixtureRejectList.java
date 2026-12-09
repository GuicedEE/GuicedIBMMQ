package com.guicedee.ibmmq.test.reset;

import com.guicedee.client.services.config.IPackageRejectListScanner;

import java.util.Set;

/**
 * Keeps the reset fixture's annotated classes out of classpath scans run by the other tests in this
 * module. The reset test enables them explicitly through its discovery index instead.
 */
public class ResetFixtureRejectList implements IPackageRejectListScanner<ResetFixtureRejectList> {
    @Override
    public Set<String> exclude() {
        return Set.of("com.guicedee.ibmmq.test.reset");
    }
}
