-- task-1413 (split out of 1398 defect C): the user-facing email is optional.
--
-- Self-registration may omit the email; the account stays reachable through its unique username.
-- This migration drops ONLY the NOT NULL constraint on users.email. The existing plain unique
-- constraint uq_users_email (V1:37) keeps enforcing "at most one account per address": PostgreSQL
-- treats NULLs as distinct, so any number of accounts without an email coexist under that index
-- without a partial "WHERE email IS NOT NULL" index.
--
-- D-1953 (no compatibility layer in the unpublished phase): no backfill, no synthetic placeholder
-- address, no deprecated alias. Existing non-null emails are left untouched. The seed admin's
-- fixture email (admin@xihe.local) is preserved and is a separate migration (task-1413 follow-up).
--
-- Admin-created accounts still require an email (UserAdminService / UserCreateRequest), so the
-- relaxation is scoped to the self-registration face.
ALTER TABLE users ALTER COLUMN email DROP NOT NULL;

COMMENT ON COLUMN users.email IS 'Optional account email (task-1413). NULL for accounts that registered without one; uniqueness is preserved by uq_users_email (multiple NULLs allowed).';
