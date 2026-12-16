-- Takes up to ARGV[1] messages from the head of the list KEYS[1].
-- Returns them as one JSON array. Each list element is a JSON object, so the
-- script joins them and needs no JSON library.
local max = tonumber(ARGV[1])
if max < 1 then
  return '[]'
end
local messages = redis.call('LRANGE', KEYS[1], 0, max - 1)
if #messages == 0 then
  return '[]'
end
redis.call('LTRIM', KEYS[1], #messages, -1)
return '[' .. table.concat(messages, ',') .. ']'
