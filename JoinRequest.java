import java.io.Serializable;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Represents one student's request to join a carpool ride and manages the
 * request's lifecycle through a state machine.
 *
 * State machine:
 *   PENDING -> ACCEPTED  (carpool creator only, when ride is open, upcoming, and has seats)
 *   PENDING -> DECLINED  (carpool creator only, or automatically if the ride is cancelled)
 *   PENDING -> WITHDRAWN (requesting student, or automatically when the student is
 *                         accepted into another carpool)
 *
 * Thread safety: state transitions synchronize on the associated Ride first
 * (then on this JoinRequest) so concurrent acceptances for the same Ride
 * cannot oversell the last available seat. Accepts for the same student
 * are also serialized (per-student lock), so a student can't be accepted into
 * two carpools at the same time.
 */
public class JoinRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    public enum Status {
        PENDING,
        ACCEPTED,
        DECLINED,
        WITHDRAWN
    }

    // ---------- Identity & composition ----------
    private final String requestId;
    private final Ride ride;
    private final User requester;
    private final long createdAtTimestamp;

    // One lock per student (by user ID, so separately loaded User objects share it)
    private static final ConcurrentHashMap<String, Object> ACCEPT_LOCKS = new ConcurrentHashMap<>();

    private static Object acceptLockFor(User user) {
        return ACCEPT_LOCKS.computeIfAbsent(user.getUserID(), id -> new Object());
    }

    // ---------- State ----------
    private Status status;

    // =====================================================================
    // Construction
    // =====================================================================

    /**
     * Creates a new join request in the PENDING state and registers it on the
     * requester's User profile.
     *
     * @param ride      the target carpool ride
     * @param requester the student requesting to join (must be logged in)
     * @throws IllegalArgumentException if ride or requester is null, or if the
     *                                  requester is already in or owns the ride
     * @throws IllegalStateException    if requester is not logged in, the ride is
     *                                  not open, is full, has already departed, or
     *                                  the user already has a pending request for this ride
     */
    public JoinRequest(Ride ride, User requester) {
        if (ride == null) {
            throw new IllegalArgumentException("Ride cannot be null.");
        }
        if (requester == null) {
            throw new IllegalArgumentException("Requester cannot be null.");
        }
        requester.requireLoggedIn();

        if (requester.equals(ride.getCreator())) {
            throw new IllegalArgumentException("Ride creator cannot request to join their own ride.");
        }
        if (requester.isInRide(ride) || ride.isMember(requester)) {
            throw new IllegalArgumentException("User is already a member of this ride.");
        }
        if (!Ride.STATUS_OPEN.equals(ride.getStatus())) {
            throw new IllegalStateException("Cannot request to join: carpool is not open.");
        }
        if (ride.getSeatsAvail() <= 0) {
            throw new IllegalStateException("Cannot request to join: carpool has reached full capacity.");
        }
        if (ride.isPast()) {
            throw new IllegalStateException("Cannot request to join: carpool has already departed.");
        }
        for (JoinRequest existing : requester.getJoinRequests()) {
            if (existing.getRide().getRideId().equals(ride.getRideId())
                    && existing.getStatus() == Status.PENDING) {
                throw new IllegalStateException("User already has a pending request for this ride.");
            }
        }

        this.requestId = UUID.randomUUID().toString();
        this.ride = ride;
        this.requester = requester;
        this.status = Status.PENDING;
        this.createdAtTimestamp = System.currentTimeMillis();

        requester.addJoinRequest(this);
    }

    /**
     * Rebuilds an existing join request from stored database data.
     *
     * @throws IllegalArgumentException if any required field is missing or invalid
     */
    public JoinRequest(String requestId, Ride ride, User requester, Status status, long createdAtTimestamp) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("Request ID is required.");
        }
        if (ride == null) {
            throw new IllegalArgumentException("Ride cannot be null.");
        }
        if (requester == null) {
            throw new IllegalArgumentException("Requester cannot be null.");
        }
        if (status == null) {
            throw new IllegalArgumentException("Status cannot be null.");
        }

        this.requestId = requestId;
        this.ride = ride;
        this.requester = requester;
        this.status = status;
        this.createdAtTimestamp = createdAtTimestamp;
    }

    // =====================================================================
    // Core state machine functions
    // =====================================================================

    /**
     * Accepts a pending join request, updates its status to ACCEPTED, adds the
     * requester to the ride, and records the ride on the requester's User profile.
     *
     * @param actingUser the user attempting to accept (must be logged in and the ride creator)
     * @throws IllegalArgumentException if actingUser is null
     * @throws IllegalStateException    if actingUser is not logged in, the request is not
     *                                  PENDING, or the ride is cancelled, past departure, or full
     * @throws SecurityException        if actingUser is not the carpool creator
     */
    public void acceptRequest(User actingUser) {
        if (actingUser == null) {
            throw new IllegalArgumentException("Acting user cannot be null.");
        }

        // Serialize accepts for the same student so two creators can't accept them
        // at once (white box test 5). This lock is only ever taken here, before any
        // ride lock, so the existing ride -> request -> user lock order still holds.
        synchronized (acceptLockFor(this.requester)) {
            synchronized (this.ride) {
                synchronized (this) {
                    actingUser.requireLoggedIn();
                    requirePending();
                    requireCreator(actingUser, "accept");

                    if (!Ride.STATUS_OPEN.equals(this.ride.getStatus())) {
                        throw new IllegalStateException("Cannot accept request: carpool is no longer open.");
                    }
                    if (this.ride.isPast()) {
                        throw new IllegalStateException("Cannot accept request: carpool has already departed.");
                    }
                    if (this.ride.getSeatsAvail() <= 0) {
                        throw new IllegalStateException("Cannot accept request: carpool has reached full capacity.");
                    }

                    if (!this.ride.addRider(this.requester)) {
                        throw new IllegalStateException("Cannot accept request: unable to add rider to carpool.");
                    }

                    this.status = Status.ACCEPTED;
                    this.ride.removePendingRequest(this);
                    this.requester.addRide(this.ride);
                }
            }

            // Requirements: once approved for one carpool, the student's other
            // requests are withdrawn. Done after releasing this ride's lock so we
            // never hold two ride locks at once.
            for (JoinRequest other : this.requester.getJoinRequests()) {
                if (other != this) {
                    other.withdrawAutomatically();
                }
            }
        }
    }

    /**
     * Declines a pending join request, updates its status to DECLINED, and
     * removes it from the ride's pending requests list.
     *
     * @param actingUser the user attempting to decline (must be logged in and the ride creator)
     * @throws IllegalArgumentException if actingUser is null
     * @throws IllegalStateException    if actingUser is not logged in or the request is not PENDING
     * @throws SecurityException        if actingUser is not the carpool creator
     */
    public void declineRequest(User actingUser) {
        if (actingUser == null) {
            throw new IllegalArgumentException("Acting user cannot be null.");
        }

        synchronized (this.ride) {
            synchronized (this) {
                actingUser.requireLoggedIn();
                requirePending();
                requireCreator(actingUser, "decline");

                this.status = Status.DECLINED;
                this.ride.removePendingRequest(this);
            }
        }
    }

    /**
     * Withdraws a pending join request, updates its status to WITHDRAWN, and
     * removes it from the ride's pending requests list.
     *
     * @param actingUser the user attempting to withdraw (must be logged in and the requester)
     * @throws IllegalArgumentException if actingUser is null
     * @throws IllegalStateException    if actingUser is not logged in or the request is not PENDING
     * @throws SecurityException        if actingUser is not the student who sent the request
     */
    public void withdraw(User actingUser) {
        if (actingUser == null) {
            throw new IllegalArgumentException("Acting user cannot be null.");
        }

        synchronized (this.ride) {
            synchronized (this) {
                actingUser.requireLoggedIn();
                requirePending();
                if (!actingUser.equals(this.requester)) {
                    throw new SecurityException("Only the student who sent the request can withdraw it.");
                }

                this.status = Status.WITHDRAWN;
                this.ride.removePendingRequest(this);
                this.requester.removeJoinRequest(this);
            }
        }
    }

    /** Withdraws this request because the student was accepted into another carpool. */
    private void withdrawAutomatically() {
        synchronized (this.ride) {
            synchronized (this) {
                syncStatusWithRide();
                if (this.status != Status.PENDING) {
                    return;
                }
                this.status = Status.WITHDRAWN;
                this.ride.removePendingRequest(this);
                this.requester.removeJoinRequest(this);
            }
        }
    }

    // =====================================================================
    // Getters
    // =====================================================================

    public String getRequestId() {
        return this.requestId;
    }

    public Ride getRide() {
        return this.ride;
    }

    public User getRequester() {
        return this.requester;
    }

    public Status getStatus() {
        synchronized (this) {
            syncStatusWithRide();
            return this.status;
        }
    }

    public long getCreatedAtTimestamp() {
        return this.createdAtTimestamp;
    }

    // =====================================================================
    // Identity: requests are equal if they share a requestId
    // =====================================================================

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof JoinRequest)) {
            return false;
        }
        JoinRequest otherRequest = (JoinRequest) other;
        return this.requestId.equals(otherRequest.requestId);
    }

    @Override
    public int hashCode() {
        return this.requestId.hashCode();
    }

    @Override
    public String toString() {
        return "JoinRequest{requestId=" + this.requestId
                + ", requester=" + this.requester.getUsername()
                + ", status=" + getStatus()
                + ", createdAtTimestamp=" + this.createdAtTimestamp + "}";
    }

    // =====================================================================
    // Private helpers
    // =====================================================================

    private void syncStatusWithRide() {
        if (this.status == Status.PENDING && Ride.STATUS_CANCELLED.equals(this.ride.getStatus())) {
            this.status = Status.DECLINED;
        }
    }

    private void requirePending() {
        syncStatusWithRide();
        if (this.status != Status.PENDING) {
            throw new IllegalStateException(
                    "Only a PENDING request can be modified (current status: " + this.status + ").");
        }
    }

    private void requireCreator(User actingUser, String action) {
        if (!actingUser.equals(this.ride.getCreator())) {
            throw new SecurityException("Only the carpool creator can " + action + " a request.");
        }
    }
}
