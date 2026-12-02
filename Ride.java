import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * A carpool group on RideOn.
 *
 * Has-a User (creator), a list of User (riders), and a list of pending JoinRequests.
 * Every change to seats, riders, or status is synchronized, so two students can never
 * take the same last seat.
 *
 * NOTE: seatsAvail, pickup, destination, status, and departureTime are package-private
 * (and volatile) on purpose, because RideSearch reads them directly. Don't change them
 * from outside this class; use the methods below. RideSearch and Ride must stay in the
 * same package. pickup and destination are Coordinates (the class RideSearch already uses).
 */
public class Ride {

    // Status values from the detailed design (RideSearch compares status to "open")
    public static final String STATUS_OPEN = "open";
    public static final String STATUS_FULL = "full";
    public static final String STATUS_CANCELLED = "cancelled";

    public static final int MIN_PASSENGER_LIMIT = 2;
    public static final int MAX_PASSENGER_LIMIT = 6;

    // ---- fields read directly by RideSearch (package-private, volatile) ----
    volatile int seatsAvail;
    volatile Coordinate pickup;
    volatile Coordinate destination;
    volatile String status;
    volatile LocalDateTime departureTime;

    // ---- everything else is private ----
    private final String rideId;
    private final User creator;
    private final int passengerLimit;    // total people in the car, creator included
    private final Duration estimatedRideTime;  // optional, may be null
    private final List<User> riders;               // approved members, creator included
    private final List<JoinRequest> pendingRequests;

    // ---------- creation ----------

    /** Creates a new ride group. Rejects invalid input (see validate). */
    public static Ride createRide(User creator, Coordinate pickup, Coordinate destination,
                                  LocalDateTime departureTime, int passengerLimit) {
        return createRide(creator, pickup, destination, departureTime, passengerLimit, null);
    }

    /**
     * Same as above, with an estimated ride time (may be null).
     * Also records the new ride on the creator's User profile (User.addRide).
     */
    public static Ride createRide(User creator, Coordinate pickup, Coordinate destination,
                                  LocalDateTime departureTime, int passengerLimit,
                                  Duration estimatedRideTime) {
        validate(creator, pickup, destination, departureTime, passengerLimit, estimatedRideTime);
        Ride ride = new Ride(UUID.randomUUID().toString(), creator, pickup, destination,
                             departureTime, passengerLimit, estimatedRideTime);
        creator.addRide(ride);
        return ride;
    }

    private Ride(String rideId, User creator, Coordinate pickup, Coordinate destination,
                 LocalDateTime departureTime, int passengerLimit, Duration estimatedRideTime) {
        this.rideId = rideId;
        this.creator = creator;
        this.pickup = pickup;
        this.destination = destination;
        this.departureTime = departureTime;
        this.passengerLimit = passengerLimit;
        this.estimatedRideTime = estimatedRideTime;
        this.riders = new ArrayList<>();
        this.riders.add(creator);                 // creator takes the first seat
        this.seatsAvail = passengerLimit - 1;
        this.pendingRequests = new ArrayList<>();
        this.status = STATUS_OPEN;
    }

