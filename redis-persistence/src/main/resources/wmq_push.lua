-- Pushes the message ARGV[2], whose id is ARGV[1], at the tail of the list
-- KEYS[1], unless a message with that id was pushed already: the set KEYS[2]
-- holds the ids of pushed messages. A Redis Cluster client sends a command
-- again when it lost the answer, after Redis ran it; the push sent again then
-- stores nothing.
--
-- ARGV[3] is the maximum length of the list, and ARGV[4] the TTL of both keys
-- in seconds (0 or less keeps them). Returns 1 when pushed, 0 when the id was
-- pushed already, and -1 when the list is full.
if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
  return 0
end
if redis.call('LLEN', KEYS[1]) >= tonumber(ARGV[3]) then
  return -1
end
redis.call('RPUSH', KEYS[1], ARGV[2])
redis.call('SADD', KEYS[2], ARGV[1])
local ttl = tonumber(ARGV[4])
if ttl > 0 then
  redis.call('EXPIRE', KEYS[1], ttl)
  redis.call('EXPIRE', KEYS[2], ttl)
end
return 1
