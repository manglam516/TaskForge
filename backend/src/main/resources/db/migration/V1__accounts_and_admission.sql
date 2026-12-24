CREATE TABLE users (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email varchar(254) NOT NULL UNIQUE CHECK (email = lower(btrim(email)) AND email <> ''),
    password_hash varchar(60) NOT NULL,
    role varchar(16) NOT NULL CHECK (role IN ('USER','ADMIN')),
    status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISABLED')),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT statement_timestamp()
);

CREATE INDEX users_history ON users (created_at DESC, id DESC);

-- One global row (NULL owner), plus one row per account.
CREATE TABLE job_capacity (
    user_id bigint REFERENCES users(id) UNIQUE NULLS NOT DISTINCT,
    active_count integer NOT NULL DEFAULT 0 CHECK (active_count >= 0)
);
INSERT INTO job_capacity(user_id) VALUES (NULL);
