ALTER TABLE app_users
    ADD COLUMN academic_email VARCHAR(320),
    ADD COLUMN academic_institution VARCHAR(160),
    ADD COLUMN academic_student BOOLEAN,
    ADD COLUMN academic_verified_at TIMESTAMPTZ;

-- One account per confirmed university address.
CREATE UNIQUE INDEX uk_app_users_academic_email ON app_users (academic_email);
