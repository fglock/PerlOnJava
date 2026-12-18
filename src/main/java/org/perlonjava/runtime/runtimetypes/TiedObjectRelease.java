package org.perlonjava.runtime.runtimetypes;

/** A tied handler owner whose release can be deferred to a Perl lifetime boundary. */
interface TiedObjectRelease {
    void releaseTiedObject();
}
