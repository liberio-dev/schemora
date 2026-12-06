package dev.liberio.schemora.internal.db;

/** A held migration lock. Releasing never throws: if the connection is gone, the database already freed it. */
public interface DatabaseLock {

    void release();
}