    /**
     * Rebuilds a ride that was saved earlier (used when the backend starts and loads the
     * Carpools and Carpool members tables). Unlike createRide, this keeps the saved rideId,
     * seats, status, and riders exactly as stored, and it allows a departure time in the past.
     *
     * Parameters line up with the database columns: rideId = Carpool Id, creator = Creator Id,
     * pickup = Start/Meetup location, destination = End location, departureTime = Start time,
     * estimatedRideTime = Estimated ride time, passengerLimit = Capacity,
     * seatsAvail = Seats available, status = Status, riders = Carpool members
     * (the creator must be in this list, in the order they joined).
     *
     * Throws IllegalArgumentException if the saved data doesn't make sense, for example
     * seats that don't match the riders, or a status of "full" with seats left. The loading
     * code should catch that, log the bad row, and keep loading the others.
     *
     * Pending requests are added afterward with restorePendingRequest, because a JoinRequest
     * needs the Ride to exist first.
     */
    public static Ride fromDatabase(String rideId, User creator, Coordinate pickup, Coordinate destination,
                                    LocalDateTime departureTime, int passengerLimit,
                                    Duration estimatedRideTime, int seatsAvail, String status,
                                    List<User> riders) {
        if (rideId == null || rideId.isBlank()) {
            throw new IllegalArgumentException("A saved ride needs a rideId.");
        }
        String where = "Saved ride " + rideId + ": ";
        if (creator == null) {
            throw new IllegalArgumentException(where + "missing creator.");
        }
        if (pickup == null || destination == null) {
            throw new IllegalArgumentException(where + "missing pickup or destination.");
        }
        if (departureTime == null) {
            throw new IllegalArgumentException(where + "missing departure time.");
        }
        if (passengerLimit < MIN_PASSENGER_LIMIT || passengerLimit > MAX_PASSENGER_LIMIT) {
            throw new IllegalArgumentException(where + "capacity must be between "
                    + MIN_PASSENGER_LIMIT + " and " + MAX_PASSENGER_LIMIT + ".");
        }
        if (estimatedRideTime != null && (estimatedRideTime.isNegative() || estimatedRideTime.isZero())) {
            throw new IllegalArgumentException(where + "estimated ride time must be positive.");
        }
        if (riders == null || riders.isEmpty()) {
            throw new IllegalArgumentException(where + "missing members.");
        }
        for (int i = 0; i < riders.size(); i++) {
            User u = riders.get(i);
            if (u == null) {
                throw new IllegalArgumentException(where + "a member is missing.");
            }
            if (riders.subList(0, i).contains(u)) {
                throw new IllegalArgumentException(where + "the same user is listed twice.");
            }
        }
        if (!riders.contains(creator)) {
            throw new IllegalArgumentException(where + "the creator must be one of the members.");
        }
        if (riders.size() > passengerLimit) {
            throw new IllegalArgumentException(where + "more members than capacity.");
        }
        String st = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
        if (!st.equals(STATUS_OPEN) && !st.equals(STATUS_FULL) && !st.equals(STATUS_CANCELLED)) {
            throw new IllegalArgumentException(where + "status must be open, full, or cancelled.");
        }
        if (seatsAvail < 0 || seatsAvail > passengerLimit - 1) {
            throw new IllegalArgumentException(where + "seats available is out of range.");
        }
        if (!st.equals(STATUS_CANCELLED)) {
            if (seatsAvail != passengerLimit - riders.size()) {
                throw new IllegalArgumentException(where + "seats available doesn't match the members.");
            }
            if (st.equals(STATUS_FULL) != (seatsAvail == 0)) {
                throw new IllegalArgumentException(where + "status doesn't match the seats available.");
            }
        }
        Ride ride = new Ride(rideId, creator, pickup, destination, departureTime,
                             passengerLimit, estimatedRideTime);
        ride.riders.clear();
        ride.riders.addAll(riders);
        ride.seatsAvail = seatsAvail;
        ride.status = st;
        return ride;
    }

    /**
     * Attaches a pending JoinRequest that was loaded from the database to a ride that was
     * rebuilt with fromDatabase. (New requests from students go through requestToJoin.)
     * Rejects a request from someone already in the ride, a second request from the same
     * student, and any request on a cancelled ride.
     */
    public synchronized void restorePendingRequest(JoinRequest request) {
        if (request == null || request.getRequester() == null) {
            throw new IllegalArgumentException("A saved request needs a requester.");
        }
        if (STATUS_CANCELLED.equals(status)) {
            throw new IllegalStateException("A cancelled ride has no pending requests.");
        }
        User requester = request.getRequester();
        if (riders.contains(requester)) {
            throw new IllegalStateException("That user is already in this ride.");
        }
        for (JoinRequest r : pendingRequests) {
            if (r.getRequester().equals(requester)) {
                throw new IllegalStateException("That user already has a pending request for this ride.");
            }
        }
        pendingRequests.add(request);
    }

    private static void validate(User creator, Coordinate pickup, Coordinate destination,
                                 LocalDateTime departureTime, int passengerLimit,
                                 Duration estimatedRideTime) {
        if (creator == null) {
            throw new IllegalArgumentException("A ride needs a creator.");
        }
        if (pickup == null || destination == null) {
            throw new IllegalArgumentException("Pickup and destination are required.");
        }
        if (departureTime == null || !departureTime.isAfter(LocalDateTime.now())) {
            throw new IllegalArgumentException("Invalid timeslot");
        }
        if (passengerLimit < MIN_PASSENGER_LIMIT || passengerLimit > MAX_PASSENGER_LIMIT) {
            throw new IllegalArgumentException("Passenger limit must be between "
                    + MIN_PASSENGER_LIMIT + " and " + MAX_PASSENGER_LIMIT + ".");
        }
        if (estimatedRideTime != null && (estimatedRideTime.isNegative() || estimatedRideTime.isZero())) {
            throw new IllegalArgumentException("Estimated ride time must be positive.");
        }
    }

