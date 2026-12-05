import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.Serializable;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Represents a student account in the carpool app.
 *
 * Passwords and email verification are handled by Supabase Auth. This class never sees,
 * hashes, or stores a password: it forwards the password to Supabase over HTTPS and keeps
 * the access token Supabase returns.
 *
 * Responsibilities:
 *  - Sign up, verify the school email, log in, and log out through Supabase Auth
 *  - Represent a student as a unique, identifiable account (userID = the Supabase Auth user id)
 *  - Track authentication status (logged in / out, failed attempts, temporary lockout)
 *  - Provide the contact email for notifications
 *
 * Storage:
 *  - Supabase Auth (auth.users) holds the email, password, and whether the email is verified.
 *  - Our "users" table (users_table.sql) holds the profile: username, name, and the
 *    failed-login / lockout counters. Its user_id is the same id as auth.users.
 *
 * Getting a User:
 *  - User.register(...)                   create an account; Supabase emails a verification code
 *  - User.verifyEmail(email, code)        confirm the code; returns the user, logged in
 *  - User.login(email, password)          returns the user, logged in, or null for "Invalid Login"
 *  - User.fromAccessToken(token)          the logged-in user behind a token (used by ChatServer
 *                                         and by every backend request from the frontend)
 *  - User.findByEmail / User.findByID     load a profile (logged out), e.g. to show a name
 *
 * Settings come from environment variables so no keys end up in git:
 *  SUPABASE_URL          e.g. https://<project-ref>.supabase.co
 *  SUPABASE_PUBLISHABLE_KEY  the project's publishable key (sb_publishable_...)
 *  SUPABASE_DB_URL       e.g. jdbc:postgresql://<host>:5432/postgres?sslmode=require
 *  SUPABASE_DB_USER      e.g. postgres (or the pooler user Supabase shows you)
 *  SUPABASE_DB_PASSWORD  your database password
 */
public class User implements Serializable {

    private static final long serialVersionUID = 2L;

    // ---------- Constants ----------
    public static final String SCHOOL_EMAIL_DOMAIN = "@usc.edu";
    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final long LOCKOUT_DURATION_MS = 5 * 60 * 1000; // 5 minutes
    private static final int MIN_PASSWORD_LENGTH = 8;

