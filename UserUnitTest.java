import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * User account rules against TestSupport.FakeAuth (Supabase Auth) and TestSupport.FakeDb
 * (the users table). UserTest covers the real Supabase.
 * Includes white box test 1 and black box tests 1, 5, 7, 8 from the testing plan.
 */
public class UserUnitTest {

    @BeforeEach
    void setUp() throws Exception {
        TestSupport.FakeDb.reset();
    }

    // ---------- sign up ----------

    /** White box test 1: the password goes to Supabase Auth and never into our users table. */
    @Test
    void registerNeverStoresThePasswordInTheUsersTable() throws Exception {
        User u = User.register("tommy", "tommy@usc.edu", "fighton123", "Tommy", "Trojan");
        Map<String, Object> row = TestSupport.FakeDb.users.get(u.getUserID());
        assertNotNull(row, "profile row saved");
        assertFalse(row.containsKey("password_hash"));
        assertFalse(row.containsKey("password_salt"));
        assertFalse(row.containsValue("fighton123"));
        assertTrue(TestSupport.FakeAuth.hasAccount("tommy@usc.edu"), "the account lives in Supabase Auth");
        assertEquals("Tommy", row.get("first_name"));
        assertEquals("Trojan", row.get("last_name"));
        assertEquals("Tommy Trojan", u.getFullName());
        assertFalse(u.isLoggedIn(), "new accounts start logged out");
        assertNotNull(TestSupport.FakeAuth.codeFor("tommy@usc.edu"), "a verification code was emailed");
    }

    @Test
    void registerValidatesInput() {
        assertThrows(IllegalArgumentException.class, () -> User.register(" ", "x@usc.edu", "password123", "X", "Y"));
        assertThrows(IllegalArgumentException.class, () -> User.register("x", "not-an-email", "password123", "X", "Y"));
        assertThrows(IllegalArgumentException.class, () -> User.register("x", "x@usc.edu", "short", "X", "Y"));
        assertThrows(IllegalArgumentException.class, () -> User.register("x", "x@usc.edu", "password123", " ", "Y"));
        assertThrows(IllegalArgumentException.class, () -> User.register("x", "x@usc.edu", "password123", "X", null));
        assertFalse(TestSupport.FakeAuth.hasAccount("x@usc.edu"), "nothing is sent to Supabase for bad input");
    }

    /** Black box test 7. */
    @Test
    void duplicateUsernameOrEmailIsRejected() throws Exception {
        TestSupport.register("traveler", "traveler@usc.edu", "password123");
        assertThrows(IllegalArgumentException.class,
                () -> User.register("TRAVELER", "new@usc.edu", "password123", "T", "R"));
        assertThrows(IllegalArgumentException.class,
                () -> User.register("new", "Traveler@USC.edu", "password123", "T", "R"));
        assertEquals(1, TestSupport.FakeDb.users.size());
        assertFalse(TestSupport.FakeAuth.hasAccount("new@usc.edu"), "no Auth account left behind");
    }

