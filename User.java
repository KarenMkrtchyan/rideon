import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Represents a student account in the carpool app.
 *
 * Responsibilities:
 *  - Store and protect the account's identity and credentials (password is hashed + salted)
 *  - Represent a student as a unique, identifiable account (unique userID, username, email)
 *  - Track authentication status (logged in / out, failed attempts, temporary lockout)
 *  - Provide the contact email for notifications
 *
 * Thread safety: the server is multithreaded, so all methods that read or change
 * session state are synchronized on the User instance, and the uniqueness registry
 * is guarded by a shared static lock.
 */
public class User implements Serializable {

    private static final long serialVersionUID = 1L;

    // ---------- Constants ----------
    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final long LOCKOUT_DURATION_MS = 5 * 60 * 1000; // 5 minutes
    private static final int MIN_PASSWORD_LENGTH = 8;

    private static final String HASH_ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final int HASH_ITERATIONS = 210000;
    private static final int HASH_KEY_LENGTH_BITS = 256;
    private static final int SALT_LENGTH_BYTES = 16;

    // ---------- Uniqueness registry (shared across all users) ----------
    // Mirrors the UNIQUE constraints that should also exist on the users table in the database.
    private static final Object REGISTRY_LOCK = new Object();
    private static final Set<String> TAKEN_USERNAMES = new HashSet<>();
    private static final Set<String> TAKEN_EMAILS = new HashSet<>();

    // ---------- Identity & credentials ----------
    private final String userID;
    private final String username;
    private final String email;
    // transient: never included when a User is sent over a socket (e.g. as a Message sender)
    // or turned into JSON by Gson. Save them to the database through the getters instead.
    private final transient String passwordHash;   // never the plain-text password
    private final transient String passwordSalt;

    // ---------- Authentication state ----------
    private boolean isLoggedIn;
    private int failedLoginAttempts;
    private long lockoutUntil;           // epoch millis; 0 means not locked

    // ---------- Composition ----------
    private final List<JoinRequest> joinRequests;   // requests this user has sent
    private final List<Ride> rides;                 // ride groups this user is in (as creator or rider)

    // =====================================================================
    // Construction
    // =====================================================================

    /**
     * Creates a brand-new account (registration).
     * Rejects the account if the username or email is already in use.
     *
     * @throws IllegalArgumentException if any field is invalid or a duplicate
     */
    public User(String username, String email, String password) {
        validateUsername(username);
        validateEmail(email);
        validatePassword(password);

        String normalizedUsername = username.trim();
        String normalizedEmail = email.trim().toLowerCase();

        reserveIdentity(normalizedUsername, normalizedEmail);

        this.userID = UUID.randomUUID().toString();
        this.username = normalizedUsername;
        this.email = normalizedEmail;
        this.passwordSalt = generateSalt();
        this.passwordHash = hashPassword(password, this.passwordSalt);

        this.isLoggedIn = false;
        this.failedLoginAttempts = 0;
        this.lockoutUntil = 0;
        this.joinRequests = new ArrayList<>();
        this.rides = new ArrayList<>();
    }

    /**
     * Rebuilds an existing account from stored data (e.g. a row loaded from the database).
     * The hash and salt come straight from storage; no plain-text password is involved.
     * The user always starts logged out.
     *
     * @throws IllegalArgumentException if the username or email is already loaded
     */
    public User(String userID, String username, String email, String passwordHash, String passwordSalt) {
        if (userID == null || userID.isBlank()) {
            throw new IllegalArgumentException("User ID is required.");
        }
        if (passwordHash == null || passwordHash.isBlank() || passwordSalt == null || passwordSalt.isBlank()) {
            throw new IllegalArgumentException("Stored password hash and salt are required.");
        }
        validateUsername(username);
        validateEmail(email);

        String normalizedUsername = username.trim();
        String normalizedEmail = email.trim().toLowerCase();

        reserveIdentity(normalizedUsername, normalizedEmail);

        this.userID = userID;
        this.username = normalizedUsername;
        this.email = normalizedEmail;
        this.passwordHash = passwordHash;
        this.passwordSalt = passwordSalt;

        this.isLoggedIn = false;
        this.failedLoginAttempts = 0;
        this.lockoutUntil = 0;
        this.joinRequests = new ArrayList<>();
        this.rides = new ArrayList<>();
    }

