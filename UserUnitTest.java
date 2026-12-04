import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * User account rules against TestSupport.FakeDb (UserTest covers real Supabase).
 * Includes white box test 1 and black box tests 1, 5, 7, 8 from the testing plan.
 */
public class UserUnitTest {

    @BeforeEach
    void setUp() throws Exception {
        TestSupport.FakeDb.reset();
    }

    @Test
    void registerStoresAHashNotThePassword() throws Exception {
        User u = User.register("tommy", "tommy@usc.edu", "fighton123");
        Map<String, Object> row = TestSupport.FakeDb.users.get(u.getUserID());
        assertNotNull(row);
        assertNotEquals("fighton123", row.get("password_hash"));
        assertFalse(((String) row.get("password_hash")).contains("fighton123"));
        assertNotNull(row.get("password_salt"));
        assertFalse(u.isLoggedIn(), "new accounts start logged out");
    }

    @Test
    void sameSaltNeverReusedSoSamePasswordsHashDifferently() throws Exception {
        User a = User.register("a1", "a1@usc.edu", "samepassword");
        User b = User.register("b1", "b1@usc.edu", "samepassword");
        assertNotEquals(TestSupport.FakeDb.users.get(a.getUserID()).get("password_hash"),
                TestSupport.FakeDb.users.get(b.getUserID()).get("password_hash"));
    }

    @Test
    void registerValidatesInput() {
        assertThrows(IllegalArgumentException.class, () -> User.register(" ", "x@usc.edu", "password123"));
        assertThrows(IllegalArgumentException.class, () -> User.register("x", "not-an-email", "password123"));
        assertThrows(IllegalArgumentException.class, () -> User.register("x", "x@usc.edu", "short"));
    }

    @Test
    void duplicateUsernameOrEmailIsRejected() throws Exception {
        User.register("traveler", "traveler@usc.edu", "password123");
        assertThrows(IllegalArgumentException.class, () -> User.register("TRAVELER", "new@usc.edu", "password123"));
        assertThrows(IllegalArgumentException.class, () -> User.register("new", "Traveler@USC.edu", "password123"));
        assertEquals(1, TestSupport.FakeDb.users.size());
    }

    /** Black box test 8: sign-up must require a school email. */
    @Test
    void nonSchoolEmailIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> User.register("gmailer", "gmailer@gmail.com", "password123"));
    }

    @Test
    void findByEmailAndIdLoadTheAccount() throws Exception {
        User u = User.register("finder", "finder@usc.edu", "password123");
        assertEquals(u.getUserID(), User.findByEmail(" FINDER@usc.edu ").getUserID());
        assertEquals("finder", User.findByID(u.getUserID()).getUsername());
        assertNull(User.findByEmail("nobody@usc.edu"));
        assertNull(User.findByID(null));
        assertEquals(u, User.findByID(u.getUserID()), "users are equal by id");
    }

    @Test
    void loginWithTheRightPasswordLogsIn() throws Exception {
        User.register("loginer", "loginer@usc.edu", "password123");
        User u = User.findByEmail("loginer@usc.edu");
        assertTrue(u.login("loginer@usc.edu", "password123"));
        assertTrue(u.isLoggedIn());
        assertDoesNotThrow(u::requireLoggedIn);
        u.logout();
        assertFalse(u.isLoggedIn());
        assertThrows(IllegalStateException.class, u::requireLoggedIn);
    }

    /** Black box test 1. */
    @Test
    void wrongPasswordIsRejectedAndCounted() throws Exception {
        User.register("wrongpw", "wrongpw@usc.edu", "password123");
        User u = User.findByEmail("wrongpw@usc.edu");
        assertFalse(u.login("wrongpw@usc.edu", "password124"));
        assertFalse(u.isLoggedIn());
        assertEquals(1, u.getFailedLoginAttempts());
        assertFalse(u.login(null, null));
        assertEquals(2, u.getFailedLoginAttempts());
    }

    @Test
    void fiveFailuresLockTheAccountEvenWithTheRightPassword() throws Exception {
        User.register("locked", "locked@usc.edu", "password123");
        User u = User.findByEmail("locked@usc.edu");
        for (int i = 0; i < 5; i++) {
            assertFalse(u.login("locked@usc.edu", "nope-nope"));
        }
        assertTrue(u.isLockedOut());
        assertTrue(u.getLockoutRemainingMs() > 0);
        assertFalse(u.login("locked@usc.edu", "password123"));

        // the lock is in the database, so a fresh User object for the same account is locked too
        assertFalse(User.findByEmail("locked@usc.edu").login("locked@usc.edu", "password123"));
    }

    @Test
    void successfulLoginResetsTheFailureCount() throws Exception {
        User.register("resetter", "resetter@usc.edu", "password123");
        User u = User.findByEmail("resetter@usc.edu");
        u.login("resetter@usc.edu", "bad-bad-bad");
        assertTrue(u.login("resetter@usc.edu", "password123"));
        assertEquals(0, u.getFailedLoginAttempts());
    }
}
