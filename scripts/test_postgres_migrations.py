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

RETRIES_AND_REQUESTS = """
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

INSERT INTO auth_principals (id, username, role, active, created_at)
VALUES ('00000000-0000-0000-0000-000000000004', 'three', 'USER', TRUE, CURRENT_TIMESTAMP),
       ('00000000-0000-0000-0000-000000000005', 'four', 'USER', TRUE, CURRENT_TIMESTAMP);
INSERT INTO erasure_requests (id, owner_id, requested_at, status, reviewed_by, reviewed_at, review_on)
VALUES ('00000000-0000-0000-0000-000000000006', '00000000-0000-0000-0000-000000000004',
        '2025-02-01 10:00:00+00', 'DEFERRED', '00000000-0000-0000-0000-000000000002',
        '2025-02-02 12:30:00.123456-03', DATE '2025-03-02'),
       ('00000000-0000-0000-0000-000000000007', '00000000-0000-0000-0000-000000000005',
        '2025-04-05 08:00:00+00', 'READY_FOR_MANUAL_ERASURE', '00000000-0000-0000-0000-000000000002',
        '2025-04-06 15:30:00+00', NULL);
CREATE TABLE expected_requests AS
SELECT *, CASE WHEN status = 'PENDING' THEN 0 ELSE 1 END AS review_version FROM erasure_requests;
CREATE TABLE expected_transactions AS TABLE transactions;
"""

REVIEW_HISTORY = """
DO $$
BEGIN
    IF (SELECT COUNT(*) FROM transactions) <> 6
        OR EXISTS (TABLE expected_transactions EXCEPT TABLE transactions) THEN
        RAISE EXCEPTION 'V4 changed purchases or retry keys';
    END IF;
    IF (SELECT COUNT(*) FROM erasure_requests) <> 3
        OR EXISTS (TABLE expected_requests EXCEPT TABLE erasure_requests) THEN
        RAISE EXCEPTION 'A request changed or received the wrong initial version';
    END IF;
    IF (SELECT COUNT(*) FROM erasure_review_history) <> 2 OR EXISTS (
        SELECT id, review_version, status, reviewed_by, reviewed_at, review_on
        FROM expected_requests WHERE reviewed_at IS NOT NULL
        EXCEPT
        SELECT request_id, review_version, status, reviewed_by, reviewed_at, review_on
        FROM erasure_review_history
    ) THEN
        RAISE EXCEPTION 'V4 must preserve exactly the two prior decisions';
    END IF;
    INSERT INTO erasure_review_history (request_id, review_version, status, reviewed_by, reviewed_at, review_on)
    SELECT id, 2, 'READY_FOR_MANUAL_ERASURE', reviewed_by, CURRENT_TIMESTAMP, NULL
    FROM erasure_requests WHERE status = 'DEFERRED';
    IF (SELECT COUNT(*) FROM erasure_review_history) <> 3 THEN
        RAISE EXCEPTION 'A second decision must coexist with the original';
    END IF;
END $$;
"""

NOTIFICATION_OUTBOX = """
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM notification_outbox)
        OR (SELECT COUNT(*) FROM transactions) <> 6
        OR EXISTS (TABLE expected_transactions EXCEPT TABLE transactions)
        OR (SELECT COUNT(*) FROM erasure_review_history) <> 3 THEN
        RAISE EXCEPTION 'V5 must preserve the ledger and start with no pending notifications';
    END IF;
    INSERT INTO notification_outbox (transaction_id, channel)
        SELECT MIN(id), 'EMAIL' FROM transactions WHERE owner_id IS NOT NULL;
    IF NOT EXISTS (SELECT 1 FROM notification_outbox
                   WHERE attempts = 0 AND next_attempt_at <= CURRENT_TIMESTAMP) THEN
        RAISE EXCEPTION 'A fresh notification must be immediately eligible';
    END IF;
    PERFORM transaction_id FROM notification_outbox WHERE next_attempt_at <= CURRENT_TIMESTAMP
        ORDER BY next_attempt_at, transaction_id FETCH FIRST 1 ROW ONLY FOR UPDATE SKIP LOCKED;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'The pending notification was not selected';
    END IF;
END $$;
"""

