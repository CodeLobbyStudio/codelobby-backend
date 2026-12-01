import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

public class PublicTests {
    public static void main(String[] args) throws Exception {
        Files.deleteIfExists(Path.of(System.getenv("CODELOBBY_REPORT_PATH")));
        check("public-01", new int[] {2, -1, 2}, 3, 3);
        check("public-02", new int[] {1}, 1, 1);
        check("public-03", new int[] {1, 2}, 4, -1);
        check("public-04", new int[] {84, -37, 32, 40, 95}, 167, 3);
        check("public-05", new int[] {-5, -2, -3}, 1, -1);
        check("public-06", new int[0], 1, -1);
        check("public-07", new int[] {1_000_000_000, 1_000_000_000, 1_000_000_000}, 2_500_000_000L, 3);
        int[] large = new int[200_000];
        Arrays.fill(large, 1);
        check("public-08", large, 200_001, -1);
    }

    private static void check(String id, int[] nums, long k, int expected) throws Exception {
        int actual = Solution.shortestSubarray(nums, k);
        String status = actual == expected ? "ACCEPTED" : "WRONG_ANSWER";
        String report = "{\"testId\":\"" + id + "\",\"status\":\"" + status
                + "\",\"input\":{\"length\":" + nums.length + ",\"k\":" + k + "}"
                + ",\"expectedOutput\":" + expected + ",\"actualOutput\":" + actual + "}\n";
        Files.writeString(Path.of(System.getenv("CODELOBBY_REPORT_PATH")), report,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
