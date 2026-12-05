import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The backend's REST API: Tomcat sends every request under /api/* here.
 * With the app deployed as rideon.war: http://localhost:8080/rideon/api/...
 *
 * Responsibilities:
 *  - Sign up, verify, log in, log out (through User / Supabase Auth)
 *  - Check who is asking on every other request (the "Authorization: Bearer <token>" header)
 *  - Create, search, edit, cancel, and leave carpools (Ride, RideSearch)
 *  - Request to join, accept, decline, withdraw (JoinRequest)
 *  - The My Carpools page and notifications
 *  - Start the ChatServer when Tomcat starts and stop it when Tomcat stops
 *
 * Endpoints (paths after /api). "auth" = needs the Bearer token from login/verify.
 *   GET  /health                                          -> {"ok":true}
 *   POST /auth/signup  {username, email, password, firstName, lastName}  -> 201 {email}
 *   POST /auth/verify  {email, code}                      -> {token, user}
 *   POST /auth/resend  {email}                            -> 204
 *   POST /auth/login   {email, password}                  -> {token, user}
 *   POST /auth/logout  (auth)                             -> 204
 *   GET  /me           (auth)                             -> user
 *   GET  /users/{id}   (auth)                             -> public user
 *   GET  /rides        (auth) ?pickupLat&pickupLng&destLat&destLng&date=yyyy-mm-dd&earliestTime=HH:mm -> [ride]
 *   POST /rides        (auth) {pickup:{name,lat,lng}, destination:{...}, departure, passengerLimit} -> 201 ride
 *   GET  /rides/{id}   (auth)                             -> ride
 *   PUT  /rides/{id}   (auth) same body as POST /rides     -> ride
 *   POST /rides/{id}/cancel | /leave   (auth)             -> 204
 *   POST /rides/{id}/requests          (auth)             -> 201 request
 *   POST /requests/{id}/accept | /decline | /withdraw (auth) -> 204
 *   GET  /my-carpools  (auth) -> {created:[ride], joined:[ride], pending:[{request, ride}], incoming:[request]}
 *   GET  /notifications (auth) -> [notification], newest first
 *   POST /notifications/read (auth) -> 204
 * Errors: {"error": "..."} with 400 bad input, 401 not logged in, 403 not allowed,
 * 404 unknown, 409 not possible right now (full, already requested, ...), 500 server problem.
 *
 * Storage: everything is saved in Supabase. Users (User) and chat messages (Message) save
 * themselves; this class saves carpools, members, join requests, and notifications
 * (sql/carpools_tables.sql) right after each change, and loads them all back in init(), so
 * nothing is lost when Tomcat restarts. While running it works from the copies in memory.
 *
 * Environment variables (besides the SUPABASE_* ones User and Message use):
 *   APP_TIME_ZONE   default America/Los_Angeles (departure times are campus time)
 *   CHAT_PORT       default 8081; 0 turns chat off
 *   ALLOWED_ORIGIN  which website may call the API, e.g. https://rideon.vercel.app (default *)
 */
