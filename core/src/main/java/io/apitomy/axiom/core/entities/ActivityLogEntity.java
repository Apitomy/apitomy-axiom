package io.apitomy.axiom.core.entities;

import io.quarkus.hibernate.orm.panache.PanacheEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A global activity log entry.
 */
@Entity
@Table(name = "activity_log")
public class ActivityLogEntity extends PanacheEntity {

    /** Maximum length of the {@code summary} column. */
    public static final int SUMMARY_MAX_LENGTH = 1024;

    @Column(name = "subject_id")
    public Long subjectId;

    @Column(name = "task_id")
    public Long taskId;

    @Column(name = "event_id")
    public UUID eventId;

    @Column(name = "trace_id")
    public UUID traceId;

    @Column(name = "entry_type", nullable = false)
    public String entryType;

    @Column(nullable = false, length = SUMMARY_MAX_LENGTH)
    public String summary;

    @Column(columnDefinition = "TEXT")
    public String details;

    @Column(name = "created_on", nullable = false)
    public Instant createdOn;

    /**
     * Shortens a summary so it fits the {@code summary} column, ending it with an ellipsis when cut. An
     * over-long summary would otherwise fail the insert and roll back the caller's whole transaction.
     *
     * @param summary the summary, may be {@code null}
     * @return the summary, at most {@link #SUMMARY_MAX_LENGTH} characters long
     */
    public static String truncateSummary(String summary) {
        if (summary == null || summary.length() <= SUMMARY_MAX_LENGTH) {
            return summary;
        }
        return summary.substring(0, SUMMARY_MAX_LENGTH - 3) + "...";
    }
}
