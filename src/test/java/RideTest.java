import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks Ride.java with the real User, JoinRequest and Coordinate classes.
 * No database needed: the test users are built in memory (User's constructor is private,
 * so reflection is used) and are already logged in.
 */
public class RideTest {

    private static int passed = 0;
    private static int failed = 0;
    private static User[] u = new User[6];

    interface Action { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < u.length; i++) {
            u[i] = makeUser(i);
        }

        System.out.println("1. Creating rides...");
        Ride r = ride(u[0], 4);
        check("new ride is open with limit-1 seats", "open".equals(r.getStatus()) && r.getSeatsAvail() == 3);
        check("creator is the only rider", r.isMember(u[0]) && r.getRiders().size() == 1);
        checkThrows("limit 1 rejected", IllegalArgumentException.class, () -> ride(u[0], 1));
        checkThrows("limit 7 rejected", IllegalArgumentException.class, () -> ride(u[0], 7));
        checkThrows("past time rejected", IllegalArgumentException.class,
                () -> Ride.createRide(u[0], c1(), c2(), LocalDateTime.now().minusMinutes(5), 4));
        try {
            Ride.createRide(u[0], c1(), c2(), LocalDateTime.now().minusMinutes(5), 4);
        } catch (IllegalArgumentException e) {
            check("past time message is \"Invalid timeslot\"", "Invalid timeslot".equals(e.getMessage()));
        }

        System.out.println("2. Adding riders...");
        Ride s = ride(u[0], 3);
        check("addRider works and takes a seat", s.addRider(u[1]) && s.getSeatsAvail() == 1);
        check("same user can't join twice", !s.addRider(u[1]) && s.getSeatsAvail() == 1);
        s.addRider(u[2]);
        check("full at zero seats", "full".equals(s.getStatus()) && s.getSeatsAvail() == 0);
        check("full ride rejects another rider", !s.addRider(u[3]) && s.getSeatsAvail() == 0);
        check("full ride is hidden from the map", !s.isVisibleOnMap());

        System.out.println("3. Leaving...");
        s.leaveRide(u[1]);
        check("leaving reopens the ride", "open".equals(s.getStatus()) && s.getSeatsAvail() == 1);
        check("ex-rider loses chat, creator keeps it", !s.canAccessChat(u[1]) && s.canAccessChat(u[0]));
        checkThrows("creator can't leave", IllegalStateException.class, () -> s.leaveRide(u[0]));
        checkThrows("non-member can't leave", IllegalStateException.class, () -> s.leaveRide(u[5]));

        System.out.println("4. Join requests...");
        Ride q = ride(u[0], 4);
        JoinRequest jr = q.requestToJoin(u[1]);
        check("request is pending and uses no seat",
                jr.getStatus() == JoinRequest.Status.PENDING && q.getSeatsAvail() == 3);
        check("button hidden after requesting", !q.canRequestToJoin(u[1]));
        checkThrows("duplicate request rejected", IllegalStateException.class, () -> q.requestToJoin(u[1]));
        checkThrows("creator can't request", IllegalStateException.class, () -> q.requestToJoin(u[0]));
        checkThrows("non-creator can't accept", SecurityException.class, () -> jr.acceptRequest(u[3]));
        jr.acceptRequest(u[0]);
        check("accept: ACCEPTED, member, seat taken, request cleared",
                jr.getStatus() == JoinRequest.Status.ACCEPTED && q.isMember(u[1])
                && q.getSeatsAvail() == 2 && q.getPendingRequests().isEmpty());
        JoinRequest dec = q.requestToJoin(u[2]);
        dec.declineRequest(u[0]);
        check("decline: DECLINED, not a member, seats unchanged",
                dec.getStatus() == JoinRequest.Status.DECLINED && !q.isMember(u[2])
                && q.getSeatsAvail() == 2 && q.getPendingRequests().isEmpty());
        JoinRequest wd = q.requestToJoin(u[3]);
        checkThrows("someone else can't withdraw", SecurityException.class, () -> wd.withdraw(u[4]));
        wd.withdraw(u[3]);
        check("withdraw: WITHDRAWN, seats unchanged",
                wd.getStatus() == JoinRequest.Status.WITHDRAWN && q.getSeatsAvail() == 2);

        System.out.println("5. Cancel and edit...");
        Ride c = ride(u[0], 4);
        c.addRider(u[1]);
        JoinRequest pend = c.requestToJoin(u[2]);
        checkThrows("non-creator can't cancel", SecurityException.class, () -> c.cancelRide(u[1]));
        List<User> notify = c.cancelRide(u[0]);
        check("cancel notifies riders and requesters, not the creator",
                notify.contains(u[1]) && notify.contains(u[2]) && !notify.contains(u[0]));
        check("cancelled: hidden, no chat, pending request shows DECLINED",
                !c.isVisibleOnMap() && !c.canAccessChat(u[1]) && pend.getStatus() == JoinRequest.Status.DECLINED);
        check("second cancel does nothing", c.cancelRide().isEmpty());
        Ride e = ride(u[0], 4);
        e.addRider(u[1]);
        LocalDateTime t = LocalDateTime.now().plusDays(3);
        List<User> told = e.editRide(u[0], new Coordinate(34.1, -118.3), new Coordinate(34.2, -118.4), t);
        check("edit changes the ride and notifies riders", t.equals(e.getDepartureTime()) && told.equals(Arrays.asList(u[1])));
        checkThrows("non-creator can't edit", SecurityException.class, () -> e.editRide(u[1], c1(), c2(), t));