@WebServlet(urlPatterns = "/api/*", loadOnStartup = 1)
public class ApiServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    /** "Near" on the map: a ride's pickup/drop-off must be within this distance of the pin. */
    public static final double NEARBY_KM = 3.0;
    private static final long TOKEN_CACHE_MS = 60_000;     // re-check a token with Supabase after this
    private static final int MAX_BODY_CHARS = 64 * 1024;
    private static final String DEFAULT_TIME_ZONE = "America/Los_Angeles";
    private static final DateTimeFormatter LABEL_TIME = DateTimeFormatter.ofPattern("EEE M/d 'at' h:mm a", Locale.US);

    private final transient Gson gson = new Gson();

    // One User object per student. User.fromAccessToken() makes a new object each time, but
    // JoinRequest relies on each student's own list of requests (to withdraw the others when
    // one is accepted), so every request for the same student must use the same object.
    private final transient Map<String, User> users = new ConcurrentHashMap<>();
    private final transient Map<String, Ride> rides = new ConcurrentHashMap<>();
    private final transient Map<String, String[]> placeNames = new ConcurrentHashMap<>();   // rideId -> {pickup, destination}
    private final transient Map<String, JoinRequest> requests = new ConcurrentHashMap<>();
    private final transient Map<String, List<JsonObject>> notifications = new ConcurrentHashMap<>();  // userId -> oldest first
    private final transient Map<String, String> tokenUsers = new ConcurrentHashMap<>();     // token -> userId
    private final transient Map<String, Long> tokenExpiry = new ConcurrentHashMap<>();      // token -> time to re-check

    private transient ChatServer chatServer;
    private String allowedOrigin = "*";

    // True once init() has run with SUPABASE_DB_URL set. The tests build the servlet without
    // init(), so they work in memory only.
    private transient boolean saveToDatabase = false;

    // =====================================================================
    // Tomcat lifecycle
    // =====================================================================

    /** Runs once when Tomcat starts the app (loadOnStartup = 1). */
    @Override
    public void init() {
        String zone = System.getenv("APP_TIME_ZONE");
        if (zone == null || zone.isBlank()) {
            zone = DEFAULT_TIME_ZONE;
        }
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneId.of(zone)));

        String origin = System.getenv("ALLOWED_ORIGIN");
        if (origin != null && !origin.isBlank()) {
            allowedOrigin = origin.trim();
        }

        String dbUrl = System.getenv("SUPABASE_DB_URL");
        if (dbUrl != null && !dbUrl.isBlank()) {
            saveToDatabase = true;
            try {
                loadFromDatabase();
            } catch (SQLException e) {
                logLine("RideOn: could not load carpools from the database (did you run sql/carpools_tables.sql?): "
                        + e.getMessage());
            }
        } else {
            logLine("RideOn: SUPABASE_DB_URL is not set, so carpools are kept in memory only.");
        }

        int chatPort = ChatServer.DEFAULT_PORT;
        String portSetting = System.getenv("CHAT_PORT");
        if (portSetting != null && !portSetting.isBlank()) {
            chatPort = Integer.parseInt(portSetting.trim());
        }
        if (chatPort <= 0) {
            logLine("RideOn: chat is turned off (CHAT_PORT=0).");
            return;
        }
        try {
            ChatServer server = new ChatServer(chatPort, this::findRide);
            server.start();
            chatServer = server;
            logLine("RideOn: chat server listening on port " + server.getPort() + ".");
        } catch (IOException e) {
            // Keep the API running even if the chat port is taken.
            logLine("RideOn: could not start the chat server on port " + chatPort + ": " + e.getMessage());
        }
    }

    /** Runs when Tomcat stops the app. */
    @Override
    public void destroy() {
        if (chatServer != null) {
            chatServer.stop();
            chatServer = null;
        }
    }

    /** Tests use this instead of init() to attach a ChatServer on a free port. */
    void useChatServer(ChatServer server) {
        this.chatServer = server;
    }

    /** Used by ChatServer to find the live Ride for a chat connection. */
    Ride findRide(String rideId) {
        if (rideId == null) {
            return null;
        }
        return rides.get(rideId);
    }

    private static void logLine(String message) {
        System.out.println(message);
    }

    // =====================================================================
    // Every request
    // =====================================================================

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Access-Control-Allow-Origin", allowedOrigin);
        response.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, OPTIONS");
        response.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type");
        response.setHeader("Access-Control-Max-Age", "600");

        String method = request.getMethod();
        if ("OPTIONS".equals(method)) {
            // The browser's "may I?" check before the real request (CORS preflight).
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        String[] path = splitPath(request.getPathInfo());
        try {
            route(method, path, request, response);
        } catch (NoSuchElementException e) {
            sendError(response, 404, e.getMessage());
        } catch (SecurityException e) {
            sendError(response, 403, e.getMessage());
        } catch (IllegalArgumentException | JsonParseException | DateTimeParseException e) {
            sendError(response, 400, e.getMessage());
        } catch (IllegalStateException e) {
            sendError(response, 409, e.getMessage());
        } catch (IOException | SQLException e) {
            logLine("API " + method + " " + request.getPathInfo() + " failed: " + e);
            sendError(response, 500, "The server couldn't reach the database or Supabase. Try again.");
        } catch (RuntimeException e) {
            logLine("API " + method + " " + request.getPathInfo() + " failed: " + e);
            e.printStackTrace();
            sendError(response, 500, "Something went wrong on the server.");
        }
    }

    private void route(String method, String[] p, HttpServletRequest request, HttpServletResponse response)
            throws IOException, SQLException {
        // ---------- no login needed ----------
        if (p.length == 1 && p[0].equals("health") && method.equals("GET")) {
            JsonObject ok = new JsonObject();
            ok.addProperty("ok", true);
            send(response, 200, ok);
            return;
        }
        if (p.length == 2 && p[0].equals("auth")) {
            if (!method.equals("POST")) {
                sendError(response, 404, "Use POST for /api/auth/" + p[1] + ".");
                return;
            }
            routeAuth(p[1], request, response);
            return;
        }

        // ---------- everything else needs a logged-in student ----------
        User me = authenticate(request.getHeader("Authorization"));
        if (me == null) {
            sendError(response, 401, "Please log in.");
            return;
        }

        if (p.length == 1 && p[0].equals("me") && method.equals("GET")) {
            send(response, 200, privateUserJson(me));
            return;
        }
        if (p.length == 2 && p[0].equals("users") && method.equals("GET")) {
            User other = users.get(p[1]);
            if (other == null) {
                other = User.findByID(p[1]);
            }
            if (other == null) {
                throw new NoSuchElementException("That user doesn't exist.");
            }
            send(response, 200, publicUserJson(other));
            return;
        }

        if (p.length == 1 && p[0].equals("rides") && method.equals("GET")) {
            List<Ride> found = searchRides(
                    queryCoordinate(request, "pickupLat", "pickupLng"),
                    queryCoordinate(request, "destLat", "destLng"),
                    queryDate(request.getParameter("date")),
                    queryTime(request.getParameter("earliestTime")));
            send(response, 200, rideList(found, me));
            return;
        }
        if (p.length == 1 && p[0].equals("rides") && method.equals("POST")) {
            JsonObject in = readJson(request);
            JsonObject pickup = requireObject(in, "pickup");
            JsonObject destination = requireObject(in, "destination");
            me.requireLoggedIn();
            Ride ride = Ride.createRide(me, coordinate(pickup), coordinate(destination),
                    departure(requireString(in, "departure")), requireInt(in, "passengerLimit"));
            placeNames.put(ride.getRideId(), new String[] {
                    cleanName(optionalString(pickup, "name"), "Pickup"),
                    cleanName(optionalString(destination, "name"), "Destination")});
            rides.put(ride.getRideId(), ride);
            saveRide(ride);
            send(response, 201, rideJson(ride, me));
            return;
        }
        if (p.length == 2 && p[0].equals("rides") && method.equals("GET")) {
            send(response, 200, rideJson(requireRide(p[1]), me));
            return;
        }
        if (p.length == 2 && p[0].equals("rides") && method.equals("PUT")) {
            Ride ride = requireRide(p[1]);
            editRide(me, ride, readJson(request));
            saveRide(ride);
            send(response, 200, rideJson(ride, me));
            return;
        }
        if (p.length == 3 && p[0].equals("rides") && method.equals("POST")) {
            Ride ride = requireRide(p[1]);
            if (p[2].equals("cancel")) {
                cancelRide(me, ride);
                saveRide(ride);
                sendNoContent(response);
                return;
            }
            if (p[2].equals("leave")) {
                leaveRide(me, ride);
                saveRide(ride);
                sendNoContent(response);
                return;
            }
            if (p[2].equals("requests")) {
                me.requireLoggedIn();
                JoinRequest joinRequest = ride.requestToJoin(me);
                requests.put(joinRequest.getRequestId(), joinRequest);
                saveRide(ride);
                notifyUser(ride.getCreator(), fullName(me) + " asked to join " + label(ride) + ".");
                send(response, 201, requestJson(joinRequest));
                return;
            }
        }
        if (p.length == 3 && p[0].equals("requests") && method.equals("POST")) {
            JoinRequest joinRequest = requests.get(p[1]);
            if (joinRequest == null) {
                throw new NoSuchElementException("That request doesn't exist.");
            }
            Ride ride = joinRequest.getRide();
            if (p[2].equals("accept")) {
                joinRequest.acceptRequest(me);          // also withdraws the student's other requests
                saveRide(ride);
                saveRequestsOf(joinRequest.getRequester());
                notifyUser(joinRequest.getRequester(), "You're in! " + fullName(me) + " accepted you into "
                        + label(ride) + ".");
                sendNoContent(response);
                return;
            }
            if (p[2].equals("decline")) {
                joinRequest.declineRequest(me);
                saveRide(ride);
                notifyUser(joinRequest.getRequester(), "Your request to join " + label(ride) + " was declined.");
                sendNoContent(response);
                return;
            }
            if (p[2].equals("withdraw")) {
                joinRequest.withdraw(me);
                saveRide(ride);
                sendNoContent(response);
                return;
            }
        }

        if (p.length == 1 && p[0].equals("my-carpools") && method.equals("GET")) {
            send(response, 200, myCarpools(me));
            return;
        }
        if (p.length == 1 && p[0].equals("notifications") && method.equals("GET")) {
            List<JsonObject> mine = new ArrayList<>(notificationsFor(me.getUserID()));
            JsonArray newestFirst = new JsonArray();
            for (int i = mine.size() - 1; i >= 0; i--) {
                newestFirst.add(mine.get(i));
            }
            send(response, 200, newestFirst);
            return;
        }
        if (p.length == 2 && p[0].equals("notifications") && p[1].equals("read") && method.equals("POST")) {
            for (JsonObject n : notificationsFor(me.getUserID())) {
                n.addProperty("read", true);
            }
            saveNotificationsRead(me.getUserID());
            sendNoContent(response);
            return;
        }

        sendError(response, 404, "No such API endpoint: " + method + " /api/" + String.join("/", p));
    }

    // =====================================================================
    // Sign up / verify / login / logout
    // =====================================================================

    private void routeAuth(String action, HttpServletRequest request, HttpServletResponse response)
            throws IOException, SQLException {
        if (action.equals("signup")) {
            JsonObject in = readJson(request);
            User created = User.register(requireString(in, "username"), requireString(in, "email"),
                    requireString(in, "password"), requireString(in, "firstName"), requireString(in, "lastName"));
            JsonObject out = new JsonObject();
            out.addProperty("email", created.getEmail());
            out.addProperty("message", "We emailed a verification code to " + created.getEmail() + ".");
            send(response, 201, out);
        } else if (action.equals("verify")) {
            JsonObject in = readJson(request);
            sendSession(response, User.verifyEmail(requireString(in, "email"), requireString(in, "code")));
        } else if (action.equals("resend")) {
            JsonObject in = readJson(request);
            User.resendVerificationCode(requireString(in, "email"));
            sendNoContent(response);
        } else if (action.equals("login")) {
            JsonObject in = readJson(request);
            User session;
            try {
                session = User.login(requireString(in, "email"), requireString(in, "password"));
            } catch (IllegalStateException e) {
                sendError(response, 403, e.getMessage());        // locked, or email not verified
                return;
            }
            if (session == null) {
                sendError(response, 401, "Invalid Login");
                return;
            }
            sendSession(response, session);
        } else if (action.equals("logout")) {
            String token = bearerToken(request.getHeader("Authorization"));
            if (token != null) {
                tokenUsers.remove(token);
                tokenExpiry.remove(token);
                User session = User.fromAccessToken(token);
                if (session != null) {
                    session.logout();                            // ends the session in Supabase
                }
            }
            sendNoContent(response);
        } else {
            sendError(response, 404, "No such API endpoint: POST /api/auth/" + action);
        }
    }

    /** Replies {token, user} after login or verify, and remembers the token. */
    private void sendSession(HttpServletResponse response, User session) throws IOException {
        User me = users.computeIfAbsent(session.getUserID(), id -> session);
        me.startVerifiedSession();
        String token = session.getAccessToken();
        rememberToken(token, me.getUserID());
        JsonObject out = new JsonObject();
        out.addProperty("token", token);
        out.add("user", privateUserJson(me));
        send(response, 200, out);
    }

    /** The logged-in student for this Authorization header, or null. */
    private User authenticate(String authorization) throws IOException, SQLException {
        String token = bearerToken(authorization);
        if (token == null) {
            return null;
        }
        User me = null;
        Long expires = tokenExpiry.get(token);
        if (expires != null && expires > System.currentTimeMillis()) {
            me = users.get(tokenUsers.get(token));
        }
        if (me == null) {
            User fresh = User.fromAccessToken(token);       // asks Supabase who owns the token
            if (fresh == null) {
                tokenUsers.remove(token);
                tokenExpiry.remove(token);
                return null;
            }
            me = users.computeIfAbsent(fresh.getUserID(), id -> fresh);
            rememberToken(token, me.getUserID());
        }
        me.startVerifiedSession();
        return me;
    }

    private void rememberToken(String token, String userId) {
        tokenUsers.put(token, userId);
        tokenExpiry.put(token, System.currentTimeMillis() + TOKEN_CACHE_MS);
    }

    private static String bearerToken(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        String token = authorization.substring("Bearer ".length()).trim();
        if (token.isEmpty()) {
            return null;
        }
        return token;
    }

    // =====================================================================
    // Rides
    // =====================================================================

    private Ride requireRide(String rideId) {
        Ride ride = findRide(rideId);
        if (ride == null) {
            throw new NoSuchElementException("That carpool doesn't exist.");
        }
        return ride;
    }

    /**
     * Map search: open, upcoming rides with a free seat (Ride.isVisibleOnMap), matching the
     * date/time filters (Ride.matchesFilters) and within NEARBY_KM of each pin given.
     * Sorted by distance from the pins (RideSearch's "deviation"), then by departure time.
     */
    private List<Ride> searchRides(Coordinate pickup, Coordinate destination, LocalDate date, LocalTime earliestTime) {
        List<Ride> matches = new ArrayList<>();
        for (Ride ride : rides.values()) {
            if (!ride.isVisibleOnMap() || ride.getSeatsAvail() <= 0 || !ride.matchesFilters(date, earliestTime, null)) {
                continue;
            }
            if (pickup != null && RideSearch.distanceKm(pickup, ride.getPickup()) > NEARBY_KM) {
                continue;
            }
            if (destination != null && RideSearch.distanceKm(destination, ride.getDestination()) > NEARBY_KM) {
                continue;
            }
            matches.add(ride);
        }
        Comparator<Ride> byDeviation = Comparator.comparingDouble(r -> deviation(r, pickup, destination));
        matches.sort(byDeviation.thenComparing(Ride::getDepartureTime));
        return matches;
    }

    /** Ride.editRide keeps the passenger limit fixed, so a different limit is rejected. */
    private void editRide(User me, Ride ride, JsonObject in) throws SQLException {
        JsonObject pickup = requireObject(in, "pickup");
        JsonObject destination = requireObject(in, "destination");
        if (in.has("passengerLimit") && !in.get("passengerLimit").isJsonNull()
                && requireInt(in, "passengerLimit") != ride.getPassengerLimit()) {
            throw new IllegalArgumentException("The passenger limit can't be changed after the carpool is created.");
        }
        me.requireLoggedIn();
        List<User> toNotify = ride.editRide(me, coordinate(pickup), coordinate(destination),
                departure(requireString(in, "departure")));
        placeNames.put(ride.getRideId(), new String[] {
                cleanName(optionalString(pickup, "name"), "Pickup"),
                cleanName(optionalString(destination, "name"), "Destination")});
        for (User member : toNotify) {
            notifyUser(member, label(ride) + " was edited. Check the new details.");
        }
    }

    /** Creator cancels: members and pending requesters are notified, and the chat closes. */
    private void cancelRide(User me, Ride ride) throws SQLException {
        me.requireLoggedIn();
        List<User> members = ride.getRiders();
        for (User u : ride.cancelRide(me)) {
            if (members.contains(u)) {
                notifyUser(u, label(ride) + " was cancelled by the creator.");
            } else {
                notifyUser(u, label(ride) + " was cancelled, so your request was closed.");
            }
        }
        if (chatServer != null) {
            chatServer.closeRoom(ride);
        }
    }

    /** A rider leaves: the seat reopens, the creator is notified, their chat connection closes. */
    private void leaveRide(User me, Ride ride) throws SQLException {
        me.requireLoggedIn();
        ride.leaveRide(me);
        notifyUser(ride.getCreator(), fullName(me) + " left " + label(ride) + ".");
        if (chatServer != null) {
            Chatroom room = chatServer.getRoom(ride.getRideId());
            if (room != null) {
                room.removeUser(me);
            }
        }
    }

    private JsonObject myCarpools(User me) {
        List<Ride> created = new ArrayList<>();
        List<Ride> joined = new ArrayList<>();
        JsonArray incoming = new JsonArray();
        for (Ride ride : rides.values()) {
            if (Ride.STATUS_CANCELLED.equals(ride.getStatus()) || !ride.isMember(me)) {
                continue;
            }
            if (ride.getCreator().equals(me)) {
                created.add(ride);
                for (JoinRequest r : ride.getPendingRequests()) {
                    if (r.getStatus() == JoinRequest.Status.PENDING) {
                        incoming.add(requestJson(r));
                    }
                }
            } else {
                joined.add(ride);
            }
        }
        created.sort(Comparator.comparing(Ride::getDepartureTime));
        joined.sort(Comparator.comparing(Ride::getDepartureTime));

        JsonArray pending = new JsonArray();
        for (JoinRequest r : me.getJoinRequests()) {
            if (r.getStatus() == JoinRequest.Status.PENDING) {
                JsonObject item = new JsonObject();
                item.add("request", requestJson(r));
                item.add("ride", rideJson(r.getRide(), me));
                pending.add(item);
            }
        }

        JsonObject out = new JsonObject();
        out.add("created", rideList(created, me));
        out.add("joined", rideList(joined, me));
        out.add("pending", pending);
        out.add("incoming", incoming);
        return out;
    }

    // =====================================================================
    // Saving and loading (Supabase tables from sql/carpools_tables.sql)
    // =====================================================================

    private static Connection openDatabase() throws SQLException {
        String url = System.getenv("SUPABASE_DB_URL");
        if (url == null || url.isBlank()) {
            throw new SQLException("Environment variable SUPABASE_DB_URL is not set.");
        }
        if (url.startsWith("jdbc:postgresql:")) {
            try {
                Class.forName("org.postgresql.Driver");    // see User.getConnection()
            } catch (ClassNotFoundException e) {
                throw new SQLException("postgresql-42.7.15.jar is missing from the classpath.", e);
            }
        }
        return DriverManager.getConnection(url, System.getenv("SUPABASE_DB_USER"), System.getenv("SUPABASE_DB_PASSWORD"));
    }

    /**
     * Saves a carpool as it is now: its row, its members, and every join request for it.
     * All in one transaction, so the tables never disagree with each other.
     */
    private void saveRide(Ride ride) throws SQLException {
        if (!saveToDatabase) {
            return;
        }
        String[] names = namesFor(ride);
        List<User> riders = ride.getRiders();
        try (Connection conn = openDatabase()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement stmt = conn.prepareStatement(
                        "insert into carpools (ride_id, creator_id, pickup_name, pickup_lat, pickup_lng, "
                                + "destination_name, destination_lat, destination_lng, departure_time, estimated_minutes, "
                                + "capacity, seats_available, status) "
                                + "values (?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                                + "on conflict (ride_id) do update set pickup_name = excluded.pickup_name, "
                                + "pickup_lat = excluded.pickup_lat, pickup_lng = excluded.pickup_lng, "
                                + "destination_name = excluded.destination_name, destination_lat = excluded.destination_lat, "
                                + "destination_lng = excluded.destination_lng, departure_time = excluded.departure_time, "
                                + "seats_available = excluded.seats_available, status = excluded.status")) {
                    stmt.setString(1, ride.getRideId());
                    stmt.setString(2, ride.getCreator().getUserID());
                    stmt.setString(3, names[0]);
                    stmt.setDouble(4, ride.getPickup().latitude);
                    stmt.setDouble(5, ride.getPickup().longitude);
                    stmt.setString(6, names[1]);
                    stmt.setDouble(7, ride.getDestination().latitude);
                    stmt.setDouble(8, ride.getDestination().longitude);
                    stmt.setObject(9, ride.getDepartureTime().atZone(ZoneId.systemDefault()).toOffsetDateTime());
                    if (ride.getEstimatedRideTime() == null) {
                        stmt.setNull(10, java.sql.Types.INTEGER);
                    } else {
                        stmt.setInt(10, (int) ride.getEstimatedRideTime().toMinutes());
                    }
                    stmt.setInt(11, ride.getPassengerLimit());
                    stmt.setInt(12, ride.getSeatsAvail());
                    stmt.setString(13, ride.getStatus());
                    stmt.executeUpdate();
                }

                // Members: remove anyone who left, add anyone new (keeping the others' join times).
                UUID[] memberIds = new UUID[riders.size()];
                for (int i = 0; i < riders.size(); i++) {
                    memberIds[i] = UUID.fromString(riders.get(i).getUserID());
                }
                try (PreparedStatement stmt = conn.prepareStatement(
                        "delete from carpool_members where ride_id = ?::uuid and user_id <> all (?)")) {
                    stmt.setString(1, ride.getRideId());
                    stmt.setArray(2, conn.createArrayOf("uuid", memberIds));
                    stmt.executeUpdate();
                }
                try (PreparedStatement stmt = conn.prepareStatement(
                        "insert into carpool_members (ride_id, user_id, role, joined_at) "
                                + "values (?::uuid, ?::uuid, ?, clock_timestamp()) on conflict (ride_id, user_id) do nothing")) {
                    for (User rider : riders) {
                        stmt.setString(1, ride.getRideId());
                        stmt.setString(2, rider.getUserID());
                        if (rider.equals(ride.getCreator())) {
                            stmt.setString(3, "creator");
                        } else {
                            stmt.setString(3, "rider");
                        }
                        stmt.executeUpdate();
                    }
                }

                for (JoinRequest r : requests.values()) {
                    if (r.getRide() == ride) {
                        saveRequest(conn, r);
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        }
    }

    /** After an accept: the student's other requests were withdrawn, on other carpools too. */
    private void saveRequestsOf(User student) throws SQLException {
        if (!saveToDatabase) {
            return;
        }
        try (Connection conn = openDatabase()) {
            for (JoinRequest r : requests.values()) {
                if (r.getRequester().equals(student)) {
                    saveRequest(conn, r);
                }
            }
        }
    }

    private static void saveRequest(Connection conn, JoinRequest r) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(
                "insert into join_requests (request_id, ride_id, requester_id, status, created_at) "
                        + "values (?::uuid, ?::uuid, ?::uuid, ?, ?) "
                        + "on conflict (request_id) do update set status = excluded.status")) {
            stmt.setString(1, r.getRequestId());
            stmt.setString(2, r.getRide().getRideId());
            stmt.setString(3, r.getRequester().getUserID());
            stmt.setString(4, r.getStatus().name().toLowerCase(Locale.ROOT));
            stmt.setObject(5, OffsetDateTime.ofInstant(Instant.ofEpochMilli(r.getCreatedAtTimestamp()), ZoneId.systemDefault()));
            stmt.executeUpdate();
        }
    }

    private void saveNotification(JsonObject n) throws SQLException {
        if (!saveToDatabase) {
            return;
        }
        try (Connection conn = openDatabase();
             PreparedStatement stmt = conn.prepareStatement(
                     "insert into notifications (notification_id, user_id, text, created_at, is_read) "
                             + "values (?::uuid, ?::uuid, ?, ?, ?)")) {
            stmt.setString(1, n.get("id").getAsString());
            stmt.setString(2, n.get("userId").getAsString());
            stmt.setString(3, n.get("text").getAsString());
            stmt.setObject(4, OffsetDateTime.ofInstant(Instant.parse(n.get("createdAt").getAsString()), ZoneId.systemDefault()));
            stmt.setBoolean(5, n.get("read").getAsBoolean());
            stmt.executeUpdate();
        }
    }

    private void saveNotificationsRead(String userId) throws SQLException {
        if (!saveToDatabase) {
            return;
        }
        try (Connection conn = openDatabase();
             PreparedStatement stmt = conn.prepareStatement(
                     "update notifications set is_read = true where user_id = ?::uuid and is_read = false")) {
            stmt.setString(1, userId);
            stmt.executeUpdate();
        }
    }

    /** Called once by init(): rebuilds every carpool that isn't cancelled, its pending requests, and notifications. */
    private void loadFromDatabase() throws SQLException {
        int rideCount = 0;
        int requestCount = 0;
        int noteCount = 0;
        try (Connection conn = openDatabase()) {
            // Members of every carpool, creator first, then in the order they joined.
            Map<String, List<String>> membersByRide = new HashMap<>();
            try (PreparedStatement stmt = conn.prepareStatement(
                    "select m.ride_id, m.user_id from carpool_members m join carpools c on c.ride_id = m.ride_id "
                            + "where c.status <> 'cancelled' order by m.ride_id, (m.role = 'creator') desc, m.joined_at");
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    membersByRide.computeIfAbsent(rs.getString("ride_id"), k -> new ArrayList<>()).add(rs.getString("user_id"));
                }
            }

            try (PreparedStatement stmt = conn.prepareStatement(
                    "select * from carpools where status <> 'cancelled' order by departure_time");
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    String rideId = rs.getString("ride_id");
                    try {
                        List<User> riders = new ArrayList<>();
                        for (String userId : membersByRide.getOrDefault(rideId, new ArrayList<>())) {
                            User rider = loadUser(userId);
                            if (rider != null) {
                                riders.add(rider);
                            }
                        }
                        Duration estimate = null;
                        int minutes = rs.getInt("estimated_minutes");
                        if (!rs.wasNull()) {
                            estimate = Duration.ofMinutes(minutes);
                        }
                        LocalDateTime departure = rs.getObject("departure_time", OffsetDateTime.class)
                                .atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
                        Ride ride = Ride.fromDatabase(rideId, loadUser(rs.getString("creator_id")),
                                new Coordinate(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                                new Coordinate(rs.getDouble("destination_lat"), rs.getDouble("destination_lng")),
                                departure, rs.getInt("capacity"), estimate, rs.getInt("seats_available"),
                                rs.getString("status"), riders);
                        for (User rider : riders) {
                            rider.addRide(ride);
                        }
                        rides.put(rideId, ride);
                        placeNames.put(rideId, new String[] {rs.getString("pickup_name"), rs.getString("destination_name")});
                        rideCount++;
                    } catch (RuntimeException e) {
                        logLine("RideOn: skipped saved carpool " + rideId + ": " + e.getMessage());
                    }
                }
            }

            try (PreparedStatement stmt = conn.prepareStatement(
                    "select * from join_requests where status = 'pending' order by created_at");
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    Ride ride = rides.get(rs.getString("ride_id"));
                    User requester = loadUser(rs.getString("requester_id"));
                    if (ride == null || requester == null) {
                        continue;
                    }
                    try {
                        JoinRequest r = new JoinRequest(rs.getString("request_id"), ride, requester,
                                JoinRequest.Status.PENDING, rs.getObject("created_at", OffsetDateTime.class).toInstant().toEpochMilli());
                        ride.restorePendingRequest(r);
                        requester.addJoinRequest(r);
                        requests.put(r.getRequestId(), r);
                        requestCount++;
                    } catch (RuntimeException e) {
                        logLine("RideOn: skipped saved request " + rs.getString("request_id") + ": " + e.getMessage());
                    }
                }
            }

            try (PreparedStatement stmt = conn.prepareStatement(
                    "select * from notifications order by created_at");
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    JsonObject n = new JsonObject();
                    n.addProperty("id", rs.getString("notification_id"));
                    n.addProperty("userId", rs.getString("user_id"));
                    n.addProperty("text", rs.getString("text"));
                    n.addProperty("createdAt", rs.getObject("created_at", OffsetDateTime.class).toInstant().toString());
                    n.addProperty("read", rs.getBoolean("is_read"));
                    notificationsFor(rs.getString("user_id")).add(n);
                    noteCount++;
                }
            }
        }
        logLine("RideOn: loaded " + rideCount + " carpools, " + requestCount + " pending requests, and "
                + noteCount + " notifications from the database.");
    }

    /** The one shared User object for this id (loading it from the users table the first time). */
    private User loadUser(String userId) throws SQLException {
        User known = users.get(userId);
        if (known != null) {
            return known;
        }
        User loaded = User.findByID(userId);
        if (loaded == null) {
            return null;
        }
        return users.computeIfAbsent(userId, id -> loaded);
    }

    // =====================================================================
    // Notifications (stored as the JSON the frontend gets)
    // =====================================================================

    private void notifyUser(User recipient, String text) throws SQLException {
        JsonObject n = new JsonObject();
        n.addProperty("id", UUID.randomUUID().toString());
        n.addProperty("userId", recipient.getUserID());
        n.addProperty("text", text);
        n.addProperty("createdAt", Instant.now().toString());
        n.addProperty("read", false);
        notificationsFor(recipient.getUserID()).add(n);
        saveNotification(n);
    }

    private List<JsonObject> notificationsFor(String userId) {
        return notifications.computeIfAbsent(userId, id -> new CopyOnWriteArrayList<>());
    }

    /** e.g. "the carpool to LAX on Fri 12/5 at 5:30 PM" */
    private String label(Ride ride) {
        return "the carpool to " + namesFor(ride)[1] + " on " + ride.getDepartureTime().format(LABEL_TIME);
    }

    private static String fullName(User user) {
        return user.getFirstName() + " " + user.getLastName();
    }

    // =====================================================================
    // JSON out
    // =====================================================================

    private JsonObject publicUserJson(User user) {
        JsonObject out = new JsonObject();
        out.addProperty("id", user.getUserID());
        out.addProperty("username", user.getUsername());
        out.addProperty("firstName", user.getFirstName());
        out.addProperty("lastName", user.getLastName());
        return out;
    }

    /** Your own account: the public fields plus your email. */
    private JsonObject privateUserJson(User user) {
        JsonObject out = publicUserJson(user);
        out.addProperty("email", user.getEmail());
        return out;
    }

    private String[] namesFor(Ride ride) {
        String[] names = placeNames.get(ride.getRideId());
        if (names == null) {
            return new String[] {"Pickup", "Destination"};
        }
        return names;
    }

    private static JsonObject placeJson(String name, Coordinate c) {
        JsonObject out = new JsonObject();
        out.addProperty("name", name);
        out.addProperty("lat", c.latitude);
        out.addProperty("lng", c.longitude);
        return out;
    }

    /** The frontend's Ride type, plus riders (names), seatsAvailable, canRequest, and myRequestId. */
    private JsonObject rideJson(Ride ride, User me) {
        String[] names = namesFor(ride);
        JsonObject out = new JsonObject();
        out.addProperty("id", ride.getRideId());
        out.addProperty("creatorId", ride.getCreator().getUserID());
        out.add("pickup", placeJson(names[0], ride.getPickup()));
        out.add("destination", placeJson(names[1], ride.getDestination()));
        out.addProperty("departure", ride.getDepartureTime().truncatedTo(ChronoUnit.SECONDS)
                .atZone(ZoneId.systemDefault()).toOffsetDateTime().toString());
        out.addProperty("passengerLimit", ride.getPassengerLimit());
        out.addProperty("seatsAvailable", ride.getSeatsAvail());
        out.addProperty("status", ride.getStatus());
        JsonArray riderIds = new JsonArray();
        JsonArray riders = new JsonArray();
        for (User rider : ride.getRiders()) {
            riderIds.add(rider.getUserID());
            riders.add(publicUserJson(rider));
        }
        out.add("riderIds", riderIds);
        out.add("riders", riders);
        out.addProperty("canRequest", ride.canRequestToJoin(me));
        for (JoinRequest r : me.getJoinRequests()) {
            if (r.getRide() == ride && r.getStatus() == JoinRequest.Status.PENDING) {
                out.addProperty("myRequestId", r.getRequestId());
            }
        }
        return out;
    }

    private JsonArray rideList(List<Ride> list, User me) {
        JsonArray out = new JsonArray();
        for (Ride ride : list) {
            out.add(rideJson(ride, me));
        }
        return out;
    }

    private JsonObject requestJson(JoinRequest r) {
        JsonObject out = new JsonObject();
        out.addProperty("id", r.getRequestId());
        out.addProperty("rideId", r.getRide().getRideId());
        out.addProperty("requesterId", r.getRequester().getUserID());
        out.add("requester", publicUserJson(r.getRequester()));
        out.addProperty("status", r.getStatus().name().toLowerCase(Locale.ROOT));
        out.addProperty("createdAt", Instant.ofEpochMilli(r.getCreatedAtTimestamp()).toString());
        return out;
    }

    private void send(HttpServletResponse response, int status, JsonElement body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        PrintWriter out = response.getWriter();
        out.write(gson.toJson(body));
        out.flush();
    }

    private void sendError(HttpServletResponse response, int status, String message) throws IOException {
        JsonObject out = new JsonObject();
        if (message == null || message.isBlank()) {
            out.addProperty("error", "Request failed.");
        } else {
            out.addProperty("error", message);
        }
        send(response, status, out);
    }

    private static void sendNoContent(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    // =====================================================================
    // Request parsing
    // =====================================================================

    private static String[] splitPath(String path) {
        if (path == null) {
            return new String[0];
        }
        String trimmed = path.trim();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            return new String[0];
        }
        return trimmed.split("/");
    }

    private static JsonObject readJson(HttpServletRequest request) throws IOException {
        StringBuilder sb = new StringBuilder();
        BufferedReader reader = request.getReader();
        char[] buffer = new char[4096];
        int read = reader.read(buffer);
        while (read != -1) {
            sb.append(buffer, 0, read);
            if (sb.length() > MAX_BODY_CHARS) {
                throw new IllegalArgumentException("Request body is too large.");
            }
            read = reader.read(buffer);
        }
        String body = sb.toString();
        if (body.isBlank()) {
            throw new IllegalArgumentException("The request body must be a JSON object.");
        }
        JsonElement parsed = JsonParser.parseString(body);
        if (!parsed.isJsonObject()) {
            throw new IllegalArgumentException("The request body must be a JSON object.");
        }
        return parsed.getAsJsonObject();
    }

    private static JsonObject requireObject(JsonObject in, String name) {
        JsonElement value = in.get(name);
        if (value == null || !value.isJsonObject()) {
            throw new IllegalArgumentException("Missing " + name + ".");
        }
        return value.getAsJsonObject();
    }

    private static String requireString(JsonObject in, String name) {
        String value = optionalString(in, name);
        if (value == null) {
            throw new IllegalArgumentException("Missing " + name + ".");
        }
        return value;
    }

    private static String optionalString(JsonObject in, String name) {
        JsonElement value = in.get(name);
        if (value == null || !value.isJsonPrimitive()) {
            return null;
        }
        return value.getAsString();
    }

    private static double requireNumber(JsonObject in, String name) {
        JsonElement value = in.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Missing " + name + ".");
        }
        return value.getAsDouble();
    }

    private static int requireInt(JsonObject in, String name) {
        double number = requireNumber(in, name);
        if (number != Math.rint(number)) {
            throw new IllegalArgumentException(name + " must be a whole number.");
        }
        return (int) number;
    }

    private static Coordinate coordinate(JsonObject place) {
        return new Coordinate(requireNumber(place, "lat"), requireNumber(place, "lng"));
    }

    /** "2026-12-05T01:30:00.000Z" (JavaScript's toISOString) -> campus-time LocalDateTime. */
    private static LocalDateTime departure(String iso) {
        try {
            return OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid timeslot");
        }
    }

    private static Coordinate queryCoordinate(HttpServletRequest request, String latKey, String lngKey) {
        String lat = request.getParameter(latKey);
        String lng = request.getParameter(lngKey);
        if (lat == null || lng == null || lat.isBlank() || lng.isBlank()) {
            return null;
        }
        try {
            return new Coordinate(Double.parseDouble(lat), Double.parseDouble(lng));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(latKey + " and " + lngKey + " must be numbers.");
        }
    }

    private static LocalDate queryDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return LocalDate.parse(value.trim());
    }

    private static LocalTime queryTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return LocalTime.parse(value.trim());
    }

    private static String cleanName(String name, String fallback) {
        if (name == null || name.isBlank()) {
            return fallback;
        }
        String trimmed = name.trim();
        if (trimmed.length() > 200) {
            return trimmed.substring(0, 200);
        }
        return trimmed;
    }

    private static double deviation(Ride ride, Coordinate pickup, Coordinate destination) {
        double total = 0;
        if (pickup != null) {
            total += RideSearch.distanceKm(pickup, ride.getPickup());
        }
        if (destination != null) {
            total += RideSearch.distanceKm(destination, ride.getDestination());
        }
        return total;
    }
}