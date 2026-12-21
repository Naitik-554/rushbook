-- reserve_seats.lua: Redis seat gate, take ALL seats or NONE (design doc §5.2, §11, DD-03).
-- Redis only gates. MySQL decides afterwards; a wrong answer here costs wasted work, never a double booking.
--
-- KEYS[1]     idem:{e:sec}:<userId>:<key>    idempotency fast path
-- KEYS[2]     seatmap:{e:sec}                hash seatId -> A / H / S
-- KEYS[3..n]  seat:{e:sec}:<seatId>          one per requested seat
-- ARGV[1]     reservationId (value for every key we SET)
-- ARGV[2]     seat key expiry, epoch milliseconds  -> SET ... PXAT
-- ARGV[3]     idempotency TTL, milliseconds        -> SET ... PX
-- ARGV[4..]   seatIds, same order as KEYS[3..]     (KEYS[i] belongs to ARGV[i + 1])
--
-- Returns one of (SeatGate.parse reads these):
--   {'REPLAY', <reservationId stored under KEYS[1]>}
--   {'CONFLICT', <seatId>, <seatId>, ...}   every requested seat already taken; nothing written
--   {'OK'}
-- The script runs atomically: no other client command runs between the check pass and the write pass.

-- 1. Replay first: a retry finds its own seats taken, so checking seats first would give a false CONFLICT.
local existing = redis.call('GET', KEYS[1])
if existing then
  return {'REPLAY', existing}
end

-- 2. Check pass: collect every taken seat. Write nothing until this pass is over (all or none).
local reply = {'CONFLICT'}
for i = 3, #KEYS do
  if redis.call('EXISTS', KEYS[i]) == 1 then
    reply[#reply + 1] = ARGV[i + 1]
  end
end
if #reply > 1 then
  return reply
end

-- 3. Write pass: every seat key -> reservationId, expiring at an absolute time; seat map -> Held.
for i = 3, #KEYS do
  redis.call('SET', KEYS[i], ARGV[1], 'PXAT', ARGV[2])
  redis.call('HSET', KEYS[2], ARGV[i + 1], 'H')
end

-- 4. Remember the Idempotency-Key so a retry is answered without touching MySQL.
redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
return {'OK'}
