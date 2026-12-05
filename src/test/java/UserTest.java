import java.util.Scanner;

/**
 * Checks that User.java works with your Supabase project (Auth + the users table).
 * Set SUPABASE_URL, SUPABASE_PUBLISHABLE_KEY, and the three SUPABASE_DB_* environment variables first.
 *
 * The first run creates the test account and asks you for the code Supabase emails to it,
 * so TEST_EMAIL must be a real @usc.edu inbox you can read. Change it to yours.
 */
public class UserTest {

    private static final String TEST_USERNAME = "testuser";
    private static final String TEST_EMAIL = "testuser@usc.edu";
    private static final String TEST_PASSWORD = "password123";

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("1. Checking environment variables...");
        String[] required = {"SUPABASE_URL", "SUPABASE_PUBLISHABLE_KEY", "SUPABASE_DB_URL"};
        for (String name : required) {
            String value = System.getenv(name);
            if (value == null || value.isBlank()) {
                System.out.println("   " + name + " is not set. Set it and run again.");
                return;
            }
        }

        System.out.println("2. Rejecting bad sign-ups (no network needed)...");
        checkThrows("non-school email is rejected",
                () -> User.register("someone", "someone@gmail.com", TEST_PASSWORD, "Some", "One"));
        checkThrows("short password is rejected",
                () -> User.register("someone", "someone@usc.edu", "short", "Some", "One"));
        checkThrows("missing first name is rejected",
                () -> User.register("someone", "someone@usc.edu", TEST_PASSWORD, " ", "One"));

        System.out.println("3. Finding or creating the test user...");
        User user = User.findByEmail(TEST_EMAIL);
        if (user == null) {
            user = User.register(TEST_USERNAME, TEST_EMAIL, TEST_PASSWORD, "Test", "User");
            System.out.println("   Created " + user + ". Check " + TEST_EMAIL + " for the code.");
            System.out.print("   Enter the verification code: ");
            String code = new Scanner(System.in).nextLine();
            User verified = User.verifyEmail(TEST_EMAIL, code);
            check("verifyEmail logs the user in", verified.isLoggedIn());
            verified.logout();
        } else {
            System.out.println("   Already exists: " + user);
        }
        checkThrows("duplicate username is rejected",
                () -> User.register(TEST_USERNAME, "other-" + TEST_EMAIL, TEST_PASSWORD, "Test", "User"));

        System.out.println("4. Logging in with the WRONG password...");
        check("wrong password returns null", User.login(TEST_EMAIL, "not-the-password") == null);

        System.out.println("5. Logging in with an email that doesn't exist...");
        check("unknown email returns null", User.login("nobody-here@usc.edu", TEST_PASSWORD) == null);

        System.out.println("6. Logging in with the RIGHT password...");
        User loggedIn = User.login(TEST_EMAIL, TEST_PASSWORD);
        check("right password returns a user", loggedIn != null);
        if (loggedIn != null) {
            check("user is logged in", loggedIn.isLoggedIn());
            check("user has an access token", loggedIn.getAccessToken() != null);
            check("failed attempts reset to 0", loggedIn.getFailedLoginAttempts() == 0);

            System.out.println("7. Looking the user up from the token (what ChatServer does)...");
            User fromToken = User.fromAccessToken(loggedIn.getAccessToken());
            check("token finds the same user", loggedIn.equals(fromToken));
            check("user from token is logged in", fromToken != null && fromToken.isLoggedIn());
            check("garbage token returns null", User.fromAccessToken("not-a-token") == null);

            System.out.println("8. Logging out...");
            loggedIn.logout();
            check("user is logged out", !loggedIn.isLoggedIn());
            check("token is cleared", loggedIn.getAccessToken() == null);
        }

        System.out.println("\n" + passed + " passed, " + failed + " failed");
    }

    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void check(String label, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("   PASS " + label);
        } else {
            failed++;
            System.out.println("   FAIL " + label);
        }
    }

    private static void checkThrows(String label, ThrowingAction action) {
        try {
            action.run();
            check(label, false);
        } catch (IllegalArgumentException e) {
            check(label, true);
        } catch (Exception e) {
            System.out.println("   (unexpected " + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
            check(label, false);
        }
    }
}