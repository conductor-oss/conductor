-- Takes up to ARGV[1] messages from the head of the list KEYS[1].
-- Returns them as one JSON array. Each list element is a JSON object, so the
-- script joins them and needs no JSON library.
--
-- ARGV[2] names this pop. A Redis Cluster client sends a command again when
-- it lost the answer, after Redis ran it. A pop sent again with the same name
-- returns the messages of the first from the hash KEYS[2], where they are kept
-- for ARGV[3] seconds, and takes no more.
local done = redis.call('HGET', KEYS[2], ARGV[2])
if done then
  return done
end
local max = tonumber(ARGV[1])
if max < 1 then
  return '[]'
end
local messages = redis.call('LRANGE', KEYS[1], 0, max - 1)
if #messages == 0 then
  return '[]'
end
redis.call('LTRIM', KEYS[1], #messages, -1)
local popped = '[' .. table.concat(messages, ',') .. ']'
redis.call('HSET', KEYS[2], ARGV[2], popped)
redis.call('EXPIRE', KEYS[2], tonumber(ARGV[3]))
return popped