    // ---------- core functions ----------

    /**
     * Cancels the ride (cancelRide() from the design) and clears pending requests.
     * Does not check who is asking, so use cancelRide(User) when a student pressed Cancel.
     * Returns the riders who should be notified (everyone except the creator), plus the
     * students with pending requests, so the notifications layer can message them.
     * Also removes the ride from every member's User profile (User.removeRide).
     * Returns an empty list if the ride was already cancelled.
     */
    public synchronized List<User> cancelRide() {
        if (STATUS_CANCELLED.equals(status)) {
            return Collections.emptyList();
        }
        List<User> toNotify = membersExceptCreator();
        for (JoinRequest r : pendingRequests) {
            if (!toNotify.contains(r.getRequester())) {
                toNotify.add(r.getRequester());
            }
        }
        status = STATUS_CANCELLED;
        pendingRequests.clear();
        for (User member : riders) {
            member.removeRide(this);
        }
        return toNotify;
    }

    /** Same as cancelRide(), but only the creator may cancel; anyone else gets a SecurityException. */
    public synchronized List<User> cancelRide(User requestedBy) {
        if (!creator.equals(requestedBy)) {
            throw new SecurityException("Only the creator can cancel this ride.");
        }
        return cancelRide();
    }

    /** Returns a readable summary of the ride (what the group-details pop-up shows). */
    public synchronized String getRideDetails() {
        StringBuilder sb = new StringBuilder();
        sb.append("Ride ").append(rideId).append('\n')
          .append("Status: ").append(status).append('\n')
          .append("Meetup (pickup): ").append(describe(pickup)).append('\n')
          .append("Destination: ").append(describe(destination)).append('\n')
          .append("Departure: ").append(departureTime).append('\n');
        if (estimatedRideTime != null) {
            sb.append("Estimated ride time: ").append(estimatedRideTime.toMinutes()).append(" min\n");
        }
        sb.append("Seats available: ").append(seatsAvail)
          .append(" of ").append(passengerLimit).append('\n')
          .append("Riders: ");
        for (int i = 0; i < riders.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(riders.get(i).getUsername());
        }
        return sb.toString();
    }

    /**
     * Removes a rider from this ride only. The creator cannot leave, only cancel.
     * Also removes the ride from the user's User profile (User.removeRide), so they can
     * request to join it again later.
     * Saving the change to the database and closing the user's chat connection are done
     * by the caller (canAccessChat returns false for them as soon as this returns).
     */
    public synchronized void leaveRide(User user) {
        if (creator.equals(user)) {
            throw new IllegalStateException("The creator can't leave; cancel the ride instead.");
        }
        if (!riders.remove(user)) {
            throw new IllegalStateException("User is not in this ride.");
        }
        user.removeRide(this);
        if (!STATUS_CANCELLED.equals(status)) {
            seatsAvail++;
            if (STATUS_FULL.equals(status)) {
                status = STATUS_OPEN;             // a seat opened up, so it's joinable again
            }
        }
    }

    /** Creates a pending join request and returns it. */
    public synchronized JoinRequest requestToJoin(User user) {
        if (!canRequestToJoin(user)) {
            if (isPastLocked()) {
                throw new IllegalStateException("This ride has already departed.");
            }
            if (!STATUS_OPEN.equals(status)) {
                throw new IllegalStateException("This ride is not open for requests.");
            }
            if (riders.contains(user)) {
                throw new IllegalStateException("You are already in this ride.");
            }
            throw new IllegalStateException("You already have a pending request for this ride.");
        }
        JoinRequest request = new JoinRequest(this, user);
        pendingRequests.add(request);
        return request;
    }

    // ---------- called by JoinRequest ----------

    /**
     * Adds a rider and takes a seat. Synchronized, so two accepts racing for the
     * last seat result in exactly one success. Marks the ride full at zero seats.
     * Also clears the new rider's own pending request.
     * Returns false (and changes nothing) if the ride can't take the user.
     */
    public synchronized boolean addRider(User user) {
        if (!STATUS_OPEN.equals(status) || isPastLocked() || seatsAvail <= 0 || riders.contains(user)) {
            return false;
        }
        riders.add(user);
        seatsAvail--;
        pendingRequests.removeIf(r -> r.getRequester().equals(user));   // their request is resolved
        if (seatsAvail == 0) {
            status = STATUS_FULL;
        }
        return true;
    }

