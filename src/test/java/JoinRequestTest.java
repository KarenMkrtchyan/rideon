import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link JoinRequest}.
 *
 * Uses reflection to instantiate {@link User} objects without requiring a live
 * PostgreSQL/Supabase connection during CI runs on GitHub.
 */
class JoinRequestTest {

    private User creator;
    private User studentA;
    private User studentB;
    private Coordinate pickup;
    private Coordinate destination;
    private LocalDateTime futureDeparture;
    private Ride openRide;

    @BeforeEach
    void setUp() throws Exception {
        creator = createTestUser("creator_user", "creator@usc.edu", true);
        studentA = createTestUser("student_a", "studenta@usc.edu", true);
        studentB = createTestUser("student_b", "studentb@usc.edu", true);

        pickup = new Coordinate(34.0224, -118.2851);
        destination = new Coordinate(33.9416, -118.4085);
        futureDeparture = LocalDateTime.now().plusDays(2);

        openRide = Ride.createRide(creator, pickup, destination, futureDeparture, 3);
    }

    // ---------------------------------------------------------------------
    // Test helpers (avoids DB dependency in User.register / User.login)
    // ---------------------------------------------------------------------

    private static User createTestUser(String username, String email, boolean loggedIn) throws Exception {
        Constructor<User> ctor = User.class.getDeclaredConstructor(
                String.class, String.class, String.class,
                String.class, String.class, int.class, long.class);
        ctor.setAccessible(true);
        User user = ctor.newInstance(
                UUID.randomUUID().toString(),
                username,
                email,
                "dummyHash",
                "dummySalt",
                0,
                0L);
        setLoggedIn(user, loggedIn);
        return user;
    }

    private static void setLoggedIn(User user, boolean loggedIn) throws Exception {
        Field field = User.class.getDeclaredField("isLoggedIn");
        field.setAccessible(true);
        field.setBoolean(user, loggedIn);
    }

    private Ride createPastOpenRide() {
        List<User> riders = new ArrayList<>();
        riders.add(creator);
        return Ride.fromDatabase(
                UUID.randomUUID().toString(),
                creator,
                pickup,
                destination,
                LocalDateTime.now().minusHours(2),
                3,
                null,
                2,
                Ride.STATUS_OPEN,
                riders);
    }

    // =====================================================================
    // Construction tests
    // =====================================================================

    @Nested
    @DisplayName("Primary Constructor")
    class PrimaryConstructorTests {

        @Test
        @DisplayName("Creates PENDING request and registers it on requester profile")
        void createsPendingRequestSuccessfully() {
            long before = System.currentTimeMillis();
            JoinRequest request = new JoinRequest(openRide, studentA);
            long after = System.currentTimeMillis();

            assertNotNull(request.getRequestId());
            assertFalse(request.getRequestId().isBlank());
            assertEquals(openRide, request.getRide());
            assertEquals(studentA, request.getRequester());
            assertEquals(JoinRequest.Status.PENDING, request.getStatus());
            assertTrue(request.getCreatedAtTimestamp() >= before && request.getCreatedAtTimestamp() <= after);
            assertTrue(studentA.getJoinRequests().contains(request));
        }

        @Test
        @DisplayName("Throws IllegalArgumentException when ride is null")
        void throwsWhenRideIsNull() {
            IllegalArgumentException ex = assertThrows(
                    IllegalArgumentException.class,
                    () -> new JoinRequest(null, studentA));
            assertEquals("Ride cannot be null.", ex.getMessage());
        }

        @Test
        @DisplayName("Throws IllegalArgumentException when requester is null")
        void throwsWhenRequesterIsNull() {
            IllegalArgumentException ex = assertThrows(
                    IllegalArgumentException.class,
                    () -> new JoinRequest(openRide, null));
            assertEquals("Requester cannot be null.", ex.getMessage());
        }

        @Test
        @DisplayName("Throws IllegalStateException when requester is not logged in")
        void throwsWhenRequesterNotLoggedIn() throws Exception {
            setLoggedIn(studentA, false);
            assertThrows(IllegalStateException.class, () -> new JoinRequest(openRide, studentA));
        }

        @Test
        @DisplayName("Throws IllegalArgumentException when creator requests to join own ride")
        void throwsWhenCreatorRequestsOwnRide() {
            IllegalArgumentException ex = assertThrows(
                    IllegalArgumentException.class,
                    () -> new JoinRequest(openRide, creator));
            assertEquals("Ride creator cannot request to join their own ride.", ex.getMessage());
        }