    private static final String SUPABASE_URL_ENV = "SUPABASE_URL";
    private static final String SUPABASE_KEY_ENV = "SUPABASE_PUBLISHABLE_KEY";
    private static final String DB_URL_ENV = "SUPABASE_DB_URL";
    private static final String DB_USER_ENV = "SUPABASE_DB_USER";
    private static final String DB_PASSWORD_ENV = "SUPABASE_DB_PASSWORD";
    private static final String UNIQUE_VIOLATION_STATE = "23505";
    private static final String FOREIGN_KEY_VIOLATION_STATE = "23503";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);

    private static final String SELECT_COLUMNS =
            "select user_id, username, email, first_name, last_name, "
                    + "failed_login_attempts, lockout_until from users ";

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();

    // Set only by the tests (TestSupport.FakeAuth) so they never contact the real Supabase.
    private static volatile String testAuthUrl;
    private static volatile String testAuthKey;

    // ---------- Identity ----------
    private final String userID;        // same as the Supabase Auth user id
    private final String username;
    private final String email;
    private final String firstName;
    private final String lastName;

    // ---------- Authentication state ----------
    private boolean isLoggedIn;                  // session only, not stored in the database
    private transient String accessToken;        // Supabase session token; never serialized
    private int failedLoginAttempts;             // mirrored from the database
    private long lockoutUntil;                   // epoch millis; 0 means not locked

    // ---------- Composition ----------
    private final List<JoinRequest> joinRequests;   // requests this user has sent
    private final List<Ride> rides;                 // ride groups this user is in (as creator or rider)

    // =====================================================================
    // Construction (private: use the static methods above)
    //
    // Tests build users by reflection with this exact parameter list
    // (String x5, int, long), so keep it unchanged.
    // =====================================================================

    private User(String userID, String username, String email, String firstName,
                 String lastName, int failedLoginAttempts, long lockoutUntil) {
        this.userID = userID;
        this.username = username;
        this.email = email;
        this.firstName = firstName;
        this.lastName = lastName;
        this.isLoggedIn = false;                   // users are logged out by default
        this.accessToken = null;
        this.failedLoginAttempts = failedLoginAttempts;
        this.lockoutUntil = lockoutUntil;
        this.joinRequests = new ArrayList<>();
        this.rides = new ArrayList<>();
    }

    // =====================================================================
    // Sign up and email verification
    // =====================================================================

    /**
     * Creates an account in Supabase Auth and saves the profile row in the users table.
     * Supabase then emails a verification code to the school email. The user stays
     * logged out and cannot log in until verifyEmail() succeeds.
     *
     * @return the new user (logged out, email not yet verified)
     * @throws IllegalArgumentException if a field is invalid, the email isn't a school email,
     *                                  or the username / email is already taken
     * @throws IOException  if Supabase Auth can't be reached
     * @throws SQLException if the database can't be reached
     */
    public static User register(String username, String email, String password,
                                String firstName, String lastName) throws IOException, SQLException {
        validateUsername(username);
        validateEmail(email);
        validatePassword(password);
        validateName(firstName, "First name");
        validateName(lastName, "Last name");

        String normalizedUsername = username.trim();
        String normalizedEmail = normalizeEmail(email);
        String trimmedFirst = firstName.trim();
        String trimmedLast = lastName.trim();

        // Check before creating the Supabase account, so a taken username doesn't leave
        // an Auth account behind with no profile. The unique constraints are the real guarantee.
        if (isUsernameTaken(normalizedUsername)) {
            throw new IllegalArgumentException("Username is already taken.");
        }
        if (isEmailTaken(normalizedEmail)) {
            throw new IllegalArgumentException("Email is already registered.");
        }

        JsonObject metadata = new JsonObject();
        metadata.addProperty("username", normalizedUsername);
        metadata.addProperty("first_name", trimmedFirst);
        metadata.addProperty("last_name", trimmedLast);
        JsonObject body = new JsonObject();
        body.addProperty("email", normalizedEmail);
        body.addProperty("password", password);
        body.add("data", metadata);

        HttpResponse<String> response = sendAuthRequest("POST", "/auth/v1/signup", body, null);
        if (response.statusCode() != 200) {
            throw new IllegalArgumentException(authErrorMessage(response, "Sign-up failed."));
        }
        String newUserID = extractUserID(parseObject(response.body()));
        if (newUserID == null) {
            throw new IOException("Supabase sign-up response had no user id.");
        }

        String sql = "insert into users (user_id, username, email, first_name, last_name) "
                + "values (?::uuid, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, newUserID);
            stmt.setString(2, normalizedUsername);
            stmt.setString(3, normalizedEmail);
            stmt.setString(4, trimmedFirst);
            stmt.setString(5, trimmedLast);
            stmt.executeUpdate();
        } catch (SQLException e) {
            // The email already has a Supabase Auth account (e.g. its users row was deleted by hand).
            // Supabase then answers sign-up with a made-up id that isn't in auth.users, so the
            // profile row can't point to it.
            if (FOREIGN_KEY_VIOLATION_STATE.equals(e.getSQLState())) {
                throw new IllegalArgumentException("Email is already registered.");
            }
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

        return new User(newUserID, normalizedUsername, normalizedEmail, trimmedFirst, trimmedLast, 0, 0);
    }

    /**
     * Checks the code from the verification email. On success Supabase marks the email as
     * verified and starts a session, so the returned user is already logged in.
     *
     * @return the verified user, logged in
     * @throws IllegalArgumentException if the code is wrong or expired
     */
    public static User verifyEmail(String email, String code) throws IOException, SQLException {
        if (email == null || code == null || code.isBlank()) {
            throw new IllegalArgumentException("Email and verification code are required.");
        }
        JsonObject body = new JsonObject();
        body.addProperty("type", "email");
        body.addProperty("email", normalizeEmail(email));
        body.addProperty("token", code.trim());

        HttpResponse<String> response = sendAuthRequest("POST", "/auth/v1/verify", body, null);
        if (response.statusCode() != 200) {
            throw new IllegalArgumentException("Invalid or expired verification code.");
        }
        return userFromSession(parseObject(response.body()));
    }

    /** Emails a new verification code (for a "Resend code" button). */
    public static void resendVerificationCode(String email) throws IOException {
        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException("Email is required.");
        }
        JsonObject body = new JsonObject();
        body.addProperty("type", "signup");
        body.addProperty("email", normalizeEmail(email));

        HttpResponse<String> response = sendAuthRequest("POST", "/auth/v1/resend", body, null);
        if (response.statusCode() != 200) {
            throw new IllegalStateException(authErrorMessage(response, "Could not resend the code."));
        }
    }

    // =====================================================================
    // Core functions: login / logout
    // =====================================================================

    /**
     * Checks the email and password with Supabase Auth.
     * On a match the returned user is logged in and the failed-attempt counter resets.
     * On a mismatch the attempt is counted in the database; after MAX_FAILED_ATTEMPTS
     * the account is locked for LOCKOUT_DURATION_MS.
     * Only the login-attempt columns are written; the account's data never changes.
     *
     * @return the logged-in user, or null for a wrong email or password ("Invalid Login")
     * @throws IllegalStateException if the account is locked or the email isn't verified yet
     *                               (the message says which, for the login page)
     */
    public static User login(String email, String password) throws IOException, SQLException {
        if (email == null || password == null) {
            return null;
        }
        User profile = findByEmail(email);
        if (profile == null) {
            return null;
        }

        if (profile.isLockedOut()) {
            throw new IllegalStateException("Too many failed attempts. Try again in a few minutes.");
        }

        JsonObject body = new JsonObject();
        body.addProperty("email", profile.email);
        body.addProperty("password", password);
        HttpResponse<String> response =
                sendAuthRequest("POST", "/auth/v1/token?grant_type=password", body, null);

        if (response.statusCode() == 200) {
            profile.resetFailedAttempts();
            JsonObject session = parseObject(response.body());
            profile.accessToken = stringField(session, "access_token");
            profile.isLoggedIn = true;
            return profile;
        }
        if ("email_not_confirmed".equals(authErrorCode(response))) {
            throw new IllegalStateException("Please verify your school email before logging in.");
        }
        profile.recordFailedAttempt();
        return null;
    }

    /**
     * Ends the active session in Supabase and marks the user as logged out, so no further
     * action can be taken without logging in again. Does not change the user's account data.
     */
    public synchronized void logout() {
        String token = this.accessToken;
        this.accessToken = null;
        this.isLoggedIn = false;
        if (token == null) {
            return;
        }
        try {
            sendAuthRequest("POST", "/auth/v1/logout", null, token);
        } catch (IOException | RuntimeException e) {
            // The user is logged out here either way; the token also expires on its own.
            System.err.println("Supabase logout failed: " + e.getMessage());
        }
    }

    /**
     * Returns the logged-in user who owns this Supabase access token, or null if the token
     * is missing, expired, or invalid. The frontend sends the token with every request and
     * with the chat "auth" message; this is how the backend knows who is asking.
     */
    public static User fromAccessToken(String token) throws IOException, SQLException {
        if (token == null || token.isBlank()) {
            return null;
        }
        HttpResponse<String> response = sendAuthRequest("GET", "/auth/v1/user", null, token);
        if (response.statusCode() != 200) {
            return null;
        }
        String id = stringField(parseObject(response.body()), "id");
        User user = findByID(id);
        if (user == null) {
            return null;
        }
        synchronized (user) {
            user.accessToken = token;
            user.isLoggedIn = true;
        }
        return user;
    }

    // =====================================================================
    // Loading profiles (always returned logged out)
    // =====================================================================

    /** @return the user with this email, or null if there isn't one */
    public static User findByEmail(String email) throws SQLException {
        if (email == null || email.isBlank()) {
            return null;
        }
        String sql = SELECT_COLUMNS + "where email = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, normalizeEmail(email));
            return readOneUser(stmt);
        }
    }

    /** @return the user with this ID, or null if there isn't one */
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
        return rowExists("select 1 from users where email = ?", normalizeEmail(email));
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

    /**
     * Marks this user as logged in after their access token was checked elsewhere
     * (ApiServlet does this on every API request). Package-private: server code only.
     */
    synchronized void startVerifiedSession() {
        this.isLoggedIn = true;
    }

    /** The Supabase access token to hand to the frontend after login; null when logged out. */
    public synchronized String getAccessToken() {
        return this.accessToken;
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

    public String getFirstName() {
        return this.firstName;
    }

    public String getLastName() {
        return this.lastName;
    }

    /** "First Last", for the group-details pop-up and chat. */
    public String getFullName() {
        return this.firstName + " " + this.lastName;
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

    /** Called by the JoinRequest constructor. */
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
        // Deliberately leaves out the access token.
        return "User{userID=" + this.userID + ", username=" + this.username + ", email=" + this.email + "}";
    }

    // =====================================================================
    // Private helpers: Supabase Auth (HTTP)
    // =====================================================================

    /**
     * Points User at a fake Supabase Auth server instead of SUPABASE_URL. Package-private and
     * only called by TestSupport.FakeAuth; pass null to go back to the environment variables.
     */
    static void useAuthServerForTests(String baseUrl, String publishableKey) {
        testAuthUrl = baseUrl;
        testAuthKey = publishableKey;
    }

    /** Sends a request to Supabase Auth. bearerToken is the user's session token, or null. */
    private static HttpResponse<String> sendAuthRequest(String method, String path, JsonObject body,
                                                        String bearerToken) throws IOException {
        String baseUrl = testAuthUrl;
        String publishableKey = testAuthKey;
        if (baseUrl == null) {
            baseUrl = requireEnv(SUPABASE_URL_ENV);
            publishableKey = requireEnv(SUPABASE_KEY_ENV);
        }
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }

        HttpRequest.BodyPublisher publisher = HttpRequest.BodyPublishers.noBody();
        if (body != null) {
            publisher = HttpRequest.BodyPublishers.ofString(body.toString());
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(HTTP_TIMEOUT)
                .header("apikey", publishableKey)
                .header("Content-Type", "application/json")
                .method(method, publisher);
        // Only a user's session token goes in Authorization. Publishable keys aren't JWTs,
        // so Supabase rejects them there.
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        HttpRequest request = builder.build();
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while contacting Supabase Auth.", e);
        }
    }

    /** Builds a logged-in User from a Supabase session response ({access_token, user: {id}}). */
    private static User userFromSession(JsonObject session) throws IOException, SQLException {
        String id = extractUserID(session);
        User user = findByID(id);
        if (user == null) {
            throw new IOException("No profile row in the users table for Supabase user " + id + ".");
        }
        synchronized (user) {
            user.accessToken = stringField(session, "access_token");
            user.isLoggedIn = true;
        }
        return user;
    }

    /**
     * Sign-up returns the user object itself when email confirmation is on, and a session
     * with a nested "user" when it is off. Handles both.
     */
    private static String extractUserID(JsonObject response) {
        JsonElement nested = response.get("user");
        if (nested != null && nested.isJsonObject()) {
            return stringField(nested.getAsJsonObject(), "id");
        }
        return stringField(response, "id");
    }

    /** Supabase Auth's machine-readable error code (e.g. "email_not_confirmed"), or null. */
    private static String authErrorCode(HttpResponse<String> response) {
        try {
            return stringField(parseObject(response.body()), "error_code");
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Supabase Auth's human-readable error message, or the fallback. */
    private static String authErrorMessage(HttpResponse<String> response, String fallback) {
        try {
            JsonObject error = parseObject(response.body());
            String[] keys = {"msg", "message", "error_description"};
            for (String key : keys) {
                String value = stringField(error, key);
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
        } catch (RuntimeException e) {
            // not JSON; use the fallback
        }
        return fallback;
    }

    private static JsonObject parseObject(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static String stringField(JsonObject obj, String name) {
        JsonElement value = obj.get(name);
        if (value == null || !value.isJsonPrimitive()) {
            return null;
        }
        return value.getAsString();
    }

    private static String requireEnv(String name) throws IOException {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IOException("Environment variable " + name + " is not set.");
        }
        return value;
    }

    // =====================================================================
    // Private helpers: database
    // =====================================================================

    private static Connection getConnection() throws SQLException {
        String url = System.getenv(DB_URL_ENV);
        if (url == null || url.isBlank()) {
            throw new SQLException("Environment variable " + DB_URL_ENV + " is not set.");
        }
        if (url.startsWith("jdbc:postgresql:")) {
            // Inside Tomcat, Java's DriverManager starts before the app's jars are loaded, so it
            // doesn't find the PostgreSQL driver by itself ("No suitable driver found").
            // Loading the class registers it.
            try {
                Class.forName("org.postgresql.Driver");
            } catch (ClassNotFoundException e) {
                throw new SQLException("postgresql-42.7.15.jar is missing from the classpath.", e);
            }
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
                    rs.getString("first_name"),
                    rs.getString("last_name"),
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
    // Private helpers: validation
    // =====================================================================

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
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
        if (!normalizeEmail(email).endsWith(SCHOOL_EMAIL_DOMAIN)) {
            throw new IllegalArgumentException("Please sign up with your " + SCHOOL_EMAIL_DOMAIN + " school email.");
        }
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException(
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
    }

    private static void validateName(String name, String label) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
    }
}