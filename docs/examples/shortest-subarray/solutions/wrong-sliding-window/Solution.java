/** Deliberately incorrect for arrays containing negative numbers. */
public class Solution {
    public static int shortestSubarray(int[] nums, long k) {
        long sum = 0;
        int left = 0;
        int best = nums.length + 1;
        for (int right = 0; right < nums.length; right++) {
            sum += nums[right];
            while (left <= right && sum >= k) {
                best = Math.min(best, right - left + 1);
                sum -= nums[left++];
            }
        }
        return best <= nums.length ? best : -1;
    }
}
