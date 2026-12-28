-- Deletes the list KEYS[1] and the claims hash KEYS[2] in one step.
return redis.call('DEL', KEYS[1], KEYS[2])
