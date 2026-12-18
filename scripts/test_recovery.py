"""Exercise the packaged API against an ephemeral local PostgreSQL cluster."""
import http.client
import json
import math
import os
import re
import secrets
import socket
import subprocess
import tempfile
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PREFIX = ""


def require(condition, problem):
    if not condition:
        raise RuntimeError(problem)


def run(command, env, directory):
    return subprocess.run(command, cwd=directory, env=env, check=True, timeout=90,
                          stdout=subprocess.PIPE, text=True).stdout.strip()


@contextmanager
def cluster(directory):
    # Never inherit PG*, JDBC, application credentials or a caller-supplied server address.
    env = {"PATH": os.environ["PATH"], "HOME": str(directory), "LC_ALL": "C"}
    data = directory / "cluster"
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = str(listener.getsockname()[1])
    user = "checks_" + secrets.token_hex(6)
    password = secrets.token_urlsafe(32)
    (directory / "secret").write_text(password + "\n")
    run(["initdb", "-D", data, "-U", user, "--pwfile=secret", "--auth=scram-sha-256",
         "--locale=C", "--encoding=UTF8"], env, directory)
    ctl = ["pg_ctl", "-D", data, "-w"]
    try:
        run(ctl + ["-o", f"-h 127.0.0.1 -p {port} -c unix_socket_directories=''",
                   "-l", "server.log", "start"], env, directory)
        client = dict(env, PGHOST="127.0.0.1", PGPORT=port, PGUSER=user, PGPASSWORD=password,
                      PGCONNECT_TIMEOUT="5", PGSSLMODE="disable")

        def command(*args):
            return run(args, client, directory)

        def sql(db, query):
            return command("psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-d", db, "-c", query)

        require(Path(sql("postgres", "SHOW data_directory")).resolve() == data.resolve(),
                "Unexpected cluster directory")
        command("createdb", "source_ci")
        yield command, sql, dict(env, DATABASE_USERNAME=user, DATABASE_PASSWORD=password,
                                 DATABASE_URL=f"jdbc:postgresql://127.0.0.1:{port}/")
    finally:
        if (data / "postmaster.pid").exists():
            run(ctl + ["-m", "fast", "stop"], env, directory)


