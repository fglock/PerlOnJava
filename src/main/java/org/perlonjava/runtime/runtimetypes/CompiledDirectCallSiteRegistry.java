package org.perlonjava.runtime.runtimetypes;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Ordered weak call-site registrations, also indexed by bytecode site number. */
final class CompiledDirectCallSiteRegistry {
    private final Object identity = new Object();
    private final Map<String, KeySites> byKey = new HashMap<>();
    private final ReferenceQueue<CompiledDirectCallSite> collected = new ReferenceQueue<>();

    void register(String key, String alias, CompiledDirectCallSite site) {
        drainCollected();
        site.registrationOwner = identity;
        append(key, site);
        if (!key.equals(alias)) append(alias, site);
    }

    private void append(String key, CompiledDirectCallSite site) {
        KeySites keySites = byKey.computeIfAbsent(key, KeySites::new);
        if (keySites.last != null && keySites.last.refersTo(site)) return;
        IndexSites indexSites = keySites.byIndex.computeIfAbsent(site.index(), IndexSites::new);
        Registration link = new Registration(site, collected, keySites, indexSites);

        if (keySites.last == null) {
            keySites.first = link;
        } else {
            link.previous = keySites.last;
            keySites.last.next = link;
        }
        keySites.last = link;

        if (indexSites.last == null) {
            indexSites.first = link;
        } else {
            link.previousIndex = indexSites.last;
            indexSites.last.nextIndex = link;
        }
        indexSites.last = link;

        link.nextRegistration = site.registrations;
        site.registrations = link;
    }

    /** Unlinks only the given site's recorded keys, plus already-queued weak references. */
    int unregister(CompiledDirectCallSite site) {
        int work = drainCollected();
        if (site == null || site.registrationOwner != identity) return work;
        Registration link = site.registrations;
        site.registrations = null;
        site.registrationOwner = null;
        while (link != null) {
            Registration next = link.nextRegistration;
            unlink(link);
            link.nextRegistration = null;
            link = next;
            work++;
        }
        return work;
    }

    CompiledDirectCallSite latest(String key, int index) {
        drainCollected();
        KeySites keySites = byKey.get(key);
        if (keySites == null) return null;
        IndexSites indexSites = keySites.byIndex.get(index);
        if (indexSites == null) return null;
        while (indexSites.last != null) {
            Registration link = indexSites.last;
            CompiledDirectCallSite site = link.get();
            if (site != null) return site;
            unlink(link);
        }
        return null;
    }

    List<CompiledDirectCallSite> matching(String key, int index) {
        drainCollected();
        KeySites keySites = byKey.get(key);
        if (keySites == null) return List.of();
        IndexSites indexSites = keySites.byIndex.get(index);
        if (indexSites == null) return List.of();
        return liveSites(indexSites.first, true);
    }

    List<CompiledDirectCallSite> visibleObservers(String key) {
        drainCollected();
        KeySites sites = byKey.get(key);
        return sites == null ? List.of() : liveSites(sites.first, false);
    }

    private List<CompiledDirectCallSite> liveSites(Registration first, boolean byIndex) {
        var live = new ArrayList<CompiledDirectCallSite>();
        Registration link = first;
        while (link != null) {
            Registration next = byIndex ? link.nextIndex : link.next;
            CompiledDirectCallSite site = link.get();
            if (site == null) unlink(link);
            else live.add(site);
            link = next;
        }
        return live;
    }

    private int drainCollected() {
        int work = 0;
        Registration link;
        while ((link = (Registration) collected.poll()) != null) {
            unlink(link);
            work++;
        }
        return work;
    }

    private void unlink(Registration link) {
        KeySites keySites = link.keySites;
        if (keySites == null) return;
        if (link.previous == null) keySites.first = link.next;
        else link.previous.next = link.next;
        if (link.next == null) keySites.last = link.previous;
        else link.next.previous = link.previous;

        IndexSites indexSites = link.indexSites;
        if (link.previousIndex == null) indexSites.first = link.nextIndex;
        else link.previousIndex.nextIndex = link.nextIndex;
        if (link.nextIndex == null) indexSites.last = link.previousIndex;
        else link.nextIndex.previousIndex = link.previousIndex;
        if (indexSites.first == null) keySites.byIndex.remove(indexSites.index);
        if (keySites.first == null) byKey.remove(keySites.key);
        link.detach();
    }

    void clear() {
        for (KeySites sites : byKey.values()) {
            Registration link = sites.first;
            while (link != null) {
                Registration next = link.next;
                link.detach();
                link = next;
            }
        }
        byKey.clear();
        drainCollected();
    }

    private static final class KeySites {
        final String key;
        final Map<Integer, IndexSites> byIndex = new HashMap<>();
        Registration first;
        Registration last;

        KeySites(String key) {
            this.key = key;
        }
    }

    private static final class IndexSites {
        final int index;
        Registration first;
        Registration last;

        IndexSites(int index) {
            this.index = index;
        }
    }

    static final class Registration extends WeakReference<CompiledDirectCallSite> {
        private KeySites keySites;
        private IndexSites indexSites;
        private Registration previous;
        private Registration next;
        private Registration previousIndex;
        private Registration nextIndex;
        private Registration nextRegistration;

        private Registration(CompiledDirectCallSite site, ReferenceQueue<CompiledDirectCallSite> queue,
                KeySites keySites, IndexSites indexSites) {
            super(site, queue);
            this.keySites = keySites;
            this.indexSites = indexSites;
        }

        private void detach() {
            clear();
            keySites = null;
            indexSites = null;
            previous = next = previousIndex = nextIndex = null;
        }
    }
}
