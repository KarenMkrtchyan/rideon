import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/** The join-request state machine, permissions, and the races from the testing plan. */
public class JoinRequestConcurrencyTest {

    private User creator;
    private User student;
    private Ride ride;

    @BeforeEach
    void setUp() {
        creator = TestSupport.loggedInUser("creator");
        student = TestSupport.loggedInUser("student");
        ride = TestSupport.ride(creator, 4);
    }

    // ---------- state machine ----------

    @Test
    void newRequestIsPending() {
        JoinRequest r = ride.requestToJoin(student);
        assertEquals(JoinRequest.Status.PENDING, r.getStatus());
        assertEquals(ride, r.getRide());
        assertEquals(student, r.getRequester());
        assertTrue(student.getJoinRequests().contains(r));
        assertTrue(ride.getPendingRequests().contains(r));
    }

    @Test
    void acceptAddsTheStudentAndTakesASeat() {
        JoinRequest r = ride.requestToJoin(student);
        r.acceptRequest(creator);
        assertEquals(JoinRequest.Status.ACCEPTED, r.getStatus());
        assertTrue(ride.isMember(student));
        assertTrue(student.isInRide(ride));
        assertEquals(2, ride.getSeatsAvail());
        assertFalse(ride.getPendingRequests().contains(r));
    }

    @Test
    void declineLeavesSeatsUnchanged() {
        JoinRequest r = ride.requestToJoin(student);
        r.declineRequest(creator);
        assertEquals(JoinRequest.Status.DECLINED, r.getStatus());
        assertFalse(ride.isMember(student));
        assertEquals(3, ride.getSeatsAvail());
    }

    @Test
    void withdrawRemovesTheRequestFromBothSides() {
        JoinRequest r = ride.requestToJoin(student);
        r.withdraw(student);
        assertEquals(JoinRequest.Status.WITHDRAWN, r.getStatus());
        assertFalse(ride.getPendingRequests().contains(r));
        assertFalse(student.getJoinRequests().contains(r), "testing plan unit test 5");
    }

    @Test
    void onlyPendingRequestsCanChange() {
        JoinRequest r = ride.requestToJoin(student);
        r.declineRequest(creator);
        assertThrows(IllegalStateException.class, () -> r.acceptRequest(creator));
        assertThrows(IllegalStateException.class, () -> r.declineRequest(creator));
        assertThrows(IllegalStateException.class, () -> r.withdraw(student));
    }

    // ---------- permissions ----------

    @Test
    void onlyTheCreatorCanAcceptOrDecline() {
        JoinRequest r = ride.requestToJoin(student);
        User stranger = TestSupport.loggedInUser("stranger");
        assertThrows(SecurityException.class, () -> r.acceptRequest(stranger));
        assertThrows(SecurityException.class, () -> r.declineRequest(student));
        assertEquals(JoinRequest.Status.PENDING, r.getStatus());
    }

    @Test
    void onlyTheRequesterCanWithdraw() {
        JoinRequest r = ride.requestToJoin(student);
        assertThrows(SecurityException.class, () -> r.withdraw(creator));
    }

    @Test
    void actingUserMustBeLoggedIn() {
        JoinRequest r = ride.requestToJoin(student);
        TestSupport.setLoggedIn(creator, false);
        assertThrows(IllegalStateException.class, () -> r.acceptRequest(creator));
        assertThrows(IllegalArgumentException.class, () -> r.acceptRequest(null));
    }

    @Test
    void creatorCannotRequestOwnRideAndNoDuplicates() {
        assertThrows(RuntimeException.class, () -> ride.requestToJoin(creator));
        ride.requestToJoin(student);
        assertThrows(IllegalStateException.class, () -> ride.requestToJoin(student));
    }

    @Test
    void cannotAcceptIntoAFullOrCancelledRide() {
        Ride small = TestSupport.ride(creator, 2);
        JoinRequest first = small.requestToJoin(student);
        JoinRequest second = small.requestToJoin(TestSupport.loggedInUser("late"));
        first.acceptRequest(creator);
        assertEquals("full", small.getStatus());
        assertThrows(IllegalStateException.class, () -> second.acceptRequest(creator));

        JoinRequest r = ride.requestToJoin(TestSupport.loggedInUser("other"));
        ride.cancelRide();
        assertThrows(IllegalStateException.class, () -> r.acceptRequest(creator));
    }

    // ---------- races from the testing plan ----------

