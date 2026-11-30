package kz.kaznaru.fim.database;

import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.FileStatusCounts;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Stores the latest observed state for each file under each monitored root. */
public final class FileRepository {

    private final DatabaseManager databaseManager;

    public FileRepository(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public Optional<MonitoredFileRecord> findByPath(String monitorRoot, String filePath)
            throws SQLException {
        return databaseManager.withConnection(
                connection -> findByPath(connection, monitorRoot, filePath));
    }

    public Optional<MonitoredFileRecord> findById(long id, String monitorRoot)
            throws SQLException {
        return databaseManager.withConnection(
                connection -> findById(connection, id, monitorRoot));
    }

    public List<MonitoredFileRecord> findByRoot(String monitorRoot) throws SQLException {
        return databaseManager.withConnection(connection -> findByRoot(connection, monitorRoot));
    }

    public List<MonitoredFileRecord> findByRoot(
            String monitorRoot,
            int limit,
            int offset,
            Optional<FileStatus> statusFilter) throws SQLException {
        return databaseManager.withConnection(
                connection -> findByRoot(connection, monitorRoot, limit, offset, statusFilter));
    }

    public FileStatusCounts getStatusCountsByRoot(String monitorRoot) throws SQLException {
        Objects.requireNonNull(monitorRoot, "monitorRoot");
        return databaseManager.withConnection(
                connection -> getStatusCountsByRoot(connection, monitorRoot));
    }

    public FileStatusCounts getStatusCountsByRoot(
            Connection connection, String monitorRoot) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(monitorRoot, "monitorRoot");
        String sql = """
                SELECT status, COUNT(*) AS status_count
                FROM monitored_files
                WHERE monitor_root = ?
                GROUP BY status
                """;
        Map<FileStatus, Long> counts = new EnumMap<>(FileStatus.class);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, monitorRoot);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    counts.put(
                            FileStatus.valueOf(resultSet.getString("status")),
                            resultSet.getLong("status_count"));
                }
            }
        }
        return new FileStatusCounts(counts);
    }

    public long save(MonitoredFileRecord file) throws SQLException {
        return databaseManager.inTransaction(connection -> save(connection, file));
    }

    public boolean deleteByPath(String monitorRoot, String filePath) throws SQLException {
        return databaseManager.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM monitored_files WHERE monitor_root = ? AND file_path = ?")) {
                statement.setString(1, monitorRoot);
                statement.setString(2, filePath);
                return statement.executeUpdate() > 0;
            }
        });
    }

    public Optional<MonitoredFileRecord> findByPath(
            Connection connection, String monitorRoot, String filePath) throws SQLException {
        String sql = """
                SELECT id, monitor_root, file_path, sha256_hash, status, details, last_seen_utc
                FROM monitored_files
                WHERE monitor_root = ? AND file_path = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, monitorRoot);
            statement.setString(2, filePath);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next()
                        ? Optional.of(mapRecord(resultSet))
                        : Optional.empty();
            }
        }
    }

    public Optional<MonitoredFileRecord> findById(
            Connection connection, long id, String monitorRoot) throws SQLException {
        String sql = """
                SELECT id, monitor_root, file_path, sha256_hash, status, details, last_seen_utc
                FROM monitored_files
                WHERE id = ? AND monitor_root = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            statement.setString(2, monitorRoot);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next()
                        ? Optional.of(mapRecord(resultSet))
                        : Optional.empty();
            }
        }
    }

    public List<MonitoredFileRecord> findByRoot(Connection connection, String monitorRoot)
            throws SQLException {
        String sql = """
                SELECT id, monitor_root, file_path, sha256_hash, status, details, last_seen_utc
                FROM monitored_files
                WHERE monitor_root = ?
                ORDER BY file_path
                """;
        List<MonitoredFileRecord> records = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, monitorRoot);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    records.add(mapRecord(resultSet));
                }
            }
        }
        return records;
    }

    public List<MonitoredFileRecord> findByRoot(
            Connection connection,
            String monitorRoot,
            int limit,
            int offset,
            Optional<FileStatus> statusFilter) throws SQLException {
        Objects.requireNonNull(monitorRoot, "monitorRoot");
        Objects.requireNonNull(statusFilter, "statusFilter");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset must not be negative");
        }

        String statusClause = statusFilter.isPresent() ? " AND status = ?" : "";
        String sql = """
                SELECT id, monitor_root, file_path, sha256_hash, status, details, last_seen_utc
                FROM monitored_files
                WHERE monitor_root = ?
                """ + statusClause + """
                ORDER BY file_path
                LIMIT ? OFFSET ?
                """;
        List<MonitoredFileRecord> records = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int parameterIndex = 1;
            statement.setString(parameterIndex++, monitorRoot);
            if (statusFilter.isPresent()) {
                statement.setString(parameterIndex++, statusFilter.orElseThrow().name());
            }
            statement.setInt(parameterIndex++, limit);
            statement.setInt(parameterIndex, offset);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    records.add(mapRecord(resultSet));
                }
            }
        }
        return List.copyOf(records);
    }

    public long save(Connection connection, MonitoredFileRecord file) throws SQLException {
        String sql = """
                INSERT INTO monitored_files
                    (monitor_root, file_path, sha256_hash, status, details, last_seen_utc)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (monitor_root, file_path) DO UPDATE SET
                    sha256_hash = COALESCE(excluded.sha256_hash, monitored_files.sha256_hash),
                    status = excluded.status,
                    details = excluded.details,
                    last_seen_utc = excluded.last_seen_utc
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, file.monitorRoot());
            statement.setString(2, file.filePath());
            statement.setString(3, file.sha256Hash());
            statement.setString(4, file.status().name());
            statement.setString(5, file.details());
            statement.setString(6, file.lastSeenUtc());
            statement.executeUpdate();
        }
        return findByPath(connection, file.monitorRoot(), file.filePath())
                .orElseThrow(() -> new SQLException("Saved monitored file could not be reloaded"))
                .id();
    }

    private MonitoredFileRecord mapRecord(ResultSet resultSet) throws SQLException {
        return new MonitoredFileRecord(
                resultSet.getLong("id"),
                resultSet.getString("monitor_root"),
                resultSet.getString("file_path"),
                resultSet.getString("sha256_hash"),
                FileStatus.valueOf(resultSet.getString("status")),
                resultSet.getString("details"),
                resultSet.getString("last_seen_utc"));
    }
}
