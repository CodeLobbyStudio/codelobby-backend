import codelobby.testing.Cases;

public class PublicTests {
    public static void main(String[] args) throws Exception {
        try (var tests = new Cases()) {
            tests.equal("positive", 6, new int[] {1, 2, 3});
            tests.equal("empty", 0, new int[0]);
        }
    }
}
