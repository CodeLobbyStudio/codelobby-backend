import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public class PublicTests {
    public static void main(String[] args) throws Exception {
        var solution = new Solution();
        var report = result("positive", new int[] {1, 2, 3}, 6, solution)
                + result("empty", new int[0], 0, solution);
        Files.writeString(Path.of(System.getenv("CODELOBBY_REPORT_PATH")), report);
    }

    private static String result(String id, int[] input, int expected, Solution solution) {
        int actual = solution.sum(input.clone());
        String status = actual == expected ? "ACCEPTED" : "WRONG_ANSWER";
        return "{\"testId\":\"" + id + "\",\"status\":\"" + status + "\",\"input\":" + Arrays.toString(input)
                + ",\"expectedOutput\":" + expected + ",\"actualOutput\":" + actual + "}\n";
    }
}
