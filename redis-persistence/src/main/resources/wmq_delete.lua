-- Deletes the list KEYS[1], the claims hash KEYS[2], the answers of pops
-- KEYS[3] and the ids of pushed messages KEYS[4] in one step.
return redis.call('DEL', KEYS[1], KEYS[2], KEYS[3], KEYS[4])
