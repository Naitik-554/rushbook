-- release_seats.lua: compare-and-delete (design doc §5.2, §9.3). Idempotent.
-- Frees ONLY the seat keys whose value equals the releasing reservation id, so a late compensation from a
-- loser can never free a seat the winner now holds.
--
-- KEYS[1]     idem:{e:sec}:<userId>:<key>
-- KEYS[2]     seatmap:{e:sec}
-- KEYS[3..n]  seat:{e:sec}:<seatId>
-- ARGV[1]     reservationId being released
-- ARGV[2..]   seatIds, same order as KEYS[3..]     (KEYS[i] belongs to ARGV[i - 1])
--
-- Returns the number of seat keys freed (integer).

local freed = 0
for i = 3, #KEYS do
  -- GET on a missing key returns false, which never equals a string: missing keys are skipped too.
  if redis.call('GET', KEYS[i]) == ARGV[1] then
    redis.call('DEL', KEYS[i])
    redis.call('HSET', KEYS[2], ARGV[i - 1], 'A')
    freed = freed + 1
  end
end

-- Drop the idempotency fast path only if it is ours, so a retry is decided again by MySQL.
if redis.call('GET', KEYS[1]) == ARGV[1] then
  redis.call('DEL', KEYS[1])
end

return freed
