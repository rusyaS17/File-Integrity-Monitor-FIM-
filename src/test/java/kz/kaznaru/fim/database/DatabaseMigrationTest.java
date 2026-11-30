package kz.kaznaru.fim.database;

import kz.kaznaru.fim.model.EventType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseMigrationTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void migratesLegacyEventsWithoutLosingHistoryAndAllowsOperationalEvents()
            throws Exception {
        DatabaseManager databaseManager = new DatabaseManager(
                temporaryDirectory.resolve("legacy.sqlite"));
        createLegacyDatabase(databaseManager);

        databaseManager.initializeSchema();

        int migratedVersion = databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("PRAGMA user_version")) {
                return resultSet.next() ? resultSet.getInt(1) : -1;
            }
        });
        assertEquals(1, migratedVersion);
        assertEquals("ok", databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("PRAGMA integrity_check")) {
                return resultSet.next() ? resultSet.getString(1) : "missing";
            }
        }));
        assertEquals(List.of("NEW"), databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(
                         "SELECT event_type FROM file_events ORDER BY id")) {
                return resultSet.next() ? List.of(resultSet.getString(1)) : List.of();
            }
        }));

        EventRepository eventRepository = new EventRepository(databaseManager);
        eventRepository.saveOperationalEvent(
                "C:\\monitor", "C:\\monitor\\backup-1",
                EventType.BACKUP_CREATED, null, "a".repeat(64), "backup created");
        FileEventRecord operationalEvent = eventRepository.findByPath(
                        "C:\\monitor", "C:\\monitor\\backup-1")
                .get(0);
        assertEquals(EventType.BACKUP_CREATED, operationalEvent.eventType());
        assertNull(operationalEvent.monitoredFileId());
        assertEquals(2, eventRepository.findAll().size());
        assertEquals(1, eventRepository.findRecentIntegrityByRoot("C:\\monitor", 20).size());
        assertEquals(1, eventRepository.findActivityByRoot(
                "C:\\monitor", Instant.parse("2025-01-01T00:00:00Z"),
                Instant.parse("2027-01-01T00:00:00Z"), java.time.Duration.ofHours(1))
                .stream().mapToLong(bucket -> bucket.totalEvents()).sum());

        boolean nullableFileLink = databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(
                         "PRAGMA table_info(file_events)")) {
                while (resultSet.next()) {
                    if ("monitored_file_id".equals(resultSet.getString("name"))) {
                        return resultSet.getInt("notnull") == 0;
                    }
                }
                return false;
            }
        });
        assertTrue(nullableFileLink);
        boolean hasForeignKeyViolation = databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("PRAGMA foreign_key_check")) {
                return resultSet.next();
            }
        });
        assertFalse(hasForeignKeyViolation);

        databaseManager.initializeSchema();
        int eventCountAfterReinitialization = eventRepository.findAll().size();
        assertEquals(2, eventCountAfterReinitialization);
        int versionAfterReinitialization = databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("PRAGMA user_version")) {
                return resultSet.next() ? resultSet.getInt(1) : -1;
            }
        });
        assertEquals(1, versionAfterReinitialization);
    }

    @Test
    void initializesEmptyDatabaseAndCanRepeatInitialization() throws Exception {
        DatabaseManager databaseManager = new DatabaseManager(
                temporaryDirectory.resolve("empty.sqlite"));

        databaseManager.initializeSchema();
        databaseManager.initializeSchema();

        int initializedVersion = databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("PRAGMA user_version")) {
                return resultSet.next() ? resultSet.getInt(1) : -1;
            }
        });
        assertEquals(1, initializedVersion);
        assertEquals("ok", databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("PRAGMA integrity_check")) {
                return resultSet.next() ? resultSet.getString(1) : "missing";
            }
        }));
        boolean noEvents = databaseManager.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(
                         "SELECT COUNT(*) FROM file_events")) {
                return resultSet.next() && resultSet.getInt(1) == 0;
            }
        });
        assertTrue(noEvents);
    }

    private void createLegacyDatabase(DatabaseManager databaseManager) throws Exception {
        try (Connection connection = databaseManager.openConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE monitored_files (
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
                    """);
            statement.execute("""
                    CREATE TABLE file_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        monitored_file_id INTEGER NOT NULL,
                        monitor_root TEXT NOT NULL,
                        file_path TEXT NOT NULL,
                        event_type TEXT NOT NULL CHECK (event_type IN
                            ('SAFE', 'MODIFIED', 'NEW', 'DELETED', 'ERROR')),
                        old_hash TEXT,
                        new_hash TEXT,
                        details TEXT,
                        occurred_at_utc TEXT NOT NULL,
                        FOREIGN KEY (monitored_file_id)
                            REFERENCES monitored_files(id) ON DELETE CASCADE
                    )
                    """);
            statement.executeUpdate("""
                    INSERT INTO monitored_files
                        (id, monitor_root, file_path, sha256_hash, status, details, last_seen_utc)
                    VALUES (7, 'C:\\monitor', 'C:\\monitor\\kept.txt', 'aaaaaaaa',
                            'NEW', 'legacy file', '2026-01-01T00:00:00Z')
                    """);
            statement.executeUpdate("""
                    INSERT INTO file_events
                        (id, monitored_file_id, monitor_root, file_path, event_type,
                         old_hash, new_hash, details, occurred_at_utc)
                    VALUES (11, 7, 'C:\\monitor', 'C:\\monitor\\kept.txt', 'NEW',
                            NULL, 'aaaaaaaa', 'legacy event', '2026-01-01T00:00:00Z')
                    """);
            statement.execute("PRAGMA user_version = 0");
        }
    }
}
