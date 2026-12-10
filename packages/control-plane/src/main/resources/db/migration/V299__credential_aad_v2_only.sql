ALTER TABLE credentials ALTER COLUMN aad_version SET DEFAULT 2;
ALTER TABLE credentials DROP CONSTRAINT ck_credentials_aad_version;
ALTER TABLE credentials ADD CONSTRAINT ck_credentials_aad_version CHECK (aad_version = 2);
