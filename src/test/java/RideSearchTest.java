import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDateTime;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RideSearchTest {

    // User's constructor is private (real users come from the database), so the tests
    // build in-memory users by reflection. No database is needed and User.java is untouched.
    private static User newUser(String name) {
        try {
            Constructor<User> c = User.class.getDeclaredConstructor(String.class, String.class,
                    String.class, String.class, String.class, int.class, long.class);
            c.setAccessible(true);
            return c.newInstance(UUID.randomUUID().toString(), name, name + "@usc.edu",
                    "hash", "salt", 0, 0L);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Could not build a test User; did User's constructor change?", e);
        }
    }

    private final User creator = newUser("creator");
    private final LocalDateTime future = LocalDateTime.now().plusDays(1);
    private final Coordinate usc = new Coordinate(34.0224, -118.2851);
    private final Coordinate dtla = new Coordinate(34.0407, -118.2468);

    private Ride openRide(double pLat, double pLon, double dLat, double dLon) {
        return Ride.createRide(creator, new Coordinate(pLat, pLon), new Coordinate(dLat, dLon), future, 4);
    }

    // ---- Unit tests 1 and 2, White box 6 ----

    @Test
    void zeroRidesReturnsEmpty() {
        assertEquals(0, new RideSearch().searchRidesBetweenCoords(usc, dtla).length);
    }

    @Test
    void oneRideReturnsThatRide() {
        RideSearch rs = new RideSearch();
        Ride r = openRide(34.02, -118.28, 34.04, -118.24);
        rs.addRide(r);
        Ride[] out = rs.searchRidesBetweenCoords(usc, dtla);
        assertEquals(1, out.length);
        assertSame(r, out[0]);
    }

    @Test
    void moreThanThreeReturnsTopThreeInOrder() {
        RideSearch rs = new RideSearch();
        Ride exact   = openRide(34.0224, -118.2851, 34.0407, -118.2468); // deviation 0
        Ride close   = openRide(34.0300, -118.2800, 34.0450, -118.2400);
        Ride mid     = openRide(34.0500, -118.2800, 34.0500, -118.2500);
        Ride far     = openRide(34.1000, -118.3000, 34.1000, -118.3000);
        Ride farthest = openRide(34.2000, -118.4000, 34.2000, -118.4000);
        // add in scrambled order so sorting actually has to work
        for (Ride r : new Ride[] { far, exact, farthest, mid, close }) rs.addRide(r);

        Ride[] out = rs.searchRidesBetweenCoords(usc, dtla);
        assertEquals(3, out.length);
        assertSame(exact, out[0]);
        assertSame(close, out[1]);
        assertSame(mid, out[2]);
    }

    @Test
    void pickupAndDestinationBothCount() {
        RideSearch rs = new RideSearch();
        // A matches the pickup exactly but ends far away; B is a little off on both ends
        Ride a = openRide(34.0224, -118.2851, 34.3000, -118.6000);
        Ride b = openRide(34.0250, -118.2850, 34.0420, -118.2470);
        rs.addRide(a); rs.addRide(b);
        Ride[] out = rs.searchRidesBetweenCoords(usc, dtla);
        assertSame(b, out[0]);
        assertSame(a, out[1]);
    }

    @Test
    void noMatchWhenNothingAvailable() {
        // far-away coordinates still return the nearest open rides (it ranks, it does not filter by radius),
        // so "no match" means no OPEN rides at all
        RideSearch rs = new RideSearch();
        Ride r = openRide(34.02, -118.28, 34.04, -118.24);
        r.cancelRide();
        rs.addRide(r);
        assertEquals(0, rs.searchRidesBetweenCoords(new Coordinate(40.7, -74.0), new Coordinate(40.8, -73.9)).length);
    }

    // ---- Regression 2: full / cancelled / past rides are hidden ----

    @Test
    void cancelledRideIsHidden() {
        RideSearch rs = new RideSearch();
        Ride r = openRide(34.02, -118.28, 34.04, -118.24);
        rs.addRide(r);
        assertEquals(1, rs.searchRidesBetweenCoords(usc, dtla).length);
        r.cancelRide();
        assertEquals(0, rs.searchRidesBetweenCoords(usc, dtla).length);
    }

    @Test
    void fullRideIsHiddenThenReappearsWhenSeatOpens() {
        RideSearch rs = new RideSearch();
        Ride r = Ride.createRide(creator, new Coordinate(34.02, -118.28),
                                 new Coordinate(34.04, -118.24), future, 2);
        rs.addRide(r);
        User rider = newUser("rider");
        assertTrue(r.addRider(rider), "last seat should be taken");
        assertEquals(0, rs.searchRidesBetweenCoords(usc, dtla).length);
        r.leaveRide(rider);
        assertEquals(1, rs.searchRidesBetweenCoords(usc, dtla).length);
    }

    @Test
    void pastRideIsHidden() {
        RideSearch rs = new RideSearch();
        List<User> riders = new ArrayList<>();
        riders.add(creator);
        Ride past = Ride.fromDatabase("old-ride", creator, new Coordinate(34.02, -118.28),
                new Coordinate(34.04, -118.24), LocalDateTime.now().minusHours(2),
                4, null, 3, Ride.STATUS_OPEN, riders);
        rs.addRide(past);
        assertEquals(0, rs.searchRidesBetweenCoords(usc, dtla).length);
    }

    @Test
    void nullInputsReturnEmpty() {
        RideSearch rs = new RideSearch();
        rs.addRide(openRide(34.02, -118.28, 34.04, -118.24));
        assertEquals(0, rs.searchRidesBetweenCoords(null, dtla).length);
        assertEquals(0, rs.searchRidesBetweenCoords(usc, null).length);
    }

    @Test
    void removeRideTakesItOutOfTheCache() {
        RideSearch rs = new RideSearch();
        Ride r = openRide(34.02, -118.28, 34.04, -118.24);
        rs.addRide(r);
        rs.removeRide(r);
        assertEquals(0, rs.cacheSize());
    }

    // ---- Stress tests ----

    @Test
    void stressLargeCacheStillReturnsTopThreeQuickly() {
        RideSearch rs = new RideSearch();
        for (int i = 0; i < 100_000; i++) {
            rs.addRide(openRide(34 + Math.random() * 0.2, -118.4 + Math.random() * 0.2,
                                34 + Math.random() * 0.2, -118.4 + Math.random() * 0.2));
        }
        long start = System.nanoTime();
        Ride[] out = rs.searchRidesBetweenCoords(usc, dtla);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertEquals(3, out.length);
        assertTrue(ms < 1000, "search took " + ms + " ms");
        // sorted: each result is no farther than the next
        for (int i = 0; i + 1 < out.length; i++) {
            assertTrue(dev(out[i]) <= dev(out[i + 1]), "results out of order");
        }
    }

    @Test
    void searchWhileRidesChangeConcurrentlyDoesNotCrash() throws Exception {
        RideSearch rs = new RideSearch();
        List<Ride> rides = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            Ride r = openRide(34.0 + i * 0.0001, -118.3, 34.05, -118.25);
            rides.add(r);
            rs.addRide(r);
        }
        Thread writer = new Thread(() -> {
            for (Ride r : rides) { r.cancelRide(); rs.removeRide(r); }
        });
        writer.start();
        for (int i = 0; i < 200; i++) {
            Ride[] out = rs.searchRidesBetweenCoords(usc, dtla);
            assertTrue(out.length <= 3);
        }
        writer.join();
        assertEquals(0, rs.searchRidesBetweenCoords(usc, dtla).length);
    }

    private double dev(Ride r) {
        return RideSearch.distanceKm(usc, r.getPickup()) + RideSearch.distanceKm(dtla, r.getDestination());
    }
}
