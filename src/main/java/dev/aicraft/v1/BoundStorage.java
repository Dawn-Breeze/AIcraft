package dev.aicraft.v1;

/** The identity is created only when a persistent transfer binds this block entity. */
public interface BoundStorage {
    String aicraft$getStorageId();
    String aicraft$bindStorage();
}