def request(port, method, path, expected, token=None, body=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    uri = path if path.startswith("/actuator/") else PREFIX + path
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    try:
        connection.request(method, uri, json.dumps(body) if body is not None else None, headers)
        response = connection.getresponse()
        content = response.read()
        require(response.status in expected, f"{method} {path} returned {response.status}")
        return json.loads(content) if content and response.status < 300 else None
    finally:
        connection.close()


@contextmanager
def api(directory, db, settings, admin=None):
    jar, = (ROOT / "target").glob("*.jar")
    env = dict(settings, SPRING_PROFILES_ACTIVE="prod", SERVER_ADDRESS="127.0.0.1", SERVER_PORT="0",
               DATABASE_URL=settings["DATABASE_URL"] + db, APP_BOOTSTRAP_ADMIN_TOKEN=admin or "",
               APP_LIMITS_REQUESTS="300", APP_OUTBOX_POLL_DELAY="PT1S")
    log = directory / "app.log"
    with log.open("w") as stream:
        child = subprocess.Popen(["java", "-XX:ActiveProcessorCount=2", "-Xmx600m",
                                  "-Duser.home=" + str(directory), "-Djava.io.tmpdir=" + str(directory),
                                  "-jar", jar], env=env, cwd=directory, stdout=stream, stderr=subprocess.STDOUT)
    try:
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            lines = log.read_text(errors="replace")
            if child.poll() is not None:
                causes = re.findall(r"Caused by: ([\w.$]+)", lines)
                raise RuntimeError(f"API failed during startup ({causes})")
            port = re.search(r"Tomcat started on port (\d+)", lines)
            if port:
                port = int(port[1])
                health = request(port, "GET", "/actuator/health/readiness", {200, 503})
                if health and health.get("status") == "UP":
                    break
            time.sleep(0.1)
        else:
            raise TimeoutError("API not ready")
        yield port
    finally:
        child.terminate()
        try:
            child.wait(timeout=15)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()


def exercise(directory, command, sql, settings):
    admin = secrets.token_urlsafe(32)
    key = str(uuid.uuid4())
    body = dict(description="Test", category="TEST", value=12.34, notificationType="EMAIL")
    with api(directory, "source_ci", settings, admin) as port:
        request(port, "GET", "/transactions", {401})
        request(port, "GET", "/actuator/metrics", {401})
        account = request(port, "POST", "/admin/principals", {201}, admin,
                          {"username": "sample-user", "role": "USER"})
        token = account["token"]
        request(port, "GET", "/actuator/metrics", {403}, token)
        request(port, "GET", "/actuator/metrics/http.server.requests", {200}, admin)

        def purchase(_):
            return request(port, "POST", "/transactions", {200, 201}, token, body, key)["id"]

        with ThreadPoolExecutor(max_workers=6) as pool:
            receipts = list(pool.map(purchase, range(12)))
            require(len(set(receipts)) == 1, "Concurrent requests created multiple resources")
            saved = receipts[0]
            request(port, "POST", "/transactions", {409}, token, dict(body, description="changed"), key)

            def read(_):
                start = time.monotonic()
                rows = request(port, "GET", "/transactions", {200}, token)
                require([row["id"] for row in rows] == [saved], "Unexpected ledger contents")
                return 1000 * (time.monotonic() - start)

            latencies = sorted(pool.map(read, range(60)))
            p95 = latencies[math.ceil(len(latencies) * 0.95) - 1]
            print(f"60 reads, six clients, p95 {p95:.1f} ms")
            require(p95 < 5000, "Local read latency exceeded the 5 second safety threshold")

    def confirm(port):
        require(purchase(0) == saved, "Replay lost its resource ID")
        read(0)

    # Recreate the state of a process that stopped after committing its pending notification.
    pending = "SELECT count(*) FROM notification_outbox"
    require(sql("source_ci", pending) == "0", "Immediate delivery did not finish")
    sql("source_ci", "INSERT INTO notification_outbox(transaction_id, channel) SELECT id, 'EMAIL' FROM transactions")
    require(sql("source_ci", pending) == "1", "Missing restart fixture")
    with api(directory, "source_ci", settings) as port:
        deadline = time.monotonic() + 15
        while sql("source_ci", pending) != "0":
            require(time.monotonic() < deadline, "No scheduled outbox recovery")
            time.sleep(0.25)
        confirm(port)
    command("pg_dump", "--format=custom", "--file=backup.dump", "source_ci")
    command("createdb", "restored_ci")
    command("pg_restore", "--exit-on-error", "--single-transaction", "--no-owner",
            "--dbname=restored_ci", "backup.dump")
    history = "SELECT version, checksum FROM flyway_schema_history WHERE success ORDER BY installed_rank"
    original = sql("source_ci", history)
    require(original and sql("restored_ci", history) == original, "Incomplete Flyway history")
    with api(directory, "restored_ci", settings) as port:
        confirm(port)
        # Exercise multiple export batches without using additional API quota.
        sql("restored_ci", """
            INSERT INTO transactions (description, transaction_value, category, created_at, owner_id)
            SELECT 'test', 5, 'OTHER', CURRENT_TIMESTAMP, owner_id
            FROM transactions CROSS JOIN generate_series(1, 512)
            """)
        exported = request(port, "GET", "/me/export", {200}, token)
        ids = [row["id"] for row in exported["transactions"]]
        require(len(ids) == 513 and ids == sorted(set(ids), reverse=True), "Lost or repeated purchase")
    require(sql("restored_ci", history) == original, "Unexpected migrations on restore")
    print("PostgreSQL restart, restore, account access, history and replay verified")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="api-recovery-") as temp:
        directory = Path(temp)
        with cluster(directory) as details:
            exercise(directory, *details)
