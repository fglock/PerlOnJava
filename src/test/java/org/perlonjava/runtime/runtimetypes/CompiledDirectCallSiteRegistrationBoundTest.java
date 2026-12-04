package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class CompiledDirectCallSiteRegistrationBoundTest {
    @Test
    void registrationScansGrowLinearlyWhenCallSitesStayLive() {
        int registrations = 8_192;
        CountedRegistrationList sites = new CountedRegistrationList();
        List<Object> liveCallSites = new ArrayList<>(registrations);

        for (int i = 0; i < registrations; i++) {
            Object callSite = new Object();
            liveCallSites.add(callSite);
            GlobalRuntimeState.registerCompiledDirectCallSite(sites, callSite);
        }

        assertEquals(registrations, sites.size());
        assertTrue(sites.visited <= registrations * 4,
                () -> "registration visited " + sites.visited
                        + " entries for " + registrations + " live call sites");
        assertEquals(registrations, liveCallSites.size());
    }

    private static final class CountedRegistrationList
            extends ArrayList<WeakReference<Object>> {
        private int visited;

        @Override
        public WeakReference<Object> get(int index) {
            visited++;
            return super.get(index);
        }

        @Override
        public Iterator<WeakReference<Object>> iterator() {
            Iterator<WeakReference<Object>> delegate = super.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return delegate.hasNext();
                }

                @Override
                public WeakReference<Object> next() {
                    visited++;
                    return delegate.next();
                }
            };
        }

        @Override
        public boolean removeIf(Predicate<? super WeakReference<Object>> filter) {
            visited += size();
            return super.removeIf(filter);
        }
    }
}