    /** Black box test 8: sign-up must require a school email. */
    @Test
    void nonSchoolEmailIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> User.register("gmailer", "gmailer@gmail.com", "password123", "G", "M"));
    }

    // ---------- email verification ----------

    @Test
    void cannotLogInBeforeVerifyingTheEmail() throws Exception {
        User.register("unverified", "unverified@usc.edu", "password123", "Un", "Verified");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> User.login("unverified@usc.edu", "password123"));
        assertTrue(e.getMessage().contains("verify"), e.getMessage());
    }

    @Test
    void wrongCodeIsRejectedAndRightCodeLogsIn() throws Exception {
        User.register("coder", "coder@usc.edu", "password123", "Co", "Der");
        String code = TestSupport.FakeAuth.codeFor("coder@usc.edu");
        String wrong = "000000";
        if (wrong.equals(code)) {
            wrong = "111111";
        }
        final String wrongCode = wrong;
        assertThrows(IllegalArgumentException.class, () -> User.verifyEmail("coder@usc.edu", wrongCode));

        User verified = User.verifyEmail(" Coder@USC.edu ", code);
        assertTrue(verified.isLoggedIn(), "verifying signs the student in");
        assertNotNull(verified.getAccessToken());
        assertNotNull(User.login("coder@usc.edu", "password123"), "can log in after verifying");
    }

    @Test
    void resendSendsANewCode() throws Exception {
        User.register("resender", "resender@usc.edu", "password123", "Re", "Sender");
        assertDoesNotThrow(() -> User.resendVerificationCode("resender@usc.edu"));
        User verified = User.verifyEmail("resender@usc.edu", TestSupport.FakeAuth.codeFor("resender@usc.edu"));
        assertTrue(verified.isLoggedIn());
    }

    // ---------- loading ----------

    @Test
    void findByEmailAndIdLoadTheAccount() throws Exception {
        User u = TestSupport.register("finder", "finder@usc.edu", "password123");
        assertEquals(u.getUserID(), User.findByEmail(" FINDER@usc.edu ").getUserID());
        assertEquals("finder", User.findByID(u.getUserID()).getUsername());
        assertNull(User.findByEmail("nobody@usc.edu"));
        assertNull(User.findByID(null));
        assertEquals(u, User.findByID(u.getUserID()), "users are equal by id");
        assertFalse(User.findByID(u.getUserID()).isLoggedIn(), "loaded profiles start logged out");
    }

    // ---------- login / logout ----------

    /** Black box test 6 (the backend half): right password logs in. */
    @Test
    void loginWithTheRightPasswordLogsIn() throws Exception {
        TestSupport.register("loginer", "loginer@usc.edu", "password123");
        User u = User.login("loginer@usc.edu", "password123");
        assertNotNull(u);
        assertTrue(u.isLoggedIn());
        assertNotNull(u.getAccessToken());
        assertDoesNotThrow(u::requireLoggedIn);
        u.logout();
        assertFalse(u.isLoggedIn());
        assertNull(u.getAccessToken());
        assertThrows(IllegalStateException.class, u::requireLoggedIn);
    }

    /** Black box test 1. */
    @Test
    void wrongPasswordIsRejectedAndCounted() throws Exception {
        TestSupport.register("wrongpw", "wrongpw@usc.edu", "password123");
        assertNull(User.login("wrongpw@usc.edu", "password124"));
        assertEquals(1, User.findByEmail("wrongpw@usc.edu").getFailedLoginAttempts());
        assertNull(User.login("wrongpw@usc.edu", null));
        assertNull(User.login(null, null));
    }

    /** Black box test 5. */
    @Test
    void unknownEmailIsRejected() throws Exception {
        assertNull(User.login("nobody@usc.edu", "password123"));
    }

    @Test
    void fiveFailuresLockTheAccountEvenWithTheRightPassword() throws Exception {
        TestSupport.register("locked", "locked@usc.edu", "password123");
        for (int i = 0; i < 5; i++) {
            assertNull(User.login("locked@usc.edu", "nope-nope"));
        }
        User u = User.findByEmail("locked@usc.edu");
        assertTrue(u.isLockedOut(), "the lock is saved in the database");
        assertTrue(u.getLockoutRemainingMs() > 0);
        assertThrows(IllegalStateException.class, () -> User.login("locked@usc.edu", "password123"));
    }

    @Test
    void successfulLoginResetsTheFailureCount() throws Exception {
        TestSupport.register("resetter", "resetter@usc.edu", "password123");
        assertNull(User.login("resetter@usc.edu", "bad-bad-bad"));
        User u = User.login("resetter@usc.edu", "password123");
        assertNotNull(u);
        assertEquals(0, u.getFailedLoginAttempts());
        assertEquals(0, User.findByEmail("resetter@usc.edu").getFailedLoginAttempts());
    }

    // ---------- access tokens (what the backend and ChatServer use) ----------

    @Test
    void accessTokenIdentifiesTheLoggedInStudent() throws Exception {
        User registered = TestSupport.register("tokened", "tokened@usc.edu", "password123");
        User session = User.login("tokened@usc.edu", "password123");
        User fromToken = User.fromAccessToken(session.getAccessToken());
        assertEquals(registered, fromToken);
        assertTrue(fromToken.isLoggedIn());

        assertNull(User.fromAccessToken("forged-token"));
        assertNull(User.fromAccessToken(null));
        assertNull(User.fromAccessToken(" "));
    }

    @Test
    void logoutEndsTheTokenToo() throws Exception {
        TestSupport.register("leaver", "leaver@usc.edu", "password123");
        User session = User.login("leaver@usc.edu", "password123");
        String token = session.getAccessToken();
        session.logout();
        assertNull(User.fromAccessToken(token), "a logged-out token no longer works");
    }
}