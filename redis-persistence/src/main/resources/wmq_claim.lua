-- The claim of claimant ARGV[1] with ordinal ARGV[2], for up to ARGV[3]
-- messages, on the list KEYS[1] and the claims hash KEYS[2]. ARGV[4] is the
-- TTL of the claims hash in seconds. Returns the messages of the claim as one
-- JSON array.
--
-- The hash has two fields for each claimant: o:<claimant> is the ordinal it
-- claimed with, and m:<claimant> is the messages it got.
--
-- A claim that changes nothing writes nothing: the repeated claim of a pull
-- that polls an empty queue, and the second run of a claim that got messages.
-- Such a claim only renews the TTL of the hash when less than half of it is
-- left, so the claims of a pull that polls do not expire.
--
-- The claim is stored before the list is trimmed. Redis does not undo the
-- commands of a script that fails, and a message in both places is better
-- than a message in neither.
--
-- Needs Redis 4.0 or later (HSET with two fields). Lua compares the ordinals
-- as doubles, which is exact up to 2^53.
local ordinalField = 'o:' .. ARGV[1]
local messagesField = 'm:' .. ARGV[1]
local ordinal = tonumber(ARGV[2])
local max = tonumber(ARGV[3])
local ttl = tonumber(ARGV[4])
local function expire()
  if ttl > 0 then
    redis.call('EXPIRE', KEYS[2], ttl)
  end
end
local function keepAlive()
  local left = redis.call('TTL', KEYS[2])
  if left >= 0 and left * 2 < ttl then
    redis.call('EXPIRE', KEYS[2], ttl)
  end
end
local stored = redis.call('HMGET', KEYS[2], ordinalField, messagesField)
local current = stored[1] and tonumber(stored[1])
if current then
  if ordinal < current then
    return '[]'
  end
  if ordinal == current and stored[2] then
    keepAlive()
    return stored[2]
  end
end
local messages = {}
if max > 0 then
  messages = redis.call('LRANGE', KEYS[1], 0, max - 1)
end
if #messages == 0 then
  if current == ordinal then
    keepAlive()
    return '[]'
  end
  redis.call('HSET', KEYS[2], ordinalField, ARGV[2])
  redis.call('HDEL', KEYS[2], messagesField)
  expire()
  return '[]'
end
local claimed = '[' .. table.concat(messages, ',') .. ']'
redis.call('HSET', KEYS[2], ordinalField, ARGV[2], messagesField, claimed)
expire()
redis.call('LTRIM', KEYS[1], #messages, -1)
return claimed
