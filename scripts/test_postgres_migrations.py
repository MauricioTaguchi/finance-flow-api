"""Execute the SQL migrations offline in a disposable, single-user PostgreSQL cluster."""

import shutil
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

MIGRATIONS = Path(__file__).resolve().parents[1] / "src/main/resources/db/migration"

LEGACY = """
INSERT INTO transactions (description, transaction_value, category, created_at)
VALUES ('legacy', 12.34, 'EXAMPLE', TIMESTAMP '2024-01-02 10:30:00');
"""

OWNED = """
INSERT INTO auth_principals (id, username, role, active, created_at)
VALUES ('00000000-0000-0000-0000-000000000001', 'one', 'USER', TRUE, CURRENT_TIMESTAMP),
       ('00000000-0000-0000-0000-000000000002', 'two', 'ADMIN', TRUE, CURRENT_TIMESTAMP);
INSERT INTO transactions (description, transaction_value, category, created_at, owner_id)
SELECT 'prior', 10, 'EXAMPLE', CURRENT_TIMESTAMP, id FROM auth_principals;
INSERT INTO transactions (description, transaction_value, category, created_at, owner_id)
SELECT 'second', 56.78, 'BOOKS', TIMESTAMP '2024-02-03 11:45:00.123456', id
FROM auth_principals WHERE username = 'one';
CREATE TABLE expected_v2 AS SELECT * FROM transactions;
"""

VERIFY = """
DO $$
DECLARE
    first_owner UUID := '00000000-0000-0000-0000-000000000001';
BEGIN
    IF (SELECT COUNT(*) FROM transactions WHERE owner_id IS NULL AND description = 'legacy'
        AND transaction_value = 12.34 AND category = 'EXAMPLE'
        AND created_at = TIMESTAMP '2024-01-02 10:30:00') <> 1
        OR (SELECT COUNT(DISTINCT owner_id) FROM transactions WHERE description = 'prior') <> 2
        OR (SELECT COUNT(*) FROM transactions WHERE owner_id = first_owner) <> 2
        OR EXISTS (
            TABLE expected_v2
            EXCEPT
            SELECT id, description, transaction_value, category, created_at, owner_id
            FROM transactions WHERE retry_key_hash IS NULL AND retry_channel IS NULL
        ) THEN
        RAISE EXCEPTION 'Original data changed';
    END IF;
    INSERT INTO transactions (owner_id, description, transaction_value, category, created_at, retry_key_hash, retry_channel)
    SELECT id, 'other', 11, 'EXAMPLE', CURRENT_TIMESTAMP, repeat('a', 64), 'EMAIL' FROM auth_principals;
    INSERT INTO erasure_requests (id, owner_id, requested_at, status)
    VALUES ('00000000-0000-0000-0000-000000000003', first_owner, CURRENT_TIMESTAMP, 'PENDING');
    IF (SELECT COUNT(*) FROM transactions) <> 6 THEN
        RAISE EXCEPTION 'Unexpected row count';
    END IF;
END $$;
"""


INVALID = {
    "23505": """
        INSERT INTO transactions (owner_id, description, transaction_value, category, created_at, retry_key_hash, retry_channel)
        SELECT owner_id, 'duplicate', 12, 'EXAMPLE', CURRENT_TIMESTAMP, retry_key_hash, retry_channel
        FROM transactions WHERE retry_key_hash IS NOT NULL;
    """,
    "23514": """
        UPDATE erasure_requests SET reviewed_by = owner_id, reviewed_at = CURRENT_TIMESTAMP,
            status = 'READY_FOR_MANUAL_ERASURE';
    """,
}


def main():
    postgres = shutil.which("postgres")
    if not postgres:
        raise SystemExit("Add the directory containing postgres and initdb to PATH.")
    initdb = Path(postgres).with_name("initdb")
    with TemporaryDirectory(prefix="financeflow-pg-") as directory:
        subprocess.run(
            [initdb, "-D", directory, "--locale=C", "-E", "UTF8", "--auth-local=trust", "--auth-host=reject"],
            check=True, stdout=subprocess.DEVNULL,
        )
        # Single-user mode never starts a network listener or connects to an existing server.
        command = [postgres, "--single", "-D", directory, "-j", "-c", "exit_on_error=on",
                   "-c", "log_error_verbosity=verbose", "postgres"]
        for version, fixture in [(1, LEGACY), (2, OWNED), (3, VERIFY)]:
            migration, = MIGRATIONS.glob(f"V{version}__*.sql")
            sql = migration.read_text(encoding="utf-8") + "\n\n" + fixture + "\n\n"
            subprocess.run(
                command,
                input=sql.encode("utf-8"), check=True, stdout=subprocess.DEVNULL,
            )
            print(f"V{version} OK")
        for state, invalid_sql in INVALID.items():
            trial = subprocess.run(command, input=(invalid_sql + "\n\n").encode("utf-8"), capture_output=True)
            if trial.returncode == 0 or state.encode("ascii") not in trial.stderr:
                raise RuntimeError(f"Expected PostgreSQL error {state}, got {trial.stderr!r}")
            print(f"Constraint rejected invalid input ({state})")


if __name__ == "__main__":
    main()
