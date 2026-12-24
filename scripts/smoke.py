"""Run the LedgerCore demo against an isolated local Compose project."""

import argparse
import datetime
import json
import os
import subprocess
import time
import urllib.error
import urllib.request
import uuid

CLIENT = os.getenv("LEDGER_CLIENT_TOKEN", "local-ledger-client")
ADMIN = os.getenv("LEDGER_ADMIN_TOKEN", "local-ledger-admin")


class Demo:
    def __init__(self, base_url, project):
        self.base_url = base_url.rstrip("/")
        self.compose = ["docker", "compose", "-p", project]

    def request(self, method, path, *, expected=200, body=None, token=CLIENT, key=None):
        headers = {}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if key:
            headers["Idempotency-Key"] = key
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode()
        request = urllib.request.Request(self.base_url + path, data, headers, method=method)
        try:
            response = urllib.request.urlopen(request, timeout=10)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            result = json.load(response)
            check(response.status == expected, f"{method} {path}: expected {expected}, got {response.status} {result}")
            if expected >= 400:
                check(response.headers["Content-Type"].startswith("application/problem+json"), "Problem media type")
                check(result["requestId"] == response.headers["X-Request-Id"], "Problem correlation")
            return result

    def api(self, method, path, **kwargs):
        return self.request(method, "/api/v1" + path, **kwargs)

    def wallet(self, currency):
        return self.api("POST", "/accounts", body={"currency": currency}, expected=201)["id"]

    def balance(self, wallet, posted, held, available):
        data = self.api("GET", f"/accounts/{wallet}")
        actual = (data["postedMinor"], data["heldMinor"], data["availableMinor"])
        check(actual == (posted, held, available), f"Balance expected {(posted, held, available)}, got {actual}")

    def readiness(self):
        return self.request("GET", "/actuator/health/readiness", token=None)["status"] == "UP"

    def reconcile(self):
        outcome = self.api("POST", "/admin/reconciliation", token=ADMIN)
        check(outcome == {"mismatchCount": 0, "mismatches": []}, f"Reconciliation mismatch: {outcome}")

    def docker(self, *args):
        subprocess.run([*self.compose, *args], check=True, timeout=180)

    def sql_number(self, sql):
        output = subprocess.check_output(
            [*self.compose, "exec", "-T", "db", "psql", "-U", "ledger", "-d", "ledger",
             "-At", "-v", "ON_ERROR_STOP=1", "-c", sql],
            text=True, timeout=10,
        )
        return int(output.strip())

    def audited(self, journal_id):
        journal_id = uuid.UUID(journal_id)
        return self.sql_number(
            f"SELECT count(*) FROM audit_events a JOIN outbox_events e USING(event_id) "
            f"WHERE e.aggregate_id = '{journal_id}' AND e.published_at IS NOT NULL"
        ) == 1

    def run(self, recover):
        wait(self.readiness, 30, "API ready")
        spec = self.request("GET", "/openapi.json", token=None)
        check(spec["openapi"] == "3.0.3", "OpenAPI version")
        ok("Health and OpenAPI")

        first, second = self.wallet("USD"), self.wallet("USD")
        funding_body = {"accountId": first, "amountMinor": 10000, "currency": "USD"}
        check(self.api("POST", "/fundings", key=new_key(), body=funding_body, expected=403)["code"] == "FORBIDDEN",
              "Funding is restricted to administrators")
        funding = self.api("POST", "/fundings", token=ADMIN, key=new_key(), body=funding_body, expected=201)
        self.balance(first, 10000, 0, 10000)
        self.balance(second, 0, 0, 0)
        ok("Admin demo funding posted 10000 / 0")

        transfer_body = {"fromAccountId": first, "toAccountId": second, "currency": "USD", "amountMinor": 2500}
        transfer_key = new_key()
        transfer = self.api("POST", "/transfers", key=transfer_key, body=transfer_body, expected=201)
        check(self.api("POST", "/transfers", key=transfer_key, body=transfer_body, expected=201) == transfer, "Replay")
        conflict = self.api("POST", "/transfers", key=transfer_key,
                            body={**transfer_body, "amountMinor": 2501}, expected=409)
        check(conflict["code"] == "IDEMPOTENCY_CONFLICT", "Idempotency conflict code")
        self.balance(first, 7500, 0, 7500)
        self.balance(second, 2500, 0, 2500)
        ok("Transfer, exact replay and conflicting replay, posted 7500 / 2500")

        expiry = (datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(minutes=10)).isoformat()
        hold = self.api("POST", "/holds", key=new_key(), body={
            "accountId": first, "currency": "USD", "amountMinor": 1000, "expiresAt": expiry,
        }, expected=201)
        self.balance(first, 7500, 1000, 6500)
        capture_path = f"/holds/{hold['id']}/capture"
        capture_key = new_key()
        captured = self.api("POST", capture_path, key=capture_key, body={"toAccountId": second})
        check(captured["status"] == "CAPTURED", "Hold captured")
        check(self.api("POST", capture_path, key=capture_key, body={"toAccountId": second}) == captured, "Capture replay")
        self.balance(first, 6500, 0, 6500)
        self.balance(second, 3500, 0, 3500)
        ok("Hold reserved and captured once, posted 6500 / 3500")

        denied = self.api("POST", "/transfers", key=new_key(),
                          body={**transfer_body, "amountMinor": 6501}, expected=422)
        check(denied["code"] == "INSUFFICIENT_FUNDS", "Insufficient funds code")
        eur = self.wallet("EUR")
        mismatch = self.api("POST", "/transfers", key=new_key(), body={**transfer_body, "toAccountId": eur}, expected=400)
        check(mismatch["code"] == "INVALID_REQUEST", "Cross-currency rejection")
        ok("Insufficient funds and cross-currency transfer rejected")

        for journal_id in (funding["id"], transfer["id"], captured["captureId"]):
            posted = self.api("GET", f"/transactions/{journal_id}")
            for currency in {entry["currency"] for entry in posted["entries"]}:
                amounts = [entry["amountMinor"] * (1 if entry["side"] == "DEBIT" else -1)
                           for entry in posted["entries"] if entry["currency"] == currency]
                check(len(amounts) >= 2 and sum(amounts) == 0, "Journal totals balance")
        page = self.api("GET", f"/accounts/{first}/entries?limit=1")
        follow = self.api("GET", f"/accounts/{first}/entries?limit=1&before={page['nextBefore']}")
        check(follow["entries"][0]["sequence"] < page["entries"][0]["sequence"], "Cursor order")
        self.reconcile()
        ok("Balanced journal, descending cursor and zero reconciliation mismatches")

        if recover:
            self.recover(first, second, captured["captureId"], transfer_body)

    def recover(self, first, second, capture_id, transfer_body):
        wait(lambda: self.audited(capture_id), 30, "Baseline outbox delivered")
        self.docker("stop", "kafka")
        try:
            check(self.readiness(), "Readiness during Kafka outage")
            key = new_key()
            journal = self.api("POST", "/transfers", key=key, body={**transfer_body, "amountMinor": 100}, expected=201)
            event_for = uuid.UUID(journal["id"])
            pending = f"SELECT count(*) FROM outbox_events WHERE aggregate_id = '{event_for}' AND published_at IS NULL"
            check(self.sql_number(pending) == 1, "Committed outbox row waiting for Kafka")
            self.balance(first, 6400, 0, 6400)
            self.balance(second, 3600, 0, 3600)
            ok("Kafka stopped, transfer committed and outbox pending")
        finally:
            self.docker("start", "--wait", "--wait-timeout", "90", "kafka")
        wait(lambda: self.audited(journal["id"]), 45, "Outbox row published and audited after broker recovery")
        ok("Kafka recovered, committed journal audited")

        self.docker("restart", "app")
        wait(self.readiness, 90, "App ready after restart")
        check(self.api("POST", "/transfers", key=key, body={**transfer_body, "amountMinor": 100}, expected=201)
              == journal, "Replay after app restart")
        self.balance(first, 6400, 0, 6400)
        self.balance(second, 3600, 0, 3600)
        ok("App restart preserved balances and idempotency response")

        self.docker("stop")
        self.docker("start", "--wait", "--wait-timeout", "90")
        wait(self.readiness, 90, "Full Compose stack ready after restart")
        self.balance(first, 6400, 0, 6400)
        self.balance(second, 3600, 0, 3600)
        check(self.audited(journal["id"]), "Audit preserved after restart")
        self.reconcile()
        ok("Full stack graceful stop/start preserved posted balances, audit and reconciliation")


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def ok(detail):
    print(f"PASS {detail}", flush=True)


def wait(condition, seconds, description):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            if condition():
                return
        except (OSError, RuntimeError):
            pass
        time.sleep(0.25)
    raise TimeoutError(description)


def new_key():
    return str(uuid.uuid4())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default=os.getenv("LEDGER_BASE_URL", "http://localhost:8080"))
    parser.add_argument("--project", default="ledgercore")
    parser.add_argument("--recovery", action="store_true", help="Stop and restart services in the named demo project.")
    args = parser.parse_args()
    Demo(args.base_url, args.project).run(args.recovery)
