/**
 * Quick check that User.java can reach your Supabase database.
 * Run it once after setting the three SUPABASE_DB_* environment variables.
 * Afterwards you'll see a "testuser" row in Supabase's Table Editor.
 */
public class UserTest {

    private static final String TEST_USERNAME = "testuser";
    private static final String TEST_EMAIL = "testuser@usc.edu";
    private static final String TEST_PASSWORD = "password123";

    public static void main(String[] args) throws Exception {
        System.out.println("1. Checking environment variables...");
        String url = System.getenv("SUPABASE_DB_URL");
        if (url == null || url.isBlank()) {
            System.out.println("   SUPABASE_DB_URL is not set. Set it (and the other two) and run again.");
            return;
        }
        System.out.println("   URL found: " + url);

        System.out.println("2. Finding or creating the test user...");
        User user = User.findByEmail(TEST_EMAIL);
        if (user == null) {
            user = User.register(TEST_USERNAME, TEST_EMAIL, TEST_PASSWORD);
            System.out.println("   Created " + user);
        } else {
            System.out.println("   Already exists: " + user);
        }

        System.out.println("3. Logging in with the WRONG password...");
        boolean wrongResult = user.login(TEST_EMAIL, "not-the-password");
        System.out.println("   login returned " + wrongResult + " (should be false)");

        System.out.println("4. Logging in with the RIGHT password...");
        boolean rightResult = user.login(TEST_EMAIL, TEST_PASSWORD);
        System.out.println("   login returned " + rightResult + " (should be true)");
        System.out.println("   isLoggedIn = " + user.isLoggedIn());

        System.out.println("5. Logging out...");
        user.logout();
        System.out.println("   isLoggedIn = " + user.isLoggedIn() + " (should be false)");

        if (!wrongResult && rightResult) {
            System.out.println("\nAll good! Refresh the users table in Supabase to see the row.");
        } else {
            System.out.println("\nSomething's off. Check the output above.");
        }
    }
}