FIXTURES = {"V1": LEGACY, "V2": OWNED, "V3": RETRIES_AND_REQUESTS,
            "V4": REVIEW_HISTORY, "V5": NOTIFICATION_OUTBOX}

INVALID = [
    ("duplicate notification", "23505", """
        INSERT INTO notification_outbox SELECT * FROM notification_outbox;
    """),
    ("notification without a purchase", "23503", """
        INSERT INTO notification_outbox (transaction_id, channel) VALUES (-1, 'SMS');
    """),
    ("invalid notification channel", "23514", """
        UPDATE notification_outbox SET channel = 'UNKNOWN';
    """),
    ("negative attempt count", "23514", """
        UPDATE notification_outbox SET attempts = -1;
    """),
    ("duplicate retry", "23505", """
        INSERT INTO transactions (owner_id, description, transaction_value, category, created_at, retry_key_hash, retry_channel)
        SELECT owner_id, 'duplicate', 12, 'EXAMPLE', CURRENT_TIMESTAMP, retry_key_hash, retry_channel
        FROM transactions WHERE retry_key_hash IS NOT NULL;
    """),
    ("self-review", "23514", """
        UPDATE erasure_requests SET reviewed_by = owner_id, reviewed_at = CURRENT_TIMESTAMP,
            status = 'READY_FOR_MANUAL_ERASURE', review_version = 1 WHERE status = 'PENDING';
    """),
    ("versioned pending request", "23514", """
        UPDATE erasure_requests SET review_version = 1 WHERE status = 'PENDING';
    """),
    ("unversioned decision", "23514", """
        UPDATE erasure_requests SET review_version = 0 WHERE status = 'DEFERRED';
    """),
    ("duplicate history version", "23505", """
        INSERT INTO erasure_review_history SELECT * FROM erasure_review_history WHERE status = 'DEFERRED';
    """),
    ("nonpositive history version", "23514", """
        UPDATE erasure_review_history SET review_version = 0 WHERE status = 'DEFERRED';
    """),
    ("deferral missing date", "23514", """
        UPDATE erasure_review_history SET review_on = NULL WHERE status = 'DEFERRED';
    """),
    ("date on a final decision", "23514", """
        UPDATE erasure_review_history SET review_on = CURRENT_DATE WHERE status = 'READY_FOR_MANUAL_ERASURE';
    """),
    ("unknown request", "23503", """
        UPDATE erasure_review_history SET request_id = '00000000-0000-0000-0000-000000000099'
        WHERE status = 'DEFERRED';
    """),
    ("unknown reviewer", "23503", """
        UPDATE erasure_review_history SET reviewed_by = '00000000-0000-0000-0000-000000000099'
        WHERE status = 'DEFERRED';
    """),
]


def main():
    files = list(MIGRATIONS.glob("*.sql"))
    migrations = {path.name.partition("__")[0]: path for path in files}
    if len(files) != len(migrations) or migrations.keys() != FIXTURES.keys():
        raise SystemExit("Every SQL migration needs a unique version and a matching entry in FIXTURES.")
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
        for version, fixture in FIXTURES.items():
            migration = migrations[version]
            sql = migration.read_text(encoding="utf-8") + "\n\n" + fixture + "\n\n"
            subprocess.run(
                command,
                input=sql.encode("utf-8"), check=True, stdout=subprocess.DEVNULL,
            )
            print(f"{migration.name} OK")
        for label, state, invalid_sql in INVALID:
            trial = subprocess.run(command, input=(invalid_sql + "\n\n").encode("utf-8"), capture_output=True)
            if trial.returncode == 0 or f"{state}:".encode("ascii") not in trial.stderr:
                raise RuntimeError(f"{label}: expected PostgreSQL error {state}, got {trial.stderr!r}")
            print(f"Constraint rejected {label} ({state})")


if __name__ == "__main__":
    main()
