-- Deletes the list KEYS[1], the claims hash KEYS[2] and the answers of pops
-- KEYS[3] in one step.
return redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
