-- T34: time-based automatic unlock. NULL on a LOCKED account means "until an administrator unlocks it".
ALTER TABLE app_user ADD (locked_until TIMESTAMP WITH TIME ZONE);