        @Test
        @DisplayName("Throws IllegalArgumentException when requester is already a member of the ride")
        void throwsWhenRequesterAlreadyMember() {
            JoinRequest initial = openRide.requestToJoin(studentA);
            initial.acceptRequest(creator);

            IllegalArgumentException ex = assertThrows(
                    IllegalArgumentException.class,
                    () -> new JoinRequest(openRide, studentA));
            assertEquals("User is already a member of this ride.", ex.getMessage());
        }

        @Test
        @DisplayName("Throws IllegalStateException when ride is full")
        void throwsWhenRideIsFull() {
            Ride twoSeatRide = Ride.createRide(creator, pickup, destination, futureDeparture, 2);
            twoSeatRide.requestToJoin(studentB).acceptRequest(creator);
            assertEquals(Ride.STATUS_FULL, twoSeatRide.getStatus());

            assertThrows(IllegalStateException.class, () -> new JoinRequest(twoSeatRide, studentA));
        }

        @Test
        @DisplayName("Throws IllegalStateException when ride is cancelled")
        void throwsWhenRideIsCancelled() {
            openRide.cancelRide(creator);
            assertThrows(IllegalStateException.class, () -> new JoinRequest(openRide, studentA));
        }

        @Test
        @DisplayName("Throws IllegalStateException when ride has already departed")
        void throwsWhenRideHasDeparted() {
            Ride pastRide = createPastOpenRide();
            IllegalStateException ex = assertThrows(
                    IllegalStateException.class,
                    () -> new JoinRequest(pastRide, studentA));
            assertEquals("Cannot request to join: carpool has already departed.", ex.getMessage());
        }

        @Test
        @DisplayName("Throws IllegalStateException when requester already has a PENDING request for the ride")
        void throwsWhenDuplicatePendingRequestExists() {
            new JoinRequest(openRide, studentA);
            IllegalStateException ex = assertThrows(
                    IllegalStateException.class,
                    () -> new JoinRequest(openRide, studentA));
            assertEquals("User already has a pending request for this ride.", ex.getMessage());
        }

        @Test
        @DisplayName("Allows new request if previous request for the same ride was DECLINED or WITHDRAWN")
        void allowsNewRequestAfterDeclinedOrWithdrawn() {
            JoinRequest first = openRide.requestToJoin(studentA);
            first.declineRequest(creator);

            JoinRequest second = openRide.requestToJoin(studentA);
            assertEquals(JoinRequest.Status.PENDING, second.getStatus());
            second.withdraw(studentA);

            JoinRequest third = new JoinRequest(openRide, studentA);
            assertEquals(JoinRequest.Status.PENDING, third.getStatus());
        }
    }

    @Nested
    @DisplayName("Database Reconstruction Constructor")
    class ReconstructionConstructorTests {

        @Test
        @DisplayName("Rebuilds stored JoinRequest without mutating requester list")
        void rebuildsStoredRequest() {
            long ts = 1700000000000L;
            JoinRequest restored = new JoinRequest(
                    "req-123", openRide, studentA, JoinRequest.Status.ACCEPTED, ts);

            assertEquals("req-123", restored.getRequestId());
            assertEquals(openRide, restored.getRide());
            assertEquals(studentA, restored.getRequester());
            assertEquals(JoinRequest.Status.ACCEPTED, restored.getStatus());
            assertEquals(ts, restored.getCreatedAtTimestamp());
            assertFalse(studentA.getJoinRequests().contains(restored));
        }

        @Test
        @DisplayName("Validates required fields on reconstruction")
        void validatesFieldsOnReconstruction() {
            assertThrows(IllegalArgumentException.class,
                    () -> new JoinRequest(null, openRide, studentA, JoinRequest.Status.PENDING, 1L));
            assertThrows(IllegalArgumentException.class,
                    () -> new JoinRequest("   ", openRide, studentA, JoinRequest.Status.PENDING, 1L));
            assertThrows(IllegalArgumentException.class,
                    () -> new JoinRequest("req-1", null, studentA, JoinRequest.Status.PENDING, 1L));
            assertThrows(IllegalArgumentException.class,
                    () -> new JoinRequest("req-1", openRide, null, JoinRequest.Status.PENDING, 1L));
            assertThrows(IllegalArgumentException.class,
                    () -> new JoinRequest("req-1", openRide, studentA, null, 1L));
        }
    }

    // =====================================================================
    // State machine: acceptRequest
    // =====================================================================

