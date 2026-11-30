package dev.vexelray.knowledge.api.query;

/**
 * Where the engine sends an {@link AuditRecord} for every query it runs (slice 2 plan §4), set in its configuration.
 * Called on the querying thread, after the query; it must be quick and must not throw.
 */
@FunctionalInterface
public interface AuditSink {

    void record(AuditRecord record);
}
