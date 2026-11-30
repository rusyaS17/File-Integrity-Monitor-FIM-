package kz.kaznaru.fim.desktop.viewmodel;

import kz.kaznaru.fim.model.EventActivityBucket;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Converts real UTC activity buckets into local-time chart labels. */
public final class ActivityChartMapper {

    private static final DateTimeFormatter LOCAL_TIME_FORMAT =
            DateTimeFormatter.ofPattern("MMM d HH:mm", Locale.ENGLISH);

    private ActivityChartMapper() {
    }

    public static List<ActivityChartPoint> toLocalPoints(
            List<EventActivityBucket> buckets,
            Instant fromInclusive,
            Instant toExclusive,
            Duration bucketSize,
            ZoneId timeZone) {
        Objects.requireNonNull(buckets, "buckets");
        Objects.requireNonNull(fromInclusive, "fromInclusive");
        Objects.requireNonNull(toExclusive, "toExclusive");
        Objects.requireNonNull(bucketSize, "bucketSize");
        Objects.requireNonNull(timeZone, "timeZone");
        if (!fromInclusive.isBefore(toExclusive)) {
            throw new IllegalArgumentException("fromInclusive must be before toExclusive");
        }
        if (bucketSize.isZero() || bucketSize.isNegative()
                || bucketSize.getNano() != 0 || bucketSize.getSeconds() <= 0) {
            throw new IllegalArgumentException(
                    "bucketSize must be a positive whole number of seconds");
        }

        long bucketSeconds = bucketSize.getSeconds();
        if (!isBucketBoundary(fromInclusive, bucketSeconds)
                || !isBucketBoundary(toExclusive, bucketSeconds)) {
            throw new IllegalArgumentException(
                    "Dashboard activity range must align to bucket boundaries");
        }
        Map<Instant, Long> eventsByBucket = new HashMap<>();
        for (EventActivityBucket bucket : buckets) {
            eventsByBucket.put(bucket.bucketStartUtc(), bucket.totalEvents());
        }

        DateTimeFormatter formatter = LOCAL_TIME_FORMAT.withZone(timeZone);
        ArrayList<ActivityChartPoint> points = new ArrayList<>();
        Instant bucketStart = fromInclusive;
        for (; bucketStart.isBefore(toExclusive);
                bucketStart = bucketStart.plusSeconds(bucketSeconds)) {
            points.add(new ActivityChartPoint(
                    formatter.format(bucketStart),
                    eventsByBucket.getOrDefault(bucketStart, 0L)));
        }
        return List.copyOf(points);
    }

    private static boolean isBucketBoundary(Instant instant, long bucketSeconds) {
        return instant.getNano() == 0
                && Math.floorMod(instant.getEpochSecond(), bucketSeconds) == 0;
    }
}