    // =====================================================================
    // Core functions
    // =====================================================================

    /**
     * Checks the email and password against the stored credentials.
     * On a match the user is marked logged in and the failed-attempt counter resets.
     * On a mismatch the attempt is rejected and counted; after MAX_FAILED_ATTEMPTS
     * the account is locked for LOCKOUT_DURATION_MS.
     * Does not change any of the user's account data.
     *
     * @return true if login succeeded, false if rejected (bad credentials or locked)
     */
    public synchronized boolean Login(String email, String password) {
        if (isLockedOut()) {
            return false;
        }
        if (email == null || password == null) {
            recordFailedAttempt();
            return false;
        }

        boolean emailMatches = this.email.equals(email.trim().toLowerCase());
        String inputHash = hashPassword(password, this.passwordSalt);
        boolean passwordMatches = MessageDigest.isEqual(
                inputHash.getBytes(StandardCharsets.UTF_8),
                this.passwordHash.getBytes(StandardCharsets.UTF_8));

        if (emailMatches && passwordMatches) {
            this.isLoggedIn = true;
            this.failedLoginAttempts = 0;
            this.lockoutUntil = 0;
            return true;
        }

        recordFailedAttempt();
        return false;
    }

    /**
     * Ends the active session. The user is treated as logged out and must log in
     * again before taking any further action. Does not change the user's account data.
     */
    public synchronized void Logout() {
        this.isLoggedIn = false;
    }

    // =====================================================================
    // Authentication helpers for other classes
    // =====================================================================

    public synchronized boolean isLoggedIn() {
        return this.isLoggedIn;
    }

    /**
     * Guard for every other action in the app. Call this at the start of any
     * method that requires an authenticated user (create ride, request to join, etc.).
     *
     * @throws IllegalStateException if the user is not logged in
     */
    public synchronized void requireLoggedIn() {
        if (!this.isLoggedIn) {
            throw new IllegalStateException("User must be logged in to perform this action.");
        }
    }

    /** @return true if the account is currently locked from too many failed logins */
    public synchronized boolean isLockedOut() {
        if (this.lockoutUntil == 0) {
            return false;
        }
        if (System.currentTimeMillis() >= this.lockoutUntil) {
            // Lock has expired; give the user a fresh set of attempts.
            this.lockoutUntil = 0;
            this.failedLoginAttempts = 0;
            return false;
        }
        return true;
    }

    /** @return milliseconds left on the lockout, or 0 if not locked */
    public synchronized long getLockoutRemainingMs() {
        if (!isLockedOut()) {
            return 0;
        }
        return this.lockoutUntil - System.currentTimeMillis();
    }

    public synchronized int getFailedLoginAttempts() {
        return this.failedLoginAttempts;
    }

    // =====================================================================
    // Getters (identity is read-only after creation)
    // =====================================================================

    public String getUserID() {
        return this.userID;
    }

    public String getUsername() {
        return this.username;
    }

    /** Contact email used for notifications. */
    public String getEmail() {
        return this.email;
    }

    /** For persisting to the database only. Never send this to the client. */
    public String getPasswordHash() {
        return this.passwordHash;
    }

    /** For persisting to the database only. Never send this to the client. */
    public String getPasswordSalt() {
        return this.passwordSalt;
    }

    // =====================================================================
    // Composition: join requests and ride groups
    //
    // These don't call requireLoggedIn() because another user can trigger them
    // (e.g. a ride creator accepts a request while the requester is offline).
    // Ride and JoinRequest should check that the *acting* user is logged in.
    // =====================================================================

    /** @return a read-only snapshot of the join requests this user has sent */
    public synchronized List<JoinRequest> getJoinRequests() {
        return Collections.unmodifiableList(new ArrayList<>(this.joinRequests));
    }