    @Nested
    @DisplayName("acceptRequest()")
    class AcceptRequestTests {

        @Test
        @DisplayName("Creator accepts PENDING request: updates status, adds rider, decrements seats")
        void creatorAcceptsPendingRequest() {
            JoinRequest request = openRide.requestToJoin(studentA);
            int seatsBefore = openRide.getSeatsAvail();

            request.acceptRequest(creator);

            assertEquals(JoinRequest.Status.ACCEPTED, request.getStatus());
            assertTrue(openRide.isMember(studentA));
            assertTrue(studentA.isInRide(openRide));
            assertEquals(seatsBefore - 1, openRide.getSeatsAvail());
            assertEquals(Ride.STATUS_OPEN, openRide.getStatus());
            assertFalse(openRide.getPendingRequests().contains(request));
        }

        @Test
        @DisplayName("Accepting the last available seat marks the ride as full")
        void acceptingLastSeatMarksRideFull() {
            Ride twoSeatRide = Ride.createRide(creator, pickup, destination, futureDeparture, 2);
            JoinRequest request = twoSeatRide.requestToJoin(studentA);

            request.acceptRequest(creator);

            assertEquals(JoinRequest.Status.ACCEPTED, request.getStatus());
            assertEquals(0, twoSeatRide.getSeatsAvail());
            assertEquals(Ride.STATUS_FULL, twoSeatRide.getStatus());
        }

        @Test
        @DisplayName("Accepting works even when requester is currently offline")
        void creatorCanAcceptWhenRequesterOffline() throws Exception {
            JoinRequest request = openRide.requestToJoin(studentA);
            setLoggedIn(studentA, false);

            request.acceptRequest(creator);

            assertEquals(JoinRequest.Status.ACCEPTED, request.getStatus());
            assertTrue(openRide.isMember(studentA));
            assertTrue(studentA.isInRide(openRide));
        }

        @Test
        @DisplayName("Throws IllegalArgumentException when actingUser is null")
        void throwsWhenActingUserNull() {
            JoinRequest request = openRide.requestToJoin(studentA);
            assertThrows(IllegalArgumentException.class, () -> request.acceptRequest(null));
        }

        @Test
        @DisplayName("Throws IllegalStateException when actingUser is not logged in")
        void throwsWhenActingUserNotLoggedIn() throws Exception {
            JoinRequest request = openRide.requestToJoin(studentA);
            setLoggedIn(creator, false);

            assertThrows(IllegalStateException.class, () -> request.acceptRequest(creator));
            assertEquals(JoinRequest.Status.PENDING, request.getStatus());
        }

        @Test
        @DisplayName("Throws SecurityException when non-creator tries to accept")
        void throwsWhenNonCreatorAccepts() {
            JoinRequest request = openRide.requestToJoin(studentA);

            assertThrows(SecurityException.class, () -> request.acceptRequest(studentA));
            assertThrows(SecurityException.class, () -> request.acceptRequest(studentB));
            assertEquals(JoinRequest.Status.PENDING, request.getStatus());
        }

        @Test
        @DisplayName("Throws IllegalStateException when request is no longer PENDING")
        void throwsWhenNotPending() {
            JoinRequest accepted = openRide.requestToJoin(studentA);
            accepted.acceptRequest(creator);
            assertThrows(IllegalStateException.class, () -> accepted.acceptRequest(creator));

            JoinRequest declined = openRide.requestToJoin(studentB);
            declined.declineRequest(creator);
            assertThrows(IllegalStateException.class, () -> declined.acceptRequest(creator));
        }

        @Test
        @DisplayName("Throws IllegalStateException and transitions to DECLINED if ride was cancelled")
        void throwsAndDeclinesIfRideCancelled() {
            JoinRequest request = openRide.requestToJoin(studentA);
            openRide.cancelRide(creator);

            assertThrows(IllegalStateException.class, () -> request.acceptRequest(creator));
            assertEquals(JoinRequest.Status.DECLINED, request.getStatus());
        }

        @Test
        @DisplayName("Throws IllegalStateException when ride became full before acceptance")
        void throwsWhenRideBecomesFull() {
            Ride twoSeatRide = Ride.createRide(creator, pickup, destination, futureDeparture, 2);
            JoinRequest reqA = twoSeatRide.requestToJoin(studentA);
            JoinRequest reqB = twoSeatRide.requestToJoin(studentB);

            reqA.acceptRequest(creator);
            assertThrows(IllegalStateException.class, () -> reqB.acceptRequest(creator));
            assertEquals(JoinRequest.Status.PENDING, reqB.getStatus());
        }

