import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Random;

public class HiddenTests {
    public static void main(String[] args) throws Exception {
        Files.deleteIfExists(Path.of(System.getenv("CODELOBBY_REPORT_PATH")));
        Random random = new Random(20261130);
        for (int index = 1; index <= 24; index++) {
            int[] nums = new int[random.nextInt(81)];
            for (int i = 0; i < nums.length; i++) nums[i] = random.nextInt(41) - 20;
            long k = 1 + random.nextInt(100);
            check(index, nums, k, bruteForce(nums, k));
        }

        check(25, filled(200_000, 0), 1, -1);
        check(26, filled(200_000, 1), 200_000, 200_000);
        check(27, filled(200_000, 1), 99_999, 99_999);
        check(28, filled(200_000, 1_000_000_000), 200_000_000_000_000L, 200_000);
        check(29, filled(200_000, 1_000_000_000), 200_000_000_000_001L, -1);
        check(30, alternating(200_000, 1, -1), 2, -1);
        check(31, alternating(200_000, 1_000_000_000, -999_999_999), 1_000_000_001L, 3);
        check(32, filled(200_000, -1), 1, -1);
        int[] lastPositive = new int[200_000];
        lastPositive[lastPositive.length - 1] = 1;
        check(33, lastPositive, 1, 1);
        int[] negativePrefix = filled(200_000, 1);
        Arrays.fill(negativePrefix, 0, 100_000, -1);
        check(34, negativePrefix, 50_000, 50_000);
        int[] decreasing = new int[200_000];
        for (int i = 0; i < decreasing.length; i++) decreasing[i] = -(i + 1);
        decreasing[decreasing.length - 1] = 1_000_000_000;
        check(35, decreasing, 1_000_000_000, 1);
        int[] boundedRandom = new int[200_000];
        for (int i = 0; i < boundedRandom.length; i++) boundedRandom[i] = random.nextInt(2001) - 1000;
        check(36, boundedRandom, 1_000_000_000, -1);
        check(37, new int[] {Integer.MAX_VALUE / 3, Integer.MAX_VALUE / 3, Integer.MAX_VALUE / 3,
                Integer.MAX_VALUE / 3, -1}, 2_500_000_000L, 4);
        check(38, new int[] {1, -1, 1, -1, 1}, 1, 1);
        check(39, filled(200_000, 1_000_000_000), 1_000_000_000_000_000L, -1);
        int[] isolated = filled(200_000, -1_000_000_000);
        isolated[100_000] = 1_000_000_000;
        check(40, isolated, 1_000_000_000, 1);
    }

    /** Independent quadratic oracle is used only for the small randomized cases. */
    private static int bruteForce(int[] nums, long k) {
        int best = nums.length + 1;
        for (int start = 0; start < nums.length; start++) {
            long sum = 0;
            for (int end = start; end < nums.length; end++) {
                sum += nums[end];
                if (sum >= k) best = Math.min(best, end - start + 1);
            }
        }
        return best <= nums.length ? best : -1;
    }

    private static int[] filled(int length, int value) {
        int[] nums = new int[length];
        Arrays.fill(nums, value);
        return nums;
    }

    private static int[] alternating(int length, int first, int second) {
        int[] nums = new int[length];
        for (int i = 0; i < length; i++) nums[i] = i % 2 == 0 ? first : second;
        return nums;
    }

    private static void check(int index, int[] nums, long k, int expected) throws Exception {
        int actual = Solution.shortestSubarray(nums, k);
        String id = String.format("hidden-%02d", index);
        String status = actual == expected ? "ACCEPTED" : "WRONG_ANSWER";
        String report = "{\"testId\":\"" + id + "\",\"status\":\"" + status
                + "\",\"expectedOutput\":" + expected + ",\"actualOutput\":" + actual + "}\n";
        Files.writeString(Path.of(System.getenv("CODELOBBY_REPORT_PATH")), report,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
