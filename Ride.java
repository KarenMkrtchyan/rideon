import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * A carpool group on RideOn.
 *
 * Has-a User (creator), a list of User (riders), and a list of pending JoinRequests.
 * Seat changes are synchronized so two students can never take the same last seat.
 */
public class Ride {

    public enum Status { OPEN, FULL, CANCELLED }

    public static final int MIN_PASSENGER_LIMIT = 2;
    public static final int MAX_PASSENGER_LIMIT = 6;

    private final String rideId;
    private final User creator;
    private final int passengerLimit;   // total people in the car, creator included
    private int seatsAvail;
    private String pickup;
    private String destination;
    private LocalDateTime departureTime;
    private Status status;
    private final List<User> riders;               // approved members, creator included
    private final List<JoinRequest> pendingRequests;

    // ---------- creation ----------

    /** Creates a new ride group. Rejects invalid input (see validate). */
    public static Ride createRide(User creator, String pickup, String destination,
                                  LocalDateTime departureTime, int passengerLimit) {
        validate(creator, pickup, destination, departureTime, passengerLimit);
        return new Ride(UUID.randomUUID().toString(), creator, pickup, destination,
                        departureTime, passengerLimit);
    }

    private Ride(String rideId, User creator, String pickup, String destination,
                 LocalDateTime departureTime, int passengerLimit) {
        this.rideId = rideId;
        this.creator = creator;
        this.pickup = pickup;
        this.destination = destination;
        this.departureTime = departureTime;
        this.passengerLimit = passengerLimit;
        this.riders = new ArrayList<>();
        this.riders.add(creator);                 // creator takes the first seat
        this.seatsAvail = passengerLimit - 1;
        this.pendingRequests = new ArrayList<>();
        this.status = Status.OPEN;
    }

    private static void validate(User creator, String pickup, String destination,
                                 LocalDateTime departureTime, int passengerLimit) {
        if (creator == null) {
            throw new IllegalArgumentException("A ride needs a creator.");
        }
        if (pickup == null || pickup.isBlank() || destination == null || destination.isBlank()) {
            throw new IllegalArgumentException("Pickup and destination are required.");
        }
        if (departureTime == null || !departureTime.isAfter(LocalDateTime.now())) {
            throw new IllegalArgumentException("Invalid timeslot");
        }
        if (passengerLimit < MIN_PASSENGER_LIMIT || passengerLimit > MAX_PASSENGER_LIMIT) {
            throw new IllegalArgumentException("Passenger limit must be between "
                    + MIN_PASSENGER_LIMIT + " and " + MAX_PASSENGER_LIMIT + ".");
        }
    }

    // ---------- core functions ----------

    /** Cancels the ride. Pending requests are cleared; caller should notify members. */
    public synchronized void cancelRide(User requestedBy) {
        if (!creator.equals(requestedBy)) {
            throw new SecurityException("Only the creator can cancel this ride.");
        }
        if (status == Status.CANCELLED) {
            return;
        }
        status = Status.CANCELLED;
        pendingRequests.clear();
    }

    /** Returns a readable summary of the ride (what the group-details pop-up shows). */
    public synchronized String getRideDetails() {
        StringBuilder sb = new StringBuilder();
        sb.append("Ride ").append(rideId).append('\n')
          .append("Status: ").append(status).append('\n')
          .append("Pickup: ").append(pickup).append('\n')
          .append("Destination: ").append(destination).append('\n')
          .append("Departure: ").append(departureTime).append('\n')
          .append("Seats available: ").append(seatsAvail)
          .append(" of ").append(passengerLimit).append('\n')
          .append("Riders: ");
        for (int i = 0; i < riders.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(riders.get(i).getUsername());
        }
        return sb.toString();
    }

    /** Removes a rider from the group. The creator cannot leave, only cancel. */
    public synchronized void leaveRide(User user) {
        if (creator.equals(user)) {
            throw new IllegalStateException("The creator can't leave; cancel the ride instead.");
        }
        if (!riders.remove(user)) {
            throw new IllegalStateException("User is not in this ride.");
        }
        seatsAvail++;
        if (status == Status.FULL) {
            status = Status.OPEN;                 // a seat opened up, so it's joinable again
        }
        // TODO (User/DB teammate): remove this ride from the user's list of rides.
    }

    /** Creates a pending join request and returns it. */
    public synchronized JoinRequest requestToJoin(User user) {
        if (status != Status.OPEN) {
            throw new IllegalStateException("This ride is not open for requests.");
        }
        if (riders.contains(user)) {
            throw new IllegalStateException("You are already in this ride.");
        }
        for (JoinRequest r : pendingRequests) {
            if (r.getRequester().equals(user)) {
                throw new IllegalStateException("You already have a pending request for this ride.");
            }
        }
        JoinRequest request = new JoinRequest(this, user);
        pendingRequests.add(request);
        return request;
    }

    // ---------- called by JoinRequest ----------

    /**
     * Adds a rider and takes a seat. Synchronized, so two accepts racing for the
     * last seat result in exactly one success. Marks the ride FULL at zero seats.
     * Returns false (and changes nothing) if the ride can't take the user.
     */
    public synchronized boolean addRider(User user) {
        if (status != Status.OPEN || seatsAvail <= 0 || riders.contains(user)) {
            return false;
        }
        riders.add(user);
        seatsAvail--;
        if (seatsAvail == 0) {
            status = Status.FULL;
        }
        return true;
    }

    /** Removes a request from the pending list once it's accepted, declined, or withdrawn. */
    public synchronized void removePendingRequest(JoinRequest request) {
        pendingRequests.remove(request);
    }

    // ---------- edits (creator only, for the Edit button) ----------

    public synchronized void editRide(User requestedBy, String newPickup, String newDestination,
                                      LocalDateTime newDepartureTime) {
        if (!creator.equals(requestedBy)) {
            throw new SecurityException("Only the creator can edit this ride.");
        }
        if (status == Status.CANCELLED) {
            throw new IllegalStateException("Cancelled rides can't be edited.");
        }
        validate(creator, newPickup, newDestination, newDepartureTime, passengerLimit);
        this.pickup = newPickup;
        this.destination = newDestination;
        this.departureTime = newDepartureTime;
    }

    // ---------- getters ----------

    public String getRideId()                { return rideId; }
    public User getCreator()                 { return creator; }
    public int getPassengerLimit()           { return passengerLimit; }
    public synchronized int getSeatsAvail()  { return seatsAvail; }
    public synchronized String getPickup()   { return pickup; }
    public synchronized String getDestination() { return destination; }
    public synchronized LocalDateTime getDepartureTime() { return departureTime; }
    public synchronized Status getStatus()   { return status; }
    public synchronized boolean isMember(User user) { return riders.contains(user); }

    public synchronized List<User> getRiders() {
        return Collections.unmodifiableList(new ArrayList<>(riders));
    }
    public synchronized List<JoinRequest> getPendingRequests() {
        return Collections.unmodifiableList(new ArrayList<>(pendingRequests));
    }
}