    /** Removes a request from the pending list once it's accepted, declined, or withdrawn. */
    public synchronized void removePendingRequest(JoinRequest request) {
        pendingRequests.remove(request);
    }

    // ---------- edits (creator only, for the Edit button) ----------

    /**
     * Edits the pickup, destination, and departure time. The passenger limit is fixed
     * because changing it would break seat counts.
     * Returns the riders to notify that the carpool changed (everyone except the creator).
     */
    public synchronized List<User> editRide(User requestedBy, Coordinate newPickup,
                                            Coordinate newDestination, LocalDateTime newDepartureTime) {
        if (!creator.equals(requestedBy)) {
            throw new SecurityException("Only the creator can edit this ride.");
        }
        if (STATUS_CANCELLED.equals(status)) {
            throw new IllegalStateException("Cancelled rides can't be edited.");
        }
        validate(creator, newPickup, newDestination, newDepartureTime, passengerLimit, estimatedRideTime);
        this.pickup = newPickup;
        this.destination = newDestination;
        this.departureTime = newDepartureTime;
        return membersExceptCreator();
    }

    // ---------- map helpers ----------

    /** True if the departure time has passed. */
    public synchronized boolean isPast() {
        return isPastLocked();
    }

    /** Map page rule: only open, upcoming carpools are shown (not full, cancelled, or past). */
    public synchronized boolean isVisibleOnMap() {
        return STATUS_OPEN.equals(status) && !isPastLocked();
    }

    /**
     * Group-details pop-up rule: the Request to Join button is hidden if the user is already
     * in the carpool or already requested, and the ride must be open and upcoming.
     */
    public synchronized boolean canRequestToJoin(User user) {
        if (!STATUS_OPEN.equals(status) || isPastLocked() || riders.contains(user)) {
            return false;
        }
        for (JoinRequest r : pendingRequests) {
            if (r.getRequester().equals(user)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Filter panel rule for date, time, and seats. Any argument may be null to skip that filter.
     * date: ride must depart on this date. earliestTime: ride must depart at or after it.
     * minSeats: ride must have at least this many seats left.
     * (Pickup/destination filtering is RideSearch's job.)
     */
    public synchronized boolean matchesFilters(LocalDate date, LocalTime earliestTime, Integer minSeats) {
        if (date != null && !departureTime.toLocalDate().equals(date)) {
            return false;
        }
        if (earliestTime != null && departureTime.toLocalTime().isBefore(earliestTime)) {
            return false;
        }
        if (minSeats != null && seatsAvail < minSeats) {
            return false;
        }
        return true;
    }

    // ---------- chat access ----------

    /** Only approved members of a non-cancelled ride may use its chat. */
    public synchronized boolean canAccessChat(User user) {
        return !STATUS_CANCELLED.equals(status) && riders.contains(user);
    }

    // ---------- getters ----------

    public String getRideId()                { return rideId; }
    public User getCreator()                 { return creator; }
    public int getPassengerLimit()           { return passengerLimit; }
    public int getSeatsAvail()               { return seatsAvail; }
    public String getStatus()                { return status; }
    public LocalDateTime getDepartureTime()  { return departureTime; }
    public Coordinate getPickup()            { return pickup; }
    public Coordinate getDestination()       { return destination; }
    public Duration getEstimatedRideTime()   { return estimatedRideTime; }
    public synchronized boolean isMember(User user) { return riders.contains(user); }

    public synchronized List<User> getRiders() {
        return Collections.unmodifiableList(new ArrayList<>(riders));
    }
    public synchronized List<JoinRequest> getPendingRequests() {
        return Collections.unmodifiableList(new ArrayList<>(pendingRequests));
    }

    // ---------- internal ----------

    private boolean isPastLocked() {
        return !departureTime.isAfter(LocalDateTime.now());
    }

    private List<User> membersExceptCreator() {
        List<User> others = new ArrayList<>(riders);
        others.remove(creator);
        return others;
    }

    private static String describe(Coordinate c) {
        return c == null ? "unknown" : c.latitude + ", " + c.longitude;
    }
}