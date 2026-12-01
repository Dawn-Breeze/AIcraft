package dev.aicraft.baritone.api.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public interface Helper {
    Logger LOG = LoggerFactory.getLogger("aicraft.baritone");
    Helper HELPER = new Helper() {};
    default void logDebug(String message) { LOG.debug(message); }
    default void logNotification(String message, boolean error) { LOG.debug(message); }
    default void logDirect(String message) { LOG.debug(message); }
}
