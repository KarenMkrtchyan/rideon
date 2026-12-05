import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The REST API end to end, the way the frontend will call it: each call() is one HTTP request
 * sent through ApiServlet.service(), with real User, Ride, and JoinRequest underneath,
 * TestSupport.FakeAuth for Supabase Auth, and TestSupport.FakeDb for the database.
 */
public class ApiServletTest {

    // USC, a spot about 1 km away, and LAX
    private static final double[] USC = {34.0224, -118.2851};
    private static final double[] NEAR_USC = {34.0300, -118.2780};
    private static final double[] LAX = {33.9416, -118.4085};
    private static final double[] PASADENA = {34.1478, -118.1445};

    private ApiServlet servlet;
    private ChatServer chat;

    @BeforeEach
    void setUp() throws Exception {
        TestSupport.FakeDb.reset();
        servlet = new ApiServlet();        // not init(): tests don't start the chat server on 8081
    }

    @AfterEach
    void tearDown() {
        if (chat != null) {
            chat.stop();
        }
    }

    // =====================================================================
    // Helpers: one call = one HTTP request
    // =====================================================================

    private static final class Reply {
        final int status;
        final JsonElement json;

        Reply(int status, String body) {
            this.status = status;
            if (body.isEmpty()) {
                this.json = null;
            } else {
                this.json = JsonParser.parseString(body);
            }
        }

        JsonObject obj() {
            return json.getAsJsonObject();
        }

        JsonArray arr() {
            return json.getAsJsonArray();
        }

        String error() {
            return obj().get("error").getAsString();
        }
    }

    private Reply call(String method, String path, String token, String body) {
        return call(method, path, token, body, null);
    }