        @Test
        @DisplayName("Throws IllegalStateException when ride has departed before acceptance")
        void throwsWhenRideDepartedBeforeAccept() {
            Ride pastRide = createPastOpenRide();
            JoinRequest restored = new JoinRequest(
                    "req-past", pastRide, studentA, JoinRequest.Status.PENDING, System.currentTimeMillis());
            pastRide.restorePendingRequest(restored);

            IllegalStateException ex = assertThrows(
                    IllegalStateException.class,
                    () -> restored.acceptRequest(creator));
            assertEquals("Cannot accept request: carpool has already departed.", ex.getMessage());
        }
    }

    // =====================================================================
    // State machine: declineRequest
    // =====================================================================

    @Nested
    @DisplayName("declineRequest()")
    class DeclineRequestTests {

        @Test
        @DisplayName("Creator declines PENDING request and removes it from ride pending list")
        void creatorDeclinesPendingRequest() {
            JoinRequest request = openRide.requestToJoin(studentA);
            int seatsBefore = openRide.getSeatsAvail();

            request.declineRequest(creator);

            assertEquals(JoinRequest.Status.DECLINED, request.getStatus());
            assertFalse(openRide.isMember(studentA));
            assertFalse(studentA.isInRide(openRide));
            assertEquals(seatsBefore, openRide.getSeatsAvail());
            assertFalse(openRide.getPendingRequests().contains(request));
        }

        @Test
        @DisplayName("Throws IllegalArgumentException when actingUser is null")
        void throwsWhenActingUserNull() {
            JoinRequest request = openRide.requestToJoin(studentA);
            assertThrows(IllegalArgumentException.class, () -> request.declineRequest(null));
        }

        @Test
        @DisplayName("Throws IllegalStateException when actingUser is not logged in")
        void throwsWhenActingUserNotLoggedIn() throws Exception {
            JoinRequest request = openRide.requestToJoin(studentA);
            setLoggedIn(creator, false);

            assertThrows(IllegalStateException.class, () -> request.declineRequest(creator));
            assertEquals(JoinRequest.Status.PENDING, request.getStatus());
        }

        @Test
        @DisplayName("Throws SecurityException when non-creator tries to decline")
        void throwsWhenNonCreatorDeclines() {
            JoinRequest request = openRide.requestToJoin(studentA);

            assertThrows(SecurityException.class, () -> request.declineRequest(studentA));
            assertThrows(SecurityException.class, () -> request.declineRequest(studentB));
            assertEquals(JoinRequest.Status.PENDING, request.getStatus());
        }

        @Test
        @DisplayName("Throws IllegalStateException when request is already WITHDRAWN or ACCEPTED")
        void throwsWhenNotPending() {
            JoinRequest withdrawn = openRide.requestToJoin(studentA);
            withdrawn.withdraw(studentA);
            assertThrows(IllegalStateException.class, () -> withdrawn.declineRequest(creator));

            JoinRequest accepted = openRide.requestToJoin(studentB);
            accepted.acceptRequest(creator);
            assertThrows(IllegalStateException.class, () -> accepted.declineRequest(creator));
        }
    }

    // =====================================================================
    // State machine: withdraw
    // =====================================================================

    @Nested
    @DisplayName("withdraw()")
    class WithdrawTests {

        @Test
        @DisplayName("Requester withdraws PENDING request and removes it from ride pending list")
        void requesterWithdrawsPendingRequest() {
            JoinRequest request = openRide.requestToJoin(studentA);
            int seatsBefore = openRide.getSeatsAvail();

            request.withdraw(studentA);

            assertEquals(JoinRequest.Status.WITHDRAWN, request.getStatus());
            assertFalse(openRide.isMember(studentA));
            assertEquals(seatsBefore, openRide.getSeatsAvail());
            assertFalse(openRide.getPendingRequests().contains(request));
        }

        @Test
        @DisplayName("Throws IllegalArgumentException when actingUser is null")
        void throwsWhenActingUserNull() {
            JoinRequest request = openRide.requestToJoin(studentA);
            assertThrows(IllegalArgumentException.class, () -> request.withdraw(null));
        }

        @Test
        @DisplayName("Throws IllegalStateException when actingUser is not logged in")
        void throwsWhenActingUserNotLoggedIn() throws Exception {
            JoinRequest request = openRide.requestToJoin(studentA);
            setLoggedIn(studentA, false);

            assertThrows(IllegalStateException.class, () -> request.withdraw(studentA));
            assertEquals(JoinRequest.Status.PENDING, request.getStatus());
        }

