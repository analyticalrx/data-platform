package com.analyticalrx.dataplatform.reportupload.exception;

import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.dao.PermissionDeniedDataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLNonTransientConnectionException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class ReportFailureClassifier {

    private ReportFailureClassifier() {
    }

    public enum Stage {

        REPORT_PARSING,
        TENANT_RESOLUTION,
        DATABASE_METADATA,
        DATABASE_MAPPING,
        REPORT_PERSISTENCE
    }

    public enum Code {

        DATABASE_CONNECTION_FAILED(
                "Unable to establish or maintain a database connection"),

        DATABASE_RESOURCE_FAILED(
                "Required database resources are unavailable"),

        DATABASE_DUPLICATE_KEY(
                "A database unique-key constraint was violated"),

        DATABASE_CONSTRAINT_VIOLATION(
                "A database integrity constraint was violated"),

        DATABASE_INVALID_DATA(
                "A value could not be accepted by the database"),

        DATABASE_SCHEMA_MISMATCH(
                "The database schema does not match the report definition"),

        DATABASE_ACCESS_DENIED(
                "Database operation was denied"),

        DATABASE_QUERY_TIMEOUT(
                "Database operation exceeded its permitted duration"),

        DATABASE_QUERY_CANCELLED(
                "Database operation was cancelled"),

        DATABASE_DEADLOCK(
                "Database operation encountered a deadlock"),

        DATABASE_SERIALIZATION_FAILURE(
                "Database transaction encountered a concurrency conflict"),

        DATABASE_LOCK_FAILED(
                "Unable to acquire the required database lock"),

        DATABASE_QUERY_FAILED(
                "Unable to execute the database query"),

        DATABASE_OPERATION_FAILED(
                "An unexpected database operation failure occurred"),

        TRANSACTION_FAILED(
                "Unable to complete the transaction operation"),

        REPORT_STREAM_FAILED(
                "Unable to read the report input stream"),

        TENANT_SCHEMA_RESOLUTION_FAILED(
                "Unable to resolve an active tenant schema"),

        COLUMN_MAPPING_FAILED(
                "Unable to map report headers to database columns"),

        MAPPED_ROW_WIDTH_MISMATCH(
                "Mapped record does not match the database column count"),

        ROW_COUNT_MISMATCH(
                "The database did not insert the expected number of rows"),

        UNEXPECTED_ERROR(
                "An unexpected report processing failure occurred");

        private final String message;

        Code(String message) {
            this.message = message;
        }

        public String message() {
            return message;
        }
    }

    public static final class ContextualFailure
            extends IllegalStateException {

        private final Code code;
        private final Stage stage;
        private final Long recordNumber;
        private final String context;

        public ContextualFailure(
                Code code,
                Stage stage,
                Long recordNumber,
                String context,
                Throwable cause) {

            super(Objects.requireNonNull(code).message(), cause);

            this.code = code;
            this.stage = Objects.requireNonNull(stage);
            this.recordNumber = recordNumber;
            this.context = context;
        }
    }

    public record Diagnosis(
            Code code,
            String message,
            Stage stage,
            Long recordNumber,
            String context,
            String exceptionType,
            String rootCause,
            String source,
            String sqlState) {
    }

    public static Code classify(Throwable failure) {

        return classify(causeChain(failure));
    }

    public static Diagnosis describe(
            Throwable failure,
            Stage fallbackStage) {

        List<Throwable> causes = causeChain(failure);

        ContextualFailure contextual =
                find(causes, ContextualFailure.class);

        SQLException sqlException =
                find(causes, SQLException.class);

        Throwable rootCause = causes.getLast();

        Code code = classify(causes);

        return new Diagnosis(
                code,
                code.message(),
                contextual != null
                        ? contextual.stage
                        : fallbackStage,
                contextual != null
                        ? contextual.recordNumber
                        : null,
                contextual != null
                        ? contextual.context
                        : null,
                failure.getClass().getSimpleName(),
                rootCause.getClass().getSimpleName(),
                applicationSource(causes),
                sqlException != null
                        ? sqlException.getSQLState()
                        : null);
    }

    private static Code classify(
            List<Throwable> causes) {

        ContextualFailure contextual =
                find(causes, ContextualFailure.class);

        if (contextual != null) {
            return contextual.code;
        }

        if (contains(causes, QueryTimeoutException.class)
                || contains(causes, SQLTimeoutException.class)) {

            return Code.DATABASE_QUERY_TIMEOUT;
        }

        SQLException sqlException =
                find(causes, SQLException.class);

        if (sqlException != null) {

            Code sqlCode =
                    classifySqlState(
                            sqlException.getSQLState());

            if (sqlCode != null) {
                return sqlCode;
            }
        }

        if (contains(causes, CannotGetJdbcConnectionException.class)
                || contains(causes, SQLTransientConnectionException.class)
                || contains(causes, SQLNonTransientConnectionException.class)) {

            return Code.DATABASE_CONNECTION_FAILED;
        }

        if (contains(causes, DuplicateKeyException.class)) {
            return Code.DATABASE_DUPLICATE_KEY;
        }

        if (contains(causes, DataIntegrityViolationException.class)) {
            return Code.DATABASE_CONSTRAINT_VIOLATION;
        }

        if (contains(causes, PermissionDeniedDataAccessException.class)) {
            return Code.DATABASE_ACCESS_DENIED;
        }

        if (contains(causes, CannotAcquireLockException.class)
                || contains(causes, PessimisticLockingFailureException.class)) {

            return Code.DATABASE_LOCK_FAILED;
        }

        if (contains(causes, DataAccessResourceFailureException.class)) {
            return Code.DATABASE_RESOURCE_FAILED;
        }

        if (contains(
                causes,
                InvalidDataAccessResourceUsageException.class)) {

            return Code.DATABASE_QUERY_FAILED;
        }

        if (contains(causes, DataAccessException.class)
                || sqlException != null) {

            return Code.DATABASE_OPERATION_FAILED;
        }

        if (contains(causes, TransactionException.class)) {
            return Code.TRANSACTION_FAILED;
        }

        if (contains(causes, IOException.class)) {
            return Code.REPORT_STREAM_FAILED;
        }

        return Code.UNEXPECTED_ERROR;
    }

    private static Code classifySqlState(String sqlState) {

        if (sqlState == null) {
            return null;
        }

        Code exactMatch = switch (sqlState) {

            case "23505" ->
                    Code.DATABASE_DUPLICATE_KEY;

            case "42P01", "42703", "3F000" ->
                    Code.DATABASE_SCHEMA_MISMATCH;

            case "42501" ->
                    Code.DATABASE_ACCESS_DENIED;

            case "40P01" ->
                    Code.DATABASE_DEADLOCK;

            case "40001" ->
                    Code.DATABASE_SERIALIZATION_FAILURE;

            case "55P03" ->
                    Code.DATABASE_LOCK_FAILED;

            case "57014" ->
                    Code.DATABASE_QUERY_CANCELLED;

            case "57P01", "57P02", "57P03" ->
                    Code.DATABASE_CONNECTION_FAILED;

            default -> null;
        };

        if (exactMatch != null) {
            return exactMatch;
        }

        if (sqlState.startsWith("08")) {
            return Code.DATABASE_CONNECTION_FAILED;
        }

        if (sqlState.startsWith("22")) {
            return Code.DATABASE_INVALID_DATA;
        }

        if (sqlState.startsWith("23")) {
            return Code.DATABASE_CONSTRAINT_VIOLATION;
        }

        if (sqlState.startsWith("42")) {
            return Code.DATABASE_QUERY_FAILED;
        }

        if (sqlState.startsWith("53")) {
            return Code.DATABASE_RESOURCE_FAILED;
        }

        return null;
    }

    private static List<Throwable> causeChain(
            Throwable failure) {

        Objects.requireNonNull(failure);

        List<Throwable> causes = new ArrayList<>();

        Set<Throwable> visited =
                Collections.newSetFromMap(
                        new IdentityHashMap<>());

        for (Throwable current = failure;
                current != null && visited.add(current);
                current = current.getCause()) {

            causes.add(current);
        }

        return causes;
    }

    private static <T extends Throwable> T find(
            List<Throwable> causes,
            Class<T> type) {

        return causes.stream()
                .filter(type::isInstance)
                .map(type::cast)
                .findFirst()
                .orElse(null);
    }

    private static boolean contains(
            List<Throwable> causes,
            Class<? extends Throwable> type) {

        return find(causes, type) != null;
    }

    private static String applicationSource(
            List<Throwable> causes) {

        return causes.stream()
                .flatMap(cause ->
                        Arrays.stream(cause.getStackTrace()))
                .filter(frame ->
                        frame.getClassName().startsWith(
                                "com.analyticalrx.dataplatform."))
                .findFirst()
                .map(StackTraceElement::toString)
                .orElse("Unavailable");
    }
}