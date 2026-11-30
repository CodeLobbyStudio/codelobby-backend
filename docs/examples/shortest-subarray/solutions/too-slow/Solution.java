/** Deliberately quadratic: the large public case should exceed the CPU limit. */
public class Solution {
    public static int shortestSubarray(int[] nums, long k) {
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
}
