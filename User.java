import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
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
 * Storage: accounts live in the Supabase Postgres "users" table (see users_table.sql).
 * The database is the source of truth for uniqueness and for failed-login / lockout
 * state, so it stays correct across server restarts and across multiple User objects
 * for the same account. Whether a user is logged in is session state and is kept
 * only in memory (store the User object in the HttpSession after a successful login()).
 *
 * Getting a User:
 *  - User.register(username, email, password)   create a new account
 *  - User.findByEmail(email)                    load an account (e.g. on the login page)
 *  - User.findByID(userID)                      load an account by its ID
 *
 * Connection settings come from environment variables so no passwords end up in git:
 *  SUPABASE_DB_URL       e.g. jdbc:postgresql://<host>:5432/postgres?sslmode=require
 *  SUPABASE_DB_USER      e.g. postgres (or the pooler user Supabase shows you)
 *  SUPABASE_DB_PASSWORD  your database password
 * Requires the PostgreSQL JDBC driver (org.postgresql:postgresql) on the classpath.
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

    private static final String DB_URL_ENV = "SUPABASE_DB_URL";
    private static final String DB_USER_ENV = "SUPABASE_DB_USER";
    private static final String DB_PASSWORD_ENV = "SUPABASE_DB_PASSWORD";
    private static final String UNIQUE_VIOLATION_STATE = "23505";

    private static final String SELECT_COLUMNS =
            "select user_id, username, email, password_hash, password_salt, "
                    + "failed_login_attempts, lockout_until from users ";

    // ---------- Identity & credentials ----------
    private final String userID;
    private final String username;
    private static final String SCHOOL_EMAIL_DOMAIN = "@usc.edu";

    private final String email;
    // transient: never included when a User is sent over a socket (e.g. as a Message sender)
    // or turned into JSON by Gson.
    private final transient String passwordHash;   // never the plain-text password
    private final transient String passwordSalt;

    // ---------- Authentication state ----------
    private boolean isLoggedIn;                    // session only, not stored in the database
    private int failedLoginAttempts;               // mirrored from the database
    private long lockoutUntil;                     // epoch millis; 0 means not locked

    // ---------- Composition ----------
    private final List<JoinRequest> joinRequests;   // requests this user has sent
    private final List<Ride> rides;                 // ride groups this user is in (as creator or rider)

    // =====================================================================
    // Construction (private: use register() or findByEmail() / findByID())
    // =====================================================================

    private User(String userID, String username, String email, String passwordHash,
                 String passwordSalt, int failedLoginAttempts, long lockoutUntil) {
        this.userID = userID;
        this.username = username;
        this.email = email;
        this.passwordHash = passwordHash;
        this.passwordSalt = passwordSalt;
        this.isLoggedIn = false;                   // users are logged out by default
        this.failedLoginAttempts = failedLoginAttempts;
        this.lockoutUntil = lockoutUntil;
        this.joinRequests = new ArrayList<>();
        this.rides = new ArrayList<>();
    }

    /**
     * Creates a brand-new account and saves it to the database.
     * The new user starts logged out.
     *
     * @throws IllegalArgumentException if a field is invalid, or the username / email is taken
     * @throws SQLException if the database can't be reached
     */
    public static User register(String username, String email, String password) throws SQLException {
        validateUsername(username);
        validateEmail(email);
        validatePassword(password);

        String normalizedUsername = username.trim();
        String normalizedEmail = email.trim().toLowerCase();

        // Friendly early check. The unique constraints below are what actually guarantee it.
        if (isUsernameTaken(normalizedUsername)) {
            throw new IllegalArgumentException("Username is already taken.");
        }
        if (isEmailTaken(normalizedEmail)) {
            throw new IllegalArgumentException("Email is already registered.");
        }

        String newUserID = UUID.randomUUID().toString();
        String salt = generateSalt();
        String hash = hashPassword(password, salt);

        String sql = "insert into users (user_id, username, email, password_hash, password_salt) "
                + "values (?::uuid, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, newUserID);
            stmt.setString(2, normalizedUsername);
            stmt.setString(3, normalizedEmail);
            stmt.setString(4, hash);
            stmt.setString(5, salt);
            stmt.executeUpdate();
        } catch (SQLException e) {
            // Two people registering the same name at the same moment: the database rejects one.
            if (UNIQUE_VIOLATION_STATE.equals(e.getSQLState())) {
                String message = e.getMessage();
                if (message != null && message.contains("email")) {
                    throw new IllegalArgumentException("Email is already registered.");
                }
                throw new IllegalArgumentException("Username is already taken.");
            }
            throw e;
        }

        return new User(newUserID, normalizedUsername, normalizedEmail, hash, salt, 0, 0);
    }

    /**
     * Loads an account by email.
     *
     * @return the user, or null if no account has that email
     * @throws SQLException if the database can't be reached
     */
    public static User findByEmail(String email) throws SQLException {
        if (email == null || email.isBlank()) {
            return null;
        }
        String sql = SELECT_COLUMNS + "where email = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, email.trim().toLowerCase());
            return readOneUser(stmt);
        }
    }

    /**
     * Loads an account by its userID.
     *
     * @return the user, or null if no account has that ID
     * @throws SQLException if the database can't be reached
     */
    public static User findByID(String userID) throws SQLException {
        if (userID == null || userID.isBlank()) {
            return null;
        }
        String sql = SELECT_COLUMNS + "where user_id = ?::uuid";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, userID);
            return readOneUser(stmt);
        }
    }

    /** @return true if the username is already in use (case-insensitive) */
    public static boolean isUsernameTaken(String username) throws SQLException {
        if (username == null || username.isBlank()) {
            return false;
        }
        return rowExists("select 1 from users where lower(username) = lower(?)", username.trim());
    }

    /** @return true if the email is already in use (case-insensitive) */
    public static boolean isEmailTaken(String email) throws SQLException {
        if (email == null || email.isBlank()) {
            return false;
        }
        return rowExists("select 1 from users where email = ?", email.trim().toLowerCase());
    }

    // =====================================================================
    // Core functions
    // =====================================================================

    /**
     * Checks the email and password against the stored credentials.
     * On a match the user is marked logged in and the failed-attempt counter resets.
     * On a mismatch the attempt is rejected and counted in the database; after
     * MAX_FAILED_ATTEMPTS the account is locked for LOCKOUT_DURATION_MS.
     * Only the login-attempt columns are written; the account's data never changes.
     *
     * @return true if login succeeded, false if rejected (bad credentials or locked)
     * @throws SQLException if the database can't be reached
     */
    public synchronized boolean login(String email, String password) throws SQLException {
        // Another server thread may have recorded failures for this account, so start fresh.
        refreshLoginState();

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
            resetFailedAttempts();
            this.isLoggedIn = true;
            return true;
        }

        recordFailedAttempt();
        return false;
    }

    /**
     * Starts a session for a user whose identity was already proven elsewhere,
     * e.g. ChatServer after Supabase verified their access token. Package-private
     * so only server code in this project can call it.
     */
    synchronized void startVerifiedSession() {
        this.isLoggedIn = true;
    }

    /**
     * Ends the active session. The user is treated as logged out and must log in
     * again before taking any further action. Does not change the user's account data.
     */
    public synchronized void logout() {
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
        return System.currentTimeMillis() < this.lockoutUntil;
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
    // Private helpers: database
    // =====================================================================

    private static Connection getConnection() throws SQLException {
        String url = System.getenv(DB_URL_ENV);
        if (url == null || url.isBlank()) {
            throw new SQLException("Environment variable " + DB_URL_ENV + " is not set.");
        }
        return DriverManager.getConnection(url, System.getenv(DB_USER_ENV), System.getenv(DB_PASSWORD_ENV));
    }

    private static User readOneUser(PreparedStatement stmt) throws SQLException {
        try (ResultSet rs = stmt.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            return new User(
                    rs.getString("user_id"),
                    rs.getString("username"),
                    rs.getString("email"),
                    rs.getString("password_hash"),
                    rs.getString("password_salt"),
                    rs.getInt("failed_login_attempts"),
                    rs.getLong("lockout_until"));
        }
    }

    private static boolean rowExists(String sql, String value) throws SQLException {
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, value);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Re-reads failed attempts and lockout time from the database. */
    private void refreshLoginState() throws SQLException {
        String sql = "select failed_login_attempts, lockout_until from users where user_id = ?::uuid";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, this.userID);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    this.failedLoginAttempts = rs.getInt("failed_login_attempts");
                    this.lockoutUntil = rs.getLong("lockout_until");
                }
            }
        }
    }

    /**
     * Adds one failed attempt in a single atomic update, so two login requests at the
     * same time can't both read "4" and both write "5". If an old lockout has already
     * expired, counting starts over from zero.
     */
    private void recordFailedAttempt() throws SQLException {
        String expiredLock = "(lockout_until > 0 and lockout_until <= ?)";
        String currentCount = "(case when " + expiredLock + " then 0 else failed_login_attempts end)";
        String sql = "update users set "
                + "failed_login_attempts = " + currentCount + " + 1, "
                + "lockout_until = case when " + currentCount + " + 1 >= ? then ? "
                + "when " + expiredLock + " then 0 else lockout_until end "
                + "where user_id = ?::uuid "
                + "returning failed_login_attempts, lockout_until";

        long now = System.currentTimeMillis();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, now);                          // expiredLock in failed_login_attempts
            stmt.setLong(2, now);                          // expiredLock in lockout_until's count
            stmt.setInt(3, MAX_FAILED_ATTEMPTS);
            stmt.setLong(4, now + LOCKOUT_DURATION_MS);
            stmt.setLong(5, now);                          // expiredLock in the else-branch
            stmt.setString(6, this.userID);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    this.failedLoginAttempts = rs.getInt("failed_login_attempts");
                    this.lockoutUntil = rs.getLong("lockout_until");
                }
            }
        }
    }

    private void resetFailedAttempts() throws SQLException {
        String sql = "update users set failed_login_attempts = 0, lockout_until = 0 where user_id = ?::uuid";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, this.userID);
            stmt.executeUpdate();
        }
        this.failedLoginAttempts = 0;
        this.lockoutUntil = 0;
    }

    // =====================================================================
    // Private helpers: validation and hashing
    // =====================================================================

    private static void validateUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Username is required.");
        }
    }

    private static void validateEmail(String email) {
        if (email == null || !email.trim().matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw new IllegalArgumentException("A valid email is required.");
        }
        // Requirements: only verified USC students can sign up.
        if (!email.trim().toLowerCase().endsWith(SCHOOL_EMAIL_DOMAIN)) {
            throw new IllegalArgumentException("Please use your " + SCHOOL_EMAIL_DOMAIN + " school email.");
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