    private static void race(Runnable... tasks) throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(tasks.length);
        for (Runnable t : tasks) {
            pool.submit(() -> {
                try {
                    go.await();
                    t.run();
                } catch (InterruptedException ignored) {
                    // ignore
                } catch (RuntimeException expected) {
                    // the loser of a race is expected to throw
                }
            });
        }
        go.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }

    /** White box test 2: two students, one last seat. */
    @RepeatedTest(20)
    void onlyOneStudentGetsTheLastSeat() throws Exception {
        Ride small = TestSupport.ride(creator, 2);
        User s1 = TestSupport.loggedInUser("s1");
        User s2 = TestSupport.loggedInUser("s2");
        JoinRequest r1 = small.requestToJoin(s1);
        JoinRequest r2 = small.requestToJoin(s2);
        race(() -> r1.acceptRequest(creator), () -> r2.acceptRequest(creator));
        assertEquals(0, small.getSeatsAvail());
        assertEquals(1, (small.isMember(s1) ? 1 : 0) + (small.isMember(s2) ? 1 : 0));
    }

    /** White box test 7: accept and withdraw at the same time end in one state. */
    @RepeatedTest(20)
    void acceptAndWithdrawRaceEndsInOneState() throws Exception {
        JoinRequest r = ride.requestToJoin(student);
        race(() -> r.acceptRequest(creator), () -> r.withdraw(student));
        JoinRequest.Status s = r.getStatus();
        assertTrue(s == JoinRequest.Status.ACCEPTED || s == JoinRequest.Status.WITHDRAWN, "got " + s);
        assertEquals(s == JoinRequest.Status.ACCEPTED, ride.isMember(student));
        assertEquals(s == JoinRequest.Status.ACCEPTED ? 2 : 3, ride.getSeatsAvail());
    }

    @Test
    void manyAcceptsNeverOversellARide() throws Exception {
        Ride big = TestSupport.ride(creator, 4);                // 3 open seats
        List<JoinRequest> requests = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            requests.add(big.requestToJoin(TestSupport.loggedInUser("s" + i)));
        }
        AtomicInteger accepted = new AtomicInteger();
        race(requests.stream().<Runnable>map(r -> () -> {
            r.acceptRequest(creator);
            accepted.incrementAndGet();
        }).toArray(Runnable[]::new));
        assertEquals(3, accepted.get());
        assertEquals(0, big.getSeatsAvail());
        assertEquals(4, big.getRiders().size());
    }

    // ---------- requirements from the spec ----------

    /**
     * Requirements: "Students can request to join multiple carpools, but once they are
     * approved for one then their other requests are withdrawn."
     */
    @Test
    void acceptingOneRequestWithdrawsTheStudentsOtherRequests() {
        User otherCreator = TestSupport.loggedInUser("otherCreator");
        Ride other = TestSupport.ride(otherCreator, 4);
        JoinRequest here = ride.requestToJoin(student);
        JoinRequest there = other.requestToJoin(student);

        here.acceptRequest(creator);

        assertEquals(JoinRequest.Status.WITHDRAWN, there.getStatus(), "other pending request should be withdrawn");
        assertFalse(other.getPendingRequests().contains(there));
    }

    /**
     * White box test 5: two creators accept the same student at the same time;
     * the student should end up in only one carpool.
     */
    @RepeatedTest(10)
    void studentEndsUpInOnlyOneCarpoolWhenTwoCreatorsAcceptAtOnce() throws Exception {
        User otherCreator = TestSupport.loggedInUser("otherCreator");
        Ride other = TestSupport.ride(otherCreator, 4);
        JoinRequest here = ride.requestToJoin(student);
        JoinRequest there = other.requestToJoin(student);

        race(() -> here.acceptRequest(creator), () -> there.acceptRequest(otherCreator));

        int memberships = (ride.isMember(student) ? 1 : 0) + (other.isMember(student) ? 1 : 0);
        assertEquals(1, memberships, "student joined " + memberships + " carpools");
    }

    /**
     * Accepting a student while the same student withdraws, requests another ride
     * and the creator cancels must never deadlock (race() fails if it hangs).
     */
    @RepeatedTest(20)
    void acceptRacingOtherActionsNeverDeadlocks() throws Exception {
        User otherCreator = TestSupport.loggedInUser("otherCreator");
        Ride other = TestSupport.ride(otherCreator, 4);
        Ride third = TestSupport.ride(TestSupport.loggedInUser("thirdCreator"), 4);
        JoinRequest here = ride.requestToJoin(student);
        JoinRequest there = other.requestToJoin(student);

        race(() -> here.acceptRequest(creator),
                () -> there.acceptRequest(otherCreator),
                () -> there.withdraw(student),
                () -> third.requestToJoin(student),
                () -> ride.cancelRide());

        int memberships = (ride.isMember(student) ? 1 : 0) + (other.isMember(student) ? 1 : 0);
        assertTrue(memberships <= 1, "student joined " + memberships + " carpools");
    }
}