    /** Sends one fake HTTP request through ApiServlet.service() and returns the reply. */
    private Reply call(String method, String path, String token, String body, Map<String, String> query) {
        String auth = null;
        if (token != null) {
            auth = "Bearer " + token;
        }
        String requestBody = "";
        if (body != null) {
            requestBody = body;
        }
        final String authHeader = auth;
        final String bodyText = requestBody;
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, m, args) -> {
                    switch (m.getName()) {
                        case "getMethod":
                            return method;
                        case "getPathInfo":
                            return path;
                        case "getHeader":
                            if ("Authorization".equalsIgnoreCase((String) args[0])) {
                                return authHeader;
                            }
                            return null;
                        case "getReader":
                            return new BufferedReader(new StringReader(bodyText));
                        case "getParameter":
                            if (query == null) {
                                return null;
                            }
                            return query.get((String) args[0]);
                        default:
                            return null;
                    }
                });
        int[] status = {200};
        StringWriter out = new StringWriter();
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {HttpServletResponse.class}, (proxy, m, args) -> {
                    if (m.getName().equals("setStatus")) {
                        status[0] = (Integer) args[0];
                    } else if (m.getName().equals("getWriter")) {
                        return new PrintWriter(out);
                    }
                    return null;
                });
        try {
            servlet.service(request, response);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return new Reply(status[0], out.toString());
    }

    private static String json(Object... keyValues) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < keyValues.length; i += 2) {
            Object v = keyValues[i + 1];
            if (v instanceof Number) {
                o.addProperty((String) keyValues[i], (Number) v);
            } else if (v instanceof JsonElement) {
                o.add((String) keyValues[i], (JsonElement) v);
            } else {
                o.addProperty((String) keyValues[i], (String) v);
            }
        }
        return o.toString();
    }

    private static JsonObject place(String name, double[] at) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("lat", at[0]);
        o.addProperty("lng", at[1]);
        return o;
    }

    private static String tomorrowIso() {
        return Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES).toString();
    }

    /** Signs up and verifies through the API; returns the session token. */
    private String newStudent(String name) {
        String email = name + "@usc.edu";
        Reply signup = call("POST", "/auth/signup", null, json("username", name, "email", email,
                "password", "password123", "firstName", cap(name), "lastName", "Trojan"));
        assertEquals(201, signup.status, "signup: " + signup.json);
        Reply verify = call("POST", "/auth/verify", null,
                json("email", email, "code", TestSupport.FakeAuth.codeFor(email)));
        assertEquals(200, verify.status, "verify: " + verify.json);
        return verify.obj().get("token").getAsString();
    }

    private static String cap(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private String createRide(String token, double[] from, double[] to, int limit) {
        Reply r = call("POST", "/rides", token, json("pickup", place("Start", from),
                "destination", place("LAX", to), "departure", tomorrowIso(), "passengerLimit", limit));
        assertEquals(201, r.status, "create: " + r.json);
        return r.obj().get("id").getAsString();
    }

    private String request(String token, String rideId) {
        Reply r = call("POST", "/rides/" + rideId + "/requests", token, null);
        assertEquals(201, r.status, "request: " + r.json);
        return r.obj().get("id").getAsString();
    }

    private JsonArray search(String token, Map<String, String> query) {
        Reply r = call("GET", "/rides", token, null, query);
        assertEquals(200, r.status, "search: " + r.json);
        return r.arr();
    }

    private static boolean containsRide(JsonArray rides, String rideId) {
        for (JsonElement e : rides) {
            if (e.getAsJsonObject().get("id").getAsString().equals(rideId)) {
                return true;
            }
        }
        return false;
    }

    private JsonArray notifications(String token) {
        return call("GET", "/notifications", token, null).arr();
    }

    private static boolean anyContains(JsonArray notes, String text) {
        for (JsonElement e : notes) {
            if (e.getAsJsonObject().get("text").getAsString().contains(text)) {
                return true;
            }
        }
        return false;
    }

    // =====================================================================
    // Basics and auth
    // =====================================================================

    @Test
    void browserPreflightIsAllowed() {
        assertEquals(204, call("OPTIONS", "/rides", null, null).status);
    }

    @Test
    void healthNeedsNoLogin() {
        Reply r = call("GET", "/health", null, null);
        assertEquals(200, r.status);
        assertTrue(r.obj().get("ok").getAsBoolean());
    }

    @Test
    void everythingElseNeedsAValidToken() {
        assertEquals(401, call("GET", "/me", null, null).status);
        assertEquals(401, call("GET", "/rides", "forged-token", null).status);
        assertEquals(401, call("GET", "/my-carpools", " ", null).status);
    }

    @Test
    void signupVerifyAndMe() {
        String token = newStudent("tommy");
        Reply me = call("GET", "/me", token, null);
        assertEquals(200, me.status);
        assertEquals("Tommy", me.obj().get("firstName").getAsString());
        assertEquals("tommy@usc.edu", me.obj().get("email").getAsString());
    }

    /** Black box tests 7 and 8. */
    @Test
    void signupRejectsDuplicatesAndNonSchoolEmails() {
        newStudent("taken");
        Reply dup = call("POST", "/auth/signup", null, json("username", "taken", "email", "other@usc.edu",
                "password", "password123", "firstName", "A", "lastName", "B"));
        assertEquals(400, dup.status);
        assertEquals("Username is already taken.", dup.error());
        Reply gmail = call("POST", "/auth/signup", null, json("username", "g", "email", "g@gmail.com",
                "password", "password123", "firstName", "A", "lastName", "B"));
        assertEquals(400, gmail.status);
        assertTrue(gmail.error().contains("usc.edu"));
    }

    /** Black box tests 1, 5, 6. */
    @Test
    void loginByEmail() {
        newStudent("loginer");
        Reply ok = call("POST", "/auth/login", null, json("email", "loginer@usc.edu", "password", "password123"));
        assertEquals(200, ok.status);
        assertNotNull(ok.obj().get("token").getAsString());
        assertEquals("loginer", ok.obj().getAsJsonObject("user").get("username").getAsString());

        Reply wrong = call("POST", "/auth/login", null, json("email", "loginer@usc.edu", "password", "nope-nope"));
        assertEquals(401, wrong.status);
        assertEquals("Invalid Login", wrong.error());
        Reply unknown = call("POST", "/auth/login", null, json("email", "ghost@usc.edu", "password", "password123"));
        assertEquals(401, unknown.status);
        assertEquals("Invalid Login", unknown.error());
    }

    @Test
    void unverifiedStudentsCantLogIn() {
        call("POST", "/auth/signup", null, json("username", "slow", "email", "slow@usc.edu",
                "password", "password123", "firstName", "S", "lastName", "L"));
        Reply r = call("POST", "/auth/login", null, json("email", "slow@usc.edu", "password", "password123"));
        assertEquals(403, r.status);
        assertTrue(r.error().contains("verify"));
        assertEquals(400, call("POST", "/auth/verify", null, json("email", "slow@usc.edu", "code", "nope")).status);
        assertEquals(204, call("POST", "/auth/resend", null, json("email", "slow@usc.edu")).status);
    }

    @Test
    void logoutEndsTheToken() {
        String token = newStudent("bye");
        assertEquals(200, call("GET", "/me", token, null).status);
        assertEquals(204, call("POST", "/auth/logout", token, null).status);
        assertEquals(401, call("GET", "/me", token, null).status);
    }

    @Test
    void badRequestsGetClearErrors() {
        String token = newStudent("oops");
        assertEquals(404, call("GET", "/nope", token, null).status);
        assertEquals(404, call("GET", "/rides/no-such-ride", token, null).status);
        assertEquals(404, call("POST", "/requests/no-such-request/accept", token, null).status);
        assertEquals(400, call("POST", "/rides", token, "{not json").status);
        assertEquals(400, call("POST", "/rides", token, "{}").status);
        assertEquals(404, call("GET", "/auth/login", null, null).status);
    }

    // =====================================================================
    // Rides
    // =====================================================================

    @Test
    void createRideAndReadItBack() {
        String alice = newStudent("alice");
        String rideId = createRide(alice, USC, LAX, 4);
        JsonObject ride = call("GET", "/rides/" + rideId, alice, null).obj();
        assertEquals("open", ride.get("status").getAsString());
        assertEquals(4, ride.get("passengerLimit").getAsInt());
        assertEquals(3, ride.get("seatsAvailable").getAsInt());
        assertEquals("LAX", ride.getAsJsonObject("destination").get("name").getAsString());
        assertEquals(1, ride.getAsJsonArray("riders").size());
        assertEquals("Alice", ride.getAsJsonArray("riders").get(0).getAsJsonObject().get("firstName").getAsString());
        assertFalse(ride.get("canRequest").getAsBoolean(), "the creator can't request their own ride");
    }

    /** Black box tests 2, 10, 12. */
    @Test
    void createRideValidatesLimitAndTime() {
        String alice = newStudent("alice");
        Reply tooBig = call("POST", "/rides", alice, json("pickup", place("A", USC), "destination", place("B", LAX),
                "departure", tomorrowIso(), "passengerLimit", 7));
        assertEquals(400, tooBig.status);
        Reply tooSmall = call("POST", "/rides", alice, json("pickup", place("A", USC), "destination", place("B", LAX),
                "departure", tomorrowIso(), "passengerLimit", 1));
        assertEquals(400, tooSmall.status);
        Reply past = call("POST", "/rides", alice, json("pickup", place("A", USC), "destination", place("B", LAX),
                "departure", "2020-01-01T10:00:00Z", "passengerLimit", 3));
        assertEquals(400, past.status);
        assertEquals("Invalid timeslot", past.error());
    }

    /** Black box test 3. */
    @Test
    void searchFiltersByPinsDateAndTime() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        String toLax = createRide(alice, USC, LAX, 3);
        String fromPasadena = createRide(alice, PASADENA, LAX, 3);

        JsonArray all = search(bob, null);
        assertTrue(containsRide(all, toLax) && containsRide(all, fromPasadena));

        Map<String, String> nearUsc = new HashMap<>();
        nearUsc.put("pickupLat", String.valueOf(NEAR_USC[0]));
        nearUsc.put("pickupLng", String.valueOf(NEAR_USC[1]));
        JsonArray near = search(bob, nearUsc);
        assertTrue(containsRide(near, toLax));
        assertFalse(containsRide(near, fromPasadena), "Pasadena is more than 3 km from the pin");

        LocalDate tomorrow = Instant.now().plus(1, ChronoUnit.DAYS).atZone(ZoneId.systemDefault()).toLocalDate();
        Map<String, String> wrongDay = new HashMap<>();
        wrongDay.put("date", tomorrow.plusDays(1).toString());
        assertEquals(0, search(bob, wrongDay).size());
        Map<String, String> rightDay = new HashMap<>();
        rightDay.put("date", tomorrow.toString());
        rightDay.put("earliestTime", "00:00");
        assertEquals(2, search(bob, rightDay).size());

        Map<String, String> badDate = new HashMap<>();
        badDate.put("date", "tomorrow");
        assertEquals(400, call("GET", "/rides", bob, null, badDate).status);
    }

    @Test
    void editNotifiesRidersAndKeepsTheLimit() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        String rideId = createRide(alice, USC, LAX, 3);
        call("POST", "/requests/" + request(bob, rideId) + "/accept", alice, null);

        String body = json("pickup", place("Village", NEAR_USC), "destination", place("LAX T4", LAX),
                "departure", tomorrowIso(), "passengerLimit", 3);
        assertEquals(403, call("PUT", "/rides/" + rideId, bob, body).status, "only the creator edits");
        Reply edited = call("PUT", "/rides/" + rideId, alice, body);
        assertEquals(200, edited.status, "edit: " + edited.json);
        assertEquals("Village", edited.obj().getAsJsonObject("pickup").get("name").getAsString());
        assertTrue(anyContains(notifications(bob), "was edited"));

        String newLimit = json("pickup", place("Village", NEAR_USC), "destination", place("LAX", LAX),
                "departure", tomorrowIso(), "passengerLimit", 5);
        assertEquals(400, call("PUT", "/rides/" + rideId, alice, newLimit).status);
    }

    // =====================================================================
    // Requests and seats
    // =====================================================================

    @Test
    void requestAcceptFlowUpdatesSeatsAndNotifiesEveryone() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        String rideId = createRide(alice, USC, LAX, 3);

        JsonObject beforeRequest = call("GET", "/rides/" + rideId, bob, null).obj();
        assertTrue(beforeRequest.get("canRequest").getAsBoolean());

        String requestId = request(bob, rideId);
        assertTrue(anyContains(notifications(alice), "Bob Trojan asked to join"));
        JsonObject afterRequest = call("GET", "/rides/" + rideId, bob, null).obj();
        assertFalse(afterRequest.get("canRequest").getAsBoolean(), "Request button hidden once requested");
        assertEquals(requestId, afterRequest.get("myRequestId").getAsString());
        assertEquals(409, call("POST", "/rides/" + rideId + "/requests", bob, null).status, "no double requests");

        JsonObject aliceView = call("GET", "/my-carpools", alice, null).obj();
        assertEquals(1, aliceView.getAsJsonArray("incoming").size());
        assertEquals("Bob", aliceView.getAsJsonArray("incoming").get(0).getAsJsonObject()
                .getAsJsonObject("requester").get("firstName").getAsString());
        JsonObject bobView = call("GET", "/my-carpools", bob, null).obj();
        assertEquals(1, bobView.getAsJsonArray("pending").size());

        assertEquals(403, call("POST", "/requests/" + requestId + "/accept", bob, null).status,
                "only the creator accepts");
        assertEquals(204, call("POST", "/requests/" + requestId + "/accept", alice, null).status);

        JsonObject ride = call("GET", "/rides/" + rideId, alice, null).obj();
        assertEquals(1, ride.get("seatsAvailable").getAsInt());
        assertEquals(2, ride.getAsJsonArray("riderIds").size());
        assertTrue(anyContains(notifications(bob), "You're in!"));
        JsonObject bobAfter = call("GET", "/my-carpools", bob, null).obj();
        assertEquals(1, bobAfter.getAsJsonArray("joined").size());
        assertEquals(0, bobAfter.getAsJsonArray("pending").size());
        assertEquals(409, call("POST", "/requests/" + requestId + "/accept", alice, null).status,
                "can't accept twice");
    }

    /** Requirement: once approved for one carpool, the student's other requests are withdrawn. */
    @Test
    void acceptingWithdrawsTheStudentsOtherRequests() {
        String alice = newStudent("alice");
        String carol = newStudent("carol");
        String bob = newStudent("bob");
        String first = createRide(alice, USC, LAX, 3);
        String second = createRide(carol, USC, LAX, 3);
        String toFirst = request(bob, first);
        String toSecond = request(bob, second);

        assertEquals(204, call("POST", "/requests/" + toFirst + "/accept", alice, null).status);
        assertEquals(0, call("GET", "/my-carpools", carol, null).obj().getAsJsonArray("incoming").size());
        assertEquals(409, call("POST", "/requests/" + toSecond + "/accept", carol, null).status);
    }

    /** Black box test 13. */
    @Test
    void declineNotifiesAndKeepsSeats() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        String rideId = createRide(alice, USC, LAX, 3);
        String requestId = request(bob, rideId);
        assertEquals(204, call("POST", "/requests/" + requestId + "/decline", alice, null).status);
        assertTrue(anyContains(notifications(bob), "was declined"));
        assertEquals(2, call("GET", "/rides/" + rideId, bob, null).obj().get("seatsAvailable").getAsInt());
    }

    @Test
    void onlyTheRequesterCanWithdraw() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        String rideId = createRide(alice, USC, LAX, 3);
        String requestId = request(bob, rideId);
        assertEquals(403, call("POST", "/requests/" + requestId + "/withdraw", alice, null).status);
        assertEquals(204, call("POST", "/requests/" + requestId + "/withdraw", bob, null).status);
        assertEquals(0, call("GET", "/my-carpools", alice, null).obj().getAsJsonArray("incoming").size());
    }

    @Test
    void fullRidesLeaveTheMapAndComeBackWhenSomeoneLeaves() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        String dan = newStudent("dan");
        String rideId = createRide(alice, USC, LAX, 2);              // one free seat
        call("POST", "/requests/" + request(bob, rideId) + "/accept", alice, null);

        assertEquals("full", call("GET", "/rides/" + rideId, alice, null).obj().get("status").getAsString());
        assertFalse(containsRide(search(dan, null), rideId), "full rides are hidden");

        assertEquals(409, call("POST", "/rides/" + rideId + "/leave", alice, null).status, "creator can't leave");
        assertEquals(204, call("POST", "/rides/" + rideId + "/leave", bob, null).status);
        assertTrue(anyContains(notifications(alice), "Bob Trojan left"));
        assertTrue(containsRide(search(dan, null), rideId), "a seat opened, so it's back");
    }

    @Test
    void cancelNotifiesMembersAndRequestersAndHidesTheRide() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        String dan = newStudent("dan");
        String rideId = createRide(alice, USC, LAX, 4);
        call("POST", "/requests/" + request(bob, rideId) + "/accept", alice, null);
        request(dan, rideId);

        assertEquals(403, call("POST", "/rides/" + rideId + "/cancel", bob, null).status);
        assertEquals(204, call("POST", "/rides/" + rideId + "/cancel", alice, null).status);
        assertTrue(anyContains(notifications(bob), "was cancelled by the creator"));
        assertTrue(anyContains(notifications(dan), "your request was closed"));
        assertFalse(containsRide(search(dan, null), rideId));
        assertEquals(0, call("GET", "/my-carpools", alice, null).obj().getAsJsonArray("created").size());
        assertEquals(0, call("GET", "/my-carpools", dan, null).obj().getAsJsonArray("pending").size());
    }

    @Test
    void notificationsCanBeMarkedRead() {
        String alice = newStudent("alice");
        String bob = newStudent("bob");
        request(bob, createRide(alice, USC, LAX, 3));
        JsonArray before = notifications(alice);
        assertEquals(1, before.size());
        assertFalse(before.get(0).getAsJsonObject().get("read").getAsBoolean());
        assertEquals(204, call("POST", "/notifications/read", alice, null).status);
        assertTrue(notifications(alice).get(0).getAsJsonObject().get("read").getAsBoolean());
        assertEquals(0, notifications(bob).size(), "notifications are per student");
    }

    @Test
    void usersEndpointShowsPublicInfoOnly() {
        String alice = newStudent("alice");
        String bobToken = newStudent("bob");
        String bobId = call("GET", "/me", bobToken, null).obj().get("id").getAsString();
        JsonObject bob = call("GET", "/users/" + bobId, alice, null).obj();
        assertEquals("Bob", bob.get("firstName").getAsString());
        assertFalse(bob.has("email"), "other students' emails aren't shared");
        assertEquals(404, call("GET", "/users/" + java.util.UUID.randomUUID(), alice, null).status);
    }

    // =====================================================================
    // Chat integration
    // =====================================================================

    @Test
    void cancellingClosesTheChatAndChatFindsLiveRides() throws IOException {
        chat = new ChatServer(0, servlet::findRide);
        chat.start();
        servlet.useChatServer(chat);

        String alice = newStudent("alice");
        String rideId = createRide(alice, USC, LAX, 3);
        assertNotNull(chat.getOrCreateRoom(servlet.findRide(rideId)));
        assertNotNull(chat.getRoom(rideId));

        call("POST", "/rides/" + rideId + "/cancel", alice, null);
        assertNull(chat.getRoom(rideId), "cancelled ride's chatroom is closed");
    }

    @Test
    void sameTokenFromChatAndApiIsTheSameStudent() throws Exception {
        String token = newStudent("alice");
        String rideId = createRide(token, USC, LAX, 3);
        Ride ride = servlet.findRide(rideId);
        User fromChat = User.fromAccessToken(token);
        assertTrue(ride.canAccessChat(fromChat), "ChatServer's User for this token is a member");
    }
}
