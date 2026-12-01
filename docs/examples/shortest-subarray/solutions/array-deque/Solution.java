public class Solution {
    public static int shortestSubarray(int[] nums, long k) {
        long[] prefix = new long[nums.length + 1];
        for (int i = 0; i < nums.length; i++) prefix[i + 1] = prefix[i] + nums[i];

        int[] deque = new int[prefix.length];
        int front = 0;
        int back = 0;
        int best = nums.length + 1;
        for (int end = 0; end < prefix.length; end++) {
            while (front < back && prefix[end] - prefix[deque[front]] >= k) {
                best = Math.min(best, end - deque[front++]);
            }
            while (front < back && prefix[end] <= prefix[deque[back - 1]]) back--;
            deque[back++] = end;
        }
        return best <= nums.length ? best : -1;
    }
}
