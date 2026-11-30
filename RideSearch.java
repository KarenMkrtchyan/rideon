import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 RideSearch: finds the rides that best match a rider's desired pickup and destination.
 
 For every open ride, the deviation from the ideal is:
    deviation = distance(desired pickup, ride pickup) + distance(desired destination, ride destination)
 Rides are sorted by deviation (smallest first) and at most the top 3 are returned.
 
 Only members listed in the detailed design are used from the other classes:
    Ride variables: seatsAvail, pickup, destination, status, departureTime
    (status values from the design: open, full, cancelled)
    Coordinate: a latitude and a longitude
 */
public class RideSearch {

    public static final int MAX_RESULTS = 3;
    private static final double EARTH_RADIUS_KM = 6371.0088;

    // In-memory cache of all rides. For now the caller keeps the cache current through setRides/addRide/removeRide.
    private final Set<Ride> rideCache = ConcurrentHashMap.newKeySet();

    public RideSearch() {
    }

    public RideSearch(Collection<Ride> initialRides) {
        setRides(initialRides);
    }

    // Cache management

    // Replaces the whole cache, e.g. after a full reload from the database
    public void setRides(Collection<Ride> rides) {
        rideCache.clear();
        if (rides == null) {
            return;
        }
        for (Ride ride : rides) {
            addRide(ride);
        }
    }

    // Adds a ride to the cache, e.g. right after createRide()
    public void addRide(Ride ride) {
        if (ride != null) {
            rideCache.add(ride);
        }
    }

    // Removes a ride from the cache, e.g. after cancelRide()
    public void removeRide(Ride ride) {
        if (ride != null) {
            rideCache.remove(ride);
        }
    }

    public int cacheSize() {
        return rideCache.size();
    }

    // Search

    /**
     * Returns at most the top 3 open rides, ordered by how close they are to the
     * desired pickup and destination (smallest total deviation first).
     * Returns an empty array when nothing matches, so the UI can show a helpful message.
     */
    public Ride[] searchRidesBetweenCoords(Coordinate pickup, Coordinate destination) {
        if (pickup == null || destination == null) {
            return new Ride[0];
        }

        LocalDateTime now = LocalDateTime.now();
        List<ScoredRide> scored = new ArrayList<>();

        for (Ride ride : rideCache) {
            if (!isSearchable(ride, now)) {
                continue;
            }
            double pickupDeviation = distanceKm(pickup, ride.pickup);
            double destinationDeviation = distanceKm(destination, ride.destination);
            scored.add(new ScoredRide(ride, pickupDeviation + destinationDeviation));
        }

        scored.sort(Comparator.comparingDouble(s -> s.deviation));

        int count = Math.min(MAX_RESULTS, scored.size());
        Ride[] results = new Ride[count];
        for (int i = 0; i < count; i++) {
            results[i] = scored.get(i).ride;
        }
        return results;
    }

    // Helpers

    // Only open, non-full, future rides with valid coordinates are shown to users
    private boolean isSearchable(Ride ride, LocalDateTime now) {
        if (ride == null) {
            return false;
        }
        if (!"open".equalsIgnoreCase(ride.status)) {
            return false;
        }
        if (ride.seatsAvail <= 0) {
            return false;
        }
        if (ride.departureTime == null || !ride.departureTime.isAfter(now)) {
            return false;
        }
        return ride.pickup != null && ride.destination != null;
    }

    // Great-circle distance in kilometers between two coordinates
    static double distanceKm(Coordinate a, Coordinate b) {
        double lat1 = Math.toRadians(a.latitude);
        double lat2 = Math.toRadians(b.latitude);
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(b.longitude - a.longitude);

        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_RADIUS_KM * Math.asin(Math.min(1.0, Math.sqrt(h)));
    }

    // A ride paired with its precomputed deviation so the sort never recomputes distances
    private static class ScoredRide {
        final Ride ride;
        final double deviation;

        ScoredRide(Ride ride, double deviation) {
            this.ride = ride;
            this.deviation = deviation;
        }
    }
}
