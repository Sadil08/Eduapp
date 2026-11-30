-- username is the person's display name (collected as "name" at signup), not a login identifier:
-- sign-in is by email. A unique constraint made the second "John Smith" fail to register.
DO $$
DECLARE c text;
BEGIN
    FOR c IN
        SELECT con.conname
        FROM pg_constraint con
        JOIN pg_attribute att ON att.attrelid = con.conrelid AND att.attnum = ANY (con.conkey)
        WHERE con.conrelid = 'users'::regclass AND con.contype = 'u' AND att.attname = 'username'
          AND array_length(con.conkey, 1) = 1
    LOOP
        EXECUTE format('ALTER TABLE users DROP CONSTRAINT %I', c);
    END LOOP;
END $$;
