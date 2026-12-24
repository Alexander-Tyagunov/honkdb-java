package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.LobsterException.refuse;

import io.github.alexandertyagunov.lobsterdb.Types.Appointment;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;

/**
 * The fields that {@link Client#edit} read. Each method takes the name of a field. It throws a
 * {@link LobsterException.Request} for a name that is not in the list of the edit, for a field of another type, and
 * for null. So a missing value never counts as 0. {@link #isNull} tells about null.
 */
public final class RecordView {
    private final Map<String, Value> fields;

    /** A value with the first word of its type. */
    record Value(String kind, Object value) {
        @Override
        public String toString() {
            return "Value";
        }
    }

    RecordView(Map<String, Value> fields) {
        this.fields = fields;
    }

    /** Tells if the field has no value. */
    public boolean isNull(String field) {
        return find(field).value == null;
    }

    /** Returns an int. */
    public long getLong(String field) {
        return get(field, Long.class, Set.of("int"));
    }

    /** Returns the id of the record that a link names. */
    public long getLink(String field) {
        return get(field, Long.class, Set.of("link"));
    }

    /** Returns a float. */
    public double getDouble(String field) {
        return get(field, Double.class, Set.of("float"));
    }

    /** Returns a decimal, or an amount of money without its currency. */
    public BigDecimal getDecimal(String field) {
        return get(field, BigDecimal.class, Set.of("decimal", "money"));
    }

    /** Returns a bool. */
    public boolean getBoolean(String field) {
        return get(field, Boolean.class, Set.of("bool"));
    }

    /** Returns a string or a choice. */
    public String getString(String field) {
        return get(field, String.class, Set.of("string", "choice"));
    }

    /** Returns a date. */
    public LocalDate getDate(String field) {
        return get(field, LocalDate.class, Set.of("date"));
    }

    /** Returns a timestamp. */
    public Instant getInstant(String field) {
        return get(field, Instant.class, Set.of("timestamp"));
    }

    /** Returns an appointment. */
    public Appointment getAppointment(String field) {
        return get(field, Appointment.class, Set.of("appointment"));
    }

    private Value find(String field) {
        Value found = fields.get(field);
        if (found == null) {
            throw refuse("the field is not in the list of this edit");
        }
        return found;
    }

    private <T> T get(String field, Class<T> type, Set<String> kinds) {
        Value found = find(field);
        if (!kinds.contains(found.kind)) {
            throw refuse("the field has another type");
        }
        if (found.value == null) {
            throw refuse("the field is null: ask isNull first");
        }
        return type.cast(found.value);
    }

    @Override
    public String toString() {
        return "RecordView(" + fields.size() + " fields)";
    }
}
