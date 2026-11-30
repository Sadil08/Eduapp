-- A user has exactly one cart. Concurrent first requests (the SPA fires /my-cart twice on load)
-- used to create two, and the in-code cleanup then failed with optimistic-lock errors.
-- Merge any existing duplicates into the lowest-id cart, then enforce uniqueness.
INSERT INTO cart_bundles (cart_id, bundle_id)
SELECT k.keep_id, cb.bundle_id
FROM cart_bundles cb
JOIN carts c ON c.id = cb.cart_id
JOIN (SELECT user_id, MIN(id) AS keep_id FROM carts GROUP BY user_id) k ON k.user_id = c.user_id
WHERE c.id <> k.keep_id
ON CONFLICT DO NOTHING;

DELETE FROM cart_bundles WHERE cart_id IN (
    SELECT c.id FROM carts c JOIN (SELECT user_id, MIN(id) AS keep_id FROM carts GROUP BY user_id) k
      ON k.user_id = c.user_id WHERE c.id <> k.keep_id);
DELETE FROM carts WHERE id IN (
    SELECT c.id FROM carts c JOIN (SELECT user_id, MIN(id) AS keep_id FROM carts GROUP BY user_id) k
      ON k.user_id = c.user_id WHERE c.id <> k.keep_id);

CREATE UNIQUE INDEX IF NOT EXISTS uq_carts_user ON carts (user_id);
