package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class CompiledDirectCallSiteIndexedRegistryTest {
    private static final int SITE_INDEX = 7;

    @Test
    void releasingCallSitesDoesNotVisitTheirSiblings() {
        int count = 8_192;
        String key = "main::release_bound_target";
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            var state = runtime.globalState();
            var liveSites = new ArrayList<CompiledDirectCallSite>(count);
            for (int i = 0; i < count; i++) {
                liveSites.add(createSite(key, SITE_INDEX));
            }

            assertEquals(count, state.findCompiledDirectCallSites(key, SITE_INDEX).size());
            assertSame(liveSites.getLast(), state.findCompiledDirectCallSite(key, SITE_INDEX));
            int work = 0;
            for (CompiledDirectCallSite site : liveSites) {
                work += state.unregisterCompiledDirectCallSite(site);
            }

            assertNull(state.findCompiledDirectCallSite(key, SITE_INDEX));
            assertEquals(List.of(), state.findCompiledDirectCallSites(key, SITE_INDEX));
            assertEquals(count, work, "one unlink per registered site");
        }
    }

    @Test
    void aliasLookupsAndNotificationsRespectLiveRegistrationOrder() {
        String alias = "DirectCallAlias::target";
        String canonical = "DirectCallTarget::target";
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            GlobalVariable.setStashAlias("DirectCallAlias::", "DirectCallTarget::");
            var state = runtime.globalState();
            var first = createSite(alias, SITE_INDEX);
            var second = createSite(alias, SITE_INDEX + 1);
            var latest = createSite(alias, SITE_INDEX);
            for (String key : List.of(alias, canonical)) {
                assertSame(latest, state.findCompiledDirectCallSite(key, SITE_INDEX));
                assertEquals(List.of(first, second, latest), state.liveCompiledDirectCallSites(key));
                assertEquals(List.of(first, latest), state.findCompiledDirectCallSites(key, SITE_INDEX));
                assertEquals(List.of(second), state.findCompiledDirectCallSites(key, SITE_INDEX + 1));
            }

            assertEquals(0, new GlobalRuntimeState().unregisterCompiledDirectCallSite(latest));
            assertSame(latest, state.findCompiledDirectCallSite(canonical, SITE_INDEX));
            latest.release();
            var previous = new RuntimeScalar(new RuntimeCode(
                    (args, context) -> new RuntimeScalar(17).getList(), null));
            for (String key : List.of(alias, canonical)) {
                state.notifyCompiledDirectCallSites(key, previous, null);
                assertSame(first, state.findCompiledDirectCallSite(key, SITE_INDEX));
                assertEquals(List.of(first, second), state.liveCompiledDirectCallSites(key));
                assertEquals(List.of(first), state.findCompiledDirectCallSites(key, SITE_INDEX));
                assertEquals(List.of(second), state.findCompiledDirectCallSites(key, SITE_INDEX + 1));
            }
            assertTrue(first.ownsRetiredTarget());
            assertTrue(second.ownsRetiredTarget());
            assertFalse(latest.ownsRetiredTarget());

            latest.release();
            first.release();
            second.release();
            assertFalse(first.ownsRetiredTarget());
            assertFalse(second.ownsRetiredTarget());
            for (String key : List.of(alias, canonical)) {
                assertEquals(List.of(), state.findCompiledDirectCallSites(key, SITE_INDEX));
                assertEquals(List.of(), state.findCompiledDirectCallSites(key, SITE_INDEX + 1));
            }
        }
    }

    @Test
    void weakQueueAndUnqueuedClearedLookupsUnlinkWithoutResurrectingSites() {
        String key = "main::weak_call_target";
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            var state = runtime.globalState();
            var first = createSite(key, SITE_INDEX);
            var queued = createSite(key, SITE_INDEX);
            var newest = createSite(key, SITE_INDEX);

            // Simulate the weak-reference states without depending on GC timing.
            queued.registrations.clear();
            assertTrue(queued.registrations.enqueue());
            newest.registrations.clear();
            assertSame(first, state.findCompiledDirectCallSite(key, SITE_INDEX));
            assertEquals(List.of(first), state.findCompiledDirectCallSites(key, SITE_INDEX));

            var previous = new RuntimeScalar(new RuntimeCode(
                    (args, context) -> new RuntimeScalar(17).getList(), null));
            state.notifyCompiledDirectCallSites(key, previous, null);
            assertTrue(first.ownsRetiredTarget());
            assertFalse(queued.ownsRetiredTarget());
            assertFalse(newest.ownsRetiredTarget());
            first.release();
            assertNull(state.findCompiledDirectCallSite(key, SITE_INDEX));
        }
    }

    private static CompiledDirectCallSite createSite(String key, int index) {
        RuntimeScalar descriptor = new RuntimeScalar();
        descriptor.configureCompiledDirectCallSite(key, index, null, false, false);
        return new CompiledDirectCallSite(key, descriptor, null, null, false, false);
    }
}