    /** Called by Ride.requestToJoin() after it creates the JoinRequest. */
    public synchronized void addJoinRequest(JoinRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Join request cannot be null.");
        }
        if (!this.joinRequests.contains(request)) {
            this.joinRequests.add(request);
        }
    }

    public synchronized boolean removeJoinRequest(JoinRequest request) {
        return this.joinRequests.remove(request);
    }

    /** @return a read-only snapshot of the ride groups this user belongs to */
    public synchronized List<Ride> getRides() {
        return Collections.unmodifiableList(new ArrayList<>(this.rides));
    }

    /** Called by Ride.createRide() for the creator and JoinRequest.acceptRequest() for the rider. */
    public synchronized void addRide(Ride ride) {
        if (ride == null) {
            throw new IllegalArgumentException("Ride cannot be null.");
        }
        if (!this.rides.contains(ride)) {
            this.rides.add(ride);
        }
    }

    /** Called by Ride.leaveRide() and Ride.cancelRide(). */
    public synchronized boolean removeRide(Ride ride) {
        return this.rides.remove(ride);
    }

    public synchronized boolean isInRide(Ride ride) {
        return this.rides.contains(ride);
    }

    // =====================================================================
    // Account removal
    // =====================================================================

    /**
     * Frees this user's username and email so they can be used again.
     * Call when the account is deleted.
     */
    public void releaseIdentity() {
        synchronized (REGISTRY_LOCK) {
            TAKEN_USERNAMES.remove(this.username.toLowerCase());
            TAKEN_EMAILS.remove(this.email);
        }
    }

    /** @return true if the username is already in use (case-insensitive) */
    public static boolean isUsernameTaken(String username) {
        if (username == null) {
            return false;
        }
        synchronized (REGISTRY_LOCK) {
            return TAKEN_USERNAMES.contains(username.trim().toLowerCase());
        }
    }

    /** @return true if the email is already in use (case-insensitive) */
    public static boolean isEmailTaken(String email) {
        if (email == null) {
            return false;
        }
        synchronized (REGISTRY_LOCK) {
            return TAKEN_EMAILS.contains(email.trim().toLowerCase());
        }
    }

    // =====================================================================
    // Identity: users are equal if they share a userID
    // =====================================================================

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof User)) {
            return false;
        }
        User otherUser = (User) other;
        return this.userID.equals(otherUser.userID);
    }

    @Override
    public int hashCode() {
        return this.userID.hashCode();
    }

    @Override
    public String toString() {
        // Deliberately leaves out the password hash and salt.
        return "User{userID=" + this.userID + ", username=" + this.username + ", email=" + this.email + "}";
    }

    // =====================================================================
    // Private helpers
    // =====================================================================

    private void recordFailedAttempt() {
        this.failedLoginAttempts++;
        if (this.failedLoginAttempts >= MAX_FAILED_ATTEMPTS) {
            this.lockoutUntil = System.currentTimeMillis() + LOCKOUT_DURATION_MS;
        }
    }

    /** Atomically claims both the username and email, or rejects the account. */
    private static void reserveIdentity(String username, String email) {
        String usernameKey = username.toLowerCase();
        synchronized (REGISTRY_LOCK) {
            if (TAKEN_USERNAMES.contains(usernameKey)) {
                throw new IllegalArgumentException("Username is already taken.");
            }
            if (TAKEN_EMAILS.contains(email)) {
                throw new IllegalArgumentException("Email is already registered.");
            }
            TAKEN_USERNAMES.add(usernameKey);
            TAKEN_EMAILS.add(email);
        }
    }

    private static void validateUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Username is required.");
        }
    }

    private static void validateEmail(String email) {
        if (email == null || !email.trim().matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw new IllegalArgumentException("A valid email is required.");
        }
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException(
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
    }

    private static String generateSalt() {
        byte[] salt = new byte[SALT_LENGTH_BYTES];
        new SecureRandom().nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt);
    }

    private static String hashPassword(String password, String saltBase64) {
        byte[] salt = Base64.getDecoder().decode(saltBase64);
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, HASH_ITERATIONS, HASH_KEY_LENGTH_BITS);
        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance(HASH_ALGORITHM);
            byte[] hash = factory.generateSecret(spec).getEncoded();
            return Base64.getEncoder().encodeToString(hash);
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            throw new IllegalStateException("Password hashing failed.", e);
        } finally {
            spec.clearPassword();
        }
    }
}
