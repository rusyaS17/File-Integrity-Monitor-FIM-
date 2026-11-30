package kz.kaznaru.fim.desktop.viewmodel;

import kz.kaznaru.fim.model.EventActivityBucket;
import kz.kaznaru.fim.model.EventType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActivityChartMapperTest {

    @Test
    void mapsTwentyFourHourlyBucketsAcrossLocalMidnightAndKeepsEventTotals() {
        List<EventActivityBucket> buckets = List.of(
                new EventActivityBucket(
                        Instant.parse("2026-11-29T19:00:00Z"),
                        Map.of(EventType.NEW, 4L,
                                EventType.MODIFIED, 1L,
                                EventType.DELETED, 1L)));

        List<ActivityChartPoint> points = ActivityChartMapper.toLocalPoints(
                buckets,
                Instant.parse("2026-11-29T10:00:00Z"),
                Instant.parse("2026-11-30T10:00:00Z"),
                Duration.ofHours(1),
                ZoneId.of("Asia/Qyzylorda"));

        assertEquals(24, points.size());
        assertEquals("Nov 29 15:00", points.get(0).localTimeLabel());
        assertEquals(0, points.get(0).eventCount());
        assertEquals("Nov 30 00:00", points.get(9).localTimeLabel());
        assertEquals(6, points.get(9).eventCount());
        assertEquals("Nov 30 14:00", points.get(23).localTimeLabel());
        assertEquals(0, points.get(23).eventCount());
    }

    @Test
    void fillsAllHourlyIntervalsWithZeroWhenThereAreNoPersistedEvents() {
        List<ActivityChartPoint> points = ActivityChartMapper.toLocalPoints(
                List.of(),
                Instant.parse("2026-03-16T12:00:00Z"),
                Instant.parse("2026-03-17T12:00:00Z"),
                Duration.ofHours(1),
                ZoneId.of("UTC"));

        assertEquals(24, points.size());
        assertTrue(points.stream().allMatch(point -> point.eventCount() == 0));
        assertEquals("Mar 16 12:00", points.get(0).localTimeLabel());
        assertEquals("Mar 17 11:00", points.get(23).localTimeLabel());
    }

    @Test
    void retainsRealEventsOnlyInTheirUtcHourBucket() {
        EventActivityBucket populatedBucket = new EventActivityBucket(
                Instant.parse("2026-03-17T11:00:00Z"),
                Map.of(EventType.NEW, 4L,
                        EventType.MODIFIED, 1L,
                        EventType.DELETED, 1L));

        List<ActivityChartPoint> points = ActivityChartMapper.toLocalPoints(
                List.of(populatedBucket),
                Instant.parse("2026-03-16T12:00:00Z"),
                Instant.parse("2026-03-17T12:00:00Z"),
                Duration.ofHours(1),
                ZoneId.of("America/Los_Angeles"));

        assertEquals(24, points.size());
        assertEquals("Mar 17 04:00", points.get(23).localTimeLabel());
        assertEquals(6, points.get(23).eventCount());
        assertEquals(0, points.get(22).eventCount());
    }

    @Test
    void rejectsInvalidQueryRangeAndBucketSize() {
        assertThrows(IllegalArgumentException.class, () -> ActivityChartMapper.toLocalPoints(
                List.of(),
                Instant.parse("2026-03-17T12:00:00Z"),
                Instant.parse("2026-03-17T12:00:00Z"),
                Duration.ofHours(1),
                ZoneId.of("UTC")));
        assertThrows(IllegalArgumentException.class, () -> ActivityChartMapper.toLocalPoints(
                List.of(),
                Instant.parse("2026-03-16T12:00:00Z"),
                Instant.parse("2026-03-17T12:00:00Z"),
                Duration.ZERO,
                ZoneId.of("UTC")));
    }
}