        @Test
        @DisplayName("Throws SecurityException when creator or another user tries to withdraw")
        void throwsWhenNonRequesterWithdraws() {
            JoinRequest request = openRide.requestToJoin(studentA);

            assertThrows(SecurityException.class, () -> request.withdraw(creator));
            assertThrows(SecurityException.class, () -> request.withdraw(studentB));
            assertEquals(JoinRequest.Status.PENDING, request.getStatus());
        }

        @Test
        @DisplayName("Throws IllegalStateException when request is already ACCEPTED or DECLINED")
        void throwsWhenNotPending() {
            JoinRequest accepted = openRide.requestToJoin(studentA);
            accepted.acceptRequest(creator);
            assertThrows(IllegalStateException.class, () -> accepted.withdraw(studentA));

            JoinRequest declined = openRide.requestToJoin(studentB);
            declined.declineRequest(creator);
            assertThrows(IllegalStateException.class, () -> declined.withdraw(studentB));
        }
    }

    // =====================================================================
    // Cancellation sync, identity & formatting, concurrency
    // =====================================================================

    @Nested
    @DisplayName("Status Sync, Identity & Concurrency")
    class SyncIdentityAndConcurrencyTests {

        @Test
        @DisplayName("getStatus() auto-transitions PENDING request to DECLINED when ride is cancelled")
        void getStatusTransitionsPendingToDeclinedOnRideCancel() {
            JoinRequest pending = openRide.requestToJoin(studentA);
            JoinRequest accepted = openRide.requestToJoin(studentB);
            accepted.acceptRequest(creator);

            openRide.cancelRide(creator);

            assertEquals(JoinRequest.Status.DECLINED, pending.getStatus());
            assertEquals(JoinRequest.Status.ACCEPTED, accepted.getStatus());
        }

        @Test
        @DisplayName("equals() and hashCode() are based on requestId")
        void equalsAndHashCodeUseRequestId() {
            JoinRequest r1 = new JoinRequest("same-id", openRide, studentA, JoinRequest.Status.PENDING, 100L);
            JoinRequest r2 = new JoinRequest("same-id", openRide, studentB, JoinRequest.Status.DECLINED, 200L);
            JoinRequest r3 = new JoinRequest("other-id", openRide, studentA, JoinRequest.Status.PENDING, 100L);

            assertEquals(r1, r1);
            assertEquals(r1, r2);
            assertEquals(r1.hashCode(), r2.hashCode());
            assertNotEquals(r1, r3);
            assertNotEquals(r1, null);
            assertNotEquals(r1, "same-id");
        }

        @Test
        @DisplayName("toString() includes requestId, requester username, status, and timestamp")
        void toStringIncludesKeyFields() {
            JoinRequest req = new JoinRequest("req-42", openRide, studentA, JoinRequest.Status.PENDING, 999L);
            String text = req.toString();

            assertTrue(text.contains("req-42"));
            assertTrue(text.contains("student_a"));
            assertTrue(text.contains("PENDING"));
            assertTrue(text.contains("999"));
        }

        @Test
        @DisplayName("Concurrent acceptRequest calls for the last seat cannot oversell the ride")
        void concurrentAcceptancesDoNotOversellLastSeat() throws InterruptedException {
            Ride twoSeatRide = Ride.createRide(creator, pickup, destination, futureDeparture, 2);
            JoinRequest reqA = twoSeatRide.requestToJoin(studentA);
            JoinRequest reqB = twoSeatRide.requestToJoin(studentB);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger successes = new AtomicInteger(0);
            AtomicInteger failures = new AtomicInteger(0);

            Runnable acceptA = () -> {
                ready.countDown();
                try {
                    start.await();
                    reqA.acceptRequest(creator);
                    successes.incrementAndGet();
                } catch (IllegalStateException e) {
                    failures.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };

            Runnable acceptB = () -> {
                ready.countDown();
                try {
                    start.await();
                    reqB.acceptRequest(creator);
                    successes.incrementAndGet();
                } catch (IllegalStateException e) {
                    failures.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };

            pool.submit(acceptA);
            pool.submit(acceptB);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(1, successes.get());
            assertEquals(1, failures.get());
            assertEquals(0, twoSeatRide.getSeatsAvail());
            assertEquals(Ride.STATUS_FULL, twoSeatRide.getStatus());
            assertEquals(2, twoSeatRide.getRiders().size());
        }
    }
}
