-- Older databases only allow INFO and ALERT; the NotificationType enum has four values.
ALTER TABLE notifications DROP CONSTRAINT IF EXISTS notifications_type_check;
ALTER TABLE notifications ADD CONSTRAINT notifications_type_check
    CHECK (type IN ('INFO', 'ALERT', 'SUCCESS', 'REMINDER'));
