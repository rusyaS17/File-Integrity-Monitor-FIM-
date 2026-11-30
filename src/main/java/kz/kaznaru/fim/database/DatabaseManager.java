package kz.kaznaru.fim.database;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Creates SQLite connections and owns schema initialization and transactions. */
public final class DatabaseManager {

    private static final int CURRENT_SCHEMA_VERSION = 1;

    private static final String[] SCHEMA_STATEMENTS = {
            """
            CREATE TABLE IF NOT EXISTS monitored_files (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                monitor_root TEXT NOT NULL,
                file_path TEXT NOT NULL,
                sha256_hash TEXT,
                status TEXT NOT NULL CHECK (status IN
                    ('SAFE', 'MODIFIED', 'NEW', 'DELETED', 'ERROR')),
                details TEXT,
                last_seen_utc TEXT NOT NULL,
                UNIQUE (monitor_root, file_path)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS file_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                monitored_file_id INTEGER,
                monitor_root TEXT NOT NULL,
                file_path TEXT NOT NULL,
                event_type TEXT NOT NULL CHECK (event_type IN
                    ('SAFE', 'MODIFIED', 'NEW', 'DELETED', 'ERROR',
                     'BACKUP_CREATED', 'BACKUP_VERIFIED', 'BACKUP_FAILED',
                     'FILE_RESTORED', 'RESTORE_FAILED')),
                old_hash TEXT,
                new_hash TEXT,
                details TEXT,
                occurred_at_utc TEXT NOT NULL,
                FOREIGN KEY (monitored_file_id)
                    REFERENCES monitored_files(id) ON DELETE CASCADE
            )
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_monitored_files_root_status
                ON monitored_files (monitor_root, status)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_file_events_root_time
                ON file_events (monitor_root, occurred_at_utc DESC)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_file_events_path_time
                ON file_events (monitor_root, file_path, occurred_at_utc DESC)
            """
    };

    private final Path databaseFile;

    public DatabaseManager(Path databaseFile) {
        if (databaseFile == null) {
            throw new IllegalArgumentException("Database path must not be null");
        }
        this.databaseFile = databaseFile.toAbsolutePath().normalize();
    }

    public Path databaseFile() {
        return databaseFile;
    }

    public void initializeSchema() throws SQLException, IOException {
        Path parent = databaseFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        inTransaction(connection -> {
            int schemaVersion = readUserVersion(connection);
            if (schemaVersion > CURRENT_SCHEMA_VERSION) {
                throw new SQLException("Database schema version " + schemaVersion
                        + " is newer than this application supports ("
                        + CURRENT_SCHEMA_VERSION + ")");
            }

            execute(connection, SCHEMA_STATEMENTS[0]);
            if (!tableExists(connection, "file_events")) {
                execute(connection, SCHEMA_STATEMENTS[1]);
            } else if (schemaVersion < CURRENT_SCHEMA_VERSION
                    && !hasCurrentEventSchema(connection)) {
                migrateFileEvents(connection);
            } else if (schemaVersion == CURRENT_SCHEMA_VERSION
                    && !hasCurrentEventSchema(connection)) {
                throw new SQLException("Database schema version marker does not match "
                        + "the file_events table definition");
            }

            for (String schemaStatement : SCHEMA_STATEMENTS) {
                execute(connection, schemaStatement);
            }
            setUserVersion(connection, CURRENT_SCHEMA_VERSION);
            return null;
        });
    }

    private static void migrateFileEvents(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE file_events_migration (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    monitored_file_id INTEGER,
                    monitor_root TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    event_type TEXT NOT NULL CHECK (event_type IN
                        ('SAFE', 'MODIFIED', 'NEW', 'DELETED', 'ERROR',
                         'BACKUP_CREATED', 'BACKUP_VERIFIED', 'BACKUP_FAILED',
                         'FILE_RESTORED', 'RESTORE_FAILED')),
                    old_hash TEXT,
                    new_hash TEXT,
                    details TEXT,
                    occurred_at_utc TEXT NOT NULL,
                    FOREIGN KEY (monitored_file_id)
                        REFERENCES monitored_files(id) ON DELETE CASCADE
                )
                """);
        execute(connection, """
                INSERT INTO file_events_migration
                    (id, monitored_file_id, monitor_root, file_path, event_type,
                     old_hash, new_hash, details, occurred_at_utc)
                SELECT id, monitored_file_id, monitor_root, file_path, event_type,
                       old_hash, new_hash, details, occurred_at_utc
                FROM file_events
                """);
        execute(connection, "DROP TABLE file_events");
        execute(connection, "ALTER TABLE file_events_migration RENAME TO file_events");
    }

    private static boolean hasCurrentEventSchema(Connection connection) throws SQLException {
        String tableSql;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'file_events'");
             ResultSet resultSet = statement.executeQuery()) {
            if (!resultSet.next()) {
                return false;
            }
            tableSql = resultSet.getString("sql");
        }
        if (tableSql == null || !tableSql.contains("BACKUP_CREATED")
                || !tableSql.contains("RESTORE_FAILED")) {
            return false;
        }

        try (PreparedStatement statement = connection.prepareStatement(
                "PRAGMA table_info(file_events)");
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                if ("monitored_file_id".equals(resultSet.getString("name"))) {
                    return resultSet.getInt("notnull") == 0;
                }
            }
        }
        return false;
    }

    private static boolean tableExists(Connection connection, String tableName)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            statement.setString(1, tableName);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static int readUserVersion(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("PRAGMA user_version");
             ResultSet resultSet = statement.executeQuery()) {
            return resultSet.next() ? resultSet.getInt(1) : 0;
        }
    }

    private static void setUserVersion(Connection connection, int version) throws SQLException {
        execute(connection, "PRAGMA user_version = " + version);
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.execute();
        }
    }

    public Connection openConnection() throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
        try {
            try (PreparedStatement statement = connection.prepareStatement("PRAGMA foreign_keys = ON")) {
                statement.execute();
            }
            try (PreparedStatement statement = connection.prepareStatement("PRAGMA busy_timeout = 5000")) {
                statement.execute();
            }
            return connection;
        } catch (SQLException exception) {
            try {
                connection.close();
            } catch (SQLException closeException) {
                exception.addSuppressed(closeException);
            }
            throw exception;
        }
    }

    public <T> T withConnection(ConnectionWork<T> work) throws SQLException {
        try (Connection connection = openConnection()) {
            return work.execute(connection);
        }
    }

    public <T> T inTransaction(ConnectionWork<T> work) throws SQLException {
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = work.execute(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException | Error exception) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackException) {
                    exception.addSuppressed(rollbackException);
                }
                throw exception;
            }
        }
    }

    @FunctionalInterface
    public interface ConnectionWork<T> {
        T execute(Connection connection) throws SQLException;
    }
}
