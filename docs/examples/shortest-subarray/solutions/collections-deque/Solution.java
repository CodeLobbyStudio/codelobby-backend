import java.util.ArrayDeque;
import java.util.Deque;

public class Solution {
    public static int shortestSubarray(int[] nums, long k) {
        long[] prefix = new long[nums.length + 1];
        for (int i = 0; i < nums.length; i++) prefix[i + 1] = prefix[i] + nums[i];

        Deque<Integer> candidates = new ArrayDeque<>();
        int best = Integer.MAX_VALUE;
        for (int end = 0; end < prefix.length; end++) {
            while (!candidates.isEmpty() && prefix[end] - prefix[candidates.getFirst()] >= k) {
                best = Math.min(best, end - candidates.removeFirst());
            }
            while (!candidates.isEmpty() && prefix[candidates.getLast()] >= prefix[end]) {
                candidates.removeLast();
            }
            candidates.addLast(end);
        }
        return best == Integer.MAX_VALUE ? -1 : best;
    }
}