        System.out.println("6. Filters...");
        LocalDateTime dep = LocalDateTime.now().plusDays(2).withHour(15).withMinute(0).withSecond(0).withNano(0);
        Ride f = Ride.createRide(u[0], c1(), c2(), dep, 4);   // 3 seats
        check("matching date, time and seats passes", f.matchesFilters(dep.toLocalDate(), LocalTime.of(15, 0), 3));
        check("wrong date, late time or too many seats fails",
                !f.matchesFilters(dep.toLocalDate().plusDays(1), null, null)
                && !f.matchesFilters(null, LocalTime.of(15, 1), null) && !f.matchesFilters(null, null, 4));

        System.out.println("7. Rebuilding from the database...");
        LocalDateTime later = LocalDateTime.now().plusDays(1);
        Ride db = Ride.fromDatabase("ride-1", u[0], c1(), c2(), later, 3, null, 1, "OPEN", Arrays.asList(u[0], u[1]));
        check("saved ride keeps id, seats, riders", "ride-1".equals(db.getRideId())
                && db.getSeatsAvail() == 1 && db.getRiders().equals(Arrays.asList(u[0], u[1])));
        checkThrows("full status with seats left rejected", IllegalArgumentException.class,
                () -> Ride.fromDatabase("x", u[0], c1(), c2(), later, 4, null, 2, "full", Arrays.asList(u[0], u[1])));
        checkThrows("seats not matching members rejected", IllegalArgumentException.class,
                () -> Ride.fromDatabase("x", u[0], c1(), c2(), later, 4, null, 3, "open", Arrays.asList(u[0], u[1])));
        checkThrows("creator missing from members rejected", IllegalArgumentException.class,
                () -> Ride.fromDatabase("x", u[0], c1(), c2(), later, 4, null, 2, "open", Arrays.asList(u[1])));

        System.out.println("8. Racing for the last seat...");
        int bad = 0;
        for (int i = 0; i < 100; i++) {
            Ride last = ride(u[0], 2);
            AtomicInteger wins = new AtomicInteger();
            race(() -> { if (last.addRider(u[1])) wins.incrementAndGet(); },
                 () -> { if (last.addRider(u[2])) wins.incrementAndGet(); });
            if (wins.get() != 1 || last.getSeatsAvail() != 0 || last.getRiders().size() != 2) bad++;
        }
        check("exactly one winner in 100 races", bad == 0);

        System.out.println("9. Ride keeps User.getRides() in sync (may FAIL until Ride calls addRide/removeRide)...");
        Ride sync = ride(u[4], 3);
        check("creator's rides include a ride they created", u[4].isInRide(sync));
        sync.requestToJoin(u[5]).acceptRequest(u[4]);
        sync.leaveRide(u[5]);
        check("after leaving, the ride is gone from the rider's rides", !u[5].isInRide(sync));
        checkNoThrow("after leaving, the rider can request again", () -> sync.requestToJoin(u[5]));

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
    }

    // ----- helpers -----

    private static User makeUser(int n) throws Exception {
        Constructor<User> ctor = User.class.getDeclaredConstructor(
                String.class, String.class, String.class, String.class, String.class, int.class, long.class);
        ctor.setAccessible(true);
        User user = ctor.newInstance(UUID.randomUUID().toString(), "ridetest" + n,
                "ridetest" + n + "@usc.edu", "unused", "unused", 0, 0L);
        Field f = User.class.getDeclaredField("isLoggedIn");
        f.setAccessible(true);
        f.setBoolean(user, true);
        return user;
    }

    private static void race(Runnable... tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(tasks.length);
        for (Runnable task : tasks) {
            pool.submit(() -> {
                try { start.await(); task.run(); } catch (InterruptedException ignored) { }
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }

    private static Ride ride(User creator, int limit) {
        return Ride.createRide(creator, c1(), c2(), LocalDateTime.now().plusDays(1), limit);
    }

    private static Coordinate c1() { return new Coordinate(34.0224, -118.2851); }

    private static Coordinate c2() { return new Coordinate(33.9416, -118.4085); }

    private static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("   PASS " + name); }
        else { failed++; System.out.println("   FAIL " + name); }
    }

    private static void checkThrows(String name, Class<? extends Throwable> type, Action action) {
        try { action.run(); check(name, false); }
        catch (Throwable t) { check(name, type.isInstance(t)); }
    }

    private static void checkNoThrow(String name, Action action) {
        try { action.run(); check(name, true); }
        catch (Throwable t) { System.out.println("   (threw " + t + ")"); check(name, false); }
    